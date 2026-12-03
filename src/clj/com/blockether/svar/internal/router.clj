(ns com.blockether.svar.internal.router
  "Router: provider/model registry, circuit breakers, retry routing, budget tracking,
   and routing resolution.

   Extracted from defaults.clj (provider/model metadata) and llm.clj (routing logic)
   to provide a single cohesive namespace for all routing concerns."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [com.blockether.anomaly.core :as anomaly]
            [com.blockether.svar.internal.failure :as failure]
            [com.blockether.svar.internal.modelsdev :as modelsdev]
            [taoensso.trove :as trove])
  (:import (com.blockether.svar ImageHeader)
           (com.knuddels.jtokkit Encodings)
           (com.knuddels.jtokkit.api Encoding EncodingRegistry EncodingType IntArrayList ModelType)
           (java.net HttpURLConnection URI)
           (java.util Base64 Locale UUID)))

;; =============================================================================
;; Known Providers
;; =============================================================================

(def KNOWN_PROVIDERS
  {:openai {:base-url "https://api.openai.com/v1"
            :env-keys ["OPENAI_API_KEY"]
            :default-models [{:name "gpt-6.2-sol"} {:name "gpt-6.2-astra"} {:name "gpt-6-luna"}]}
   :anthropic {:base-url "https://api.anthropic.com/v1"
               :env-keys ["ANTHROPIC_API_KEY"]
               :api-style :anthropic
               ;; The 5-minute tier expires between two human messages, the gap a resumed
               ;; conversation has to cross. The 1-hour tier covers that pause: only a write
               ;; costs more (2x base, not 1.25x), and a read stays at 0.1x. Plan tiers with
               ;; `:provider-model-source :anthropic` inherit this policy.
               :prompt-cache {:strategy :explicit-breakpoints :ttl :1h}
               ;; Models that accept the `fallbacks` body field (server-side refusal
               ;; fallback, beta `server-side-fallback-2026-07-01`). Claude Haiku 5.5 is
               ;; left out: it has no server-side fallback and a model list returns 400.
               ;; The OAuth plan tier accepts the field too (live check, 2026-11-14).
               :server-fallback {:models
                                 "(?i)^claude-(fable|mythos)-5|^claude-opus-5|^claude-sonnet-5-5"}
               :default-models [{:name "claude-opus-5-5"} {:name "claude-sonnet-5-5"}
                                {:name "claude-haiku-5-5"} {:name "claude-fable-5-2"}]}
   :anthropic-coding-plan {:base-url "https://api.anthropic.com/v1"
                           :env-keys []
                           :api-style :anthropic
                           :provider-model-source :anthropic
                           ;; OAuth coding plan: use retail Anthropic pricing for honest metering
                           ;; once the included quota is exhausted (see internal/modelsdev).
                           :pricing-source :anthropic
                           :default-models [{:name "claude-opus-5-5"} {:name "claude-sonnet-5-5"}
                                            {:name "claude-haiku-5-5"} {:name "claude-fable-5-2"}]
                           :prepend-default-models? true}
   :zai {:base-url "https://api.z.ai/api/anthropic/v1"
         :api-style :anthropic ; GLM rides the z.ai Anthropic-Messages endpoint — native tool_use. The chat wire (/paas/v4) is XML-poisoned (see TOOL_CALLING.md).
         :env-keys ["ZAI_API_KEY"]
         ;; `glm-5.3-flashx` is the SAME model as `glm-5.3-flash` on z.ai's fast lane
         ;; (up to ~200 tok/s) at 2.5x the per-token rate. Flash LEADS the canonical
         ;; order so the quicker lane is an explicit pick, never the automatic default.
         :lead-models ["glm-5.3-flash"]
         :default-models [{:name "glm-5.3-flash"} {:name "glm-5.3"} {:name "glm-5.3-flashx"}
                          {:name "glm-5-turbo"} {:name "glm-5v-turbo"}]}
   :zai-coding {:base-url "https://api.z.ai/api/anthropic/v1"
                :api-style :anthropic
                ;; Coding Plan endpoint, but for budget accounting we use
                ;; retail :zai per-token rates (the plan meters overage at
                ;; the same rates). `:provider-model-source :zai` lets the
                ;; svar overlay inherit `:json-object-mode?` from :zai's
                ;; GLM table so we don't duplicate the entries.
                :pricing-source :zai
                :provider-model-source :zai
                :env-keys ["ZAI_CODING_API_KEY" "ZAI_API_KEY"]
                ;; GLM-5.4 is live only on the Coding Plan: the Model API opens after z.ai's
                ;; security assessment, so retail `:zai` does not offer it yet.
                :default-models [{:name "glm-5.3-flash"} {:name "glm-5.4"} {:name "glm-5.3"}
                                 {:name "glm-5.3-flashx"} {:name "glm-5-turbo"}
                                 {:name "glm-5v-turbo"}]}
   ;; Z.ai Coding Plan runtime alias. Vis registers this as
   ;; `:zai-coding-plan` (see `vis-provider-zai`); without the alias the
   ;; catalog miss reproduces the same `max_tokens = 2048` bug observed
   ;; on Copilot. Same policy as `:zai-coding`; keep both keys in sync.
   :zai-coding-plan {:base-url "https://api.z.ai/api/anthropic/v1"
                     :api-style :anthropic
                     :pricing-source :zai
                     :provider-model-source :zai
                     :env-keys ["ZAI_CODING_API_KEY" "ZAI_API_KEY"]
                     ;; `glm-5.3-flash` is the plan's current multimodal default: it
                     ;; consumes one third of GLM-5.3's quota, so it LEADS the canonical
                     ;; order. Leading also keeps an all-zero coding-plan price table from
                     ;; letting the legacy vision model `glm-5v-turbo` outrank Flash on a
                     ;; `:cost` / `:speed` side-channel. `glm-5.3-flashx` is curated here as
                     ;; well — the plan opens it by application order, which is an account
                     ;; entitlement rather than a catalog fact — but never ahead of Flash.
                     :lead-models ["glm-5.3-flash"]
                     ;; GLM-5.4 is live only on the Coding Plan: the Model API opens after z.ai's
                     ;; security assessment, so retail `:zai` does not offer it yet.
                     :default-models [{:name "glm-5.3-flash"} {:name "glm-5.4"} {:name "glm-5.3"}
                                      {:name "glm-5.3-flashx"} {:name "glm-5-turbo"}
                                      {:name "glm-5v-turbo"}]}
   ;; Native Google Gemini (generateContent), NOT the OpenAI-compat shim.
   ;; `:api-style :gemini` selects the native wire: `tool_use` ↔ `functionCall`,
   ;; results ↔ `functionResponse`, auth via `x-goog-api-key`. Clean native
   ;; function calling (unlike GLM-on-chat, which z.ai poisons with an XML
   ;; tool-call prompt).
   :gemini {:base-url "https://generativelanguage.googleapis.com/v1beta"
            :api-style :gemini
            :default-models [{:name "gemini-3.8-flash"} {:name "gemini-2.5-pro"}
                             {:name "gemini-2.5-flash"}]
            :env-keys ["GEMINI_API_KEY" "GOOGLE_API_KEY"]}
   ;; Google Antigravity: Gemini and Claude through Cloud Code Assist. The native
   ;; Gemini body goes in the Cloud Code envelope (`:api-style :cloud-code`) with a
   ;; Google OAuth Bearer token; the caller owns sign-in. Consumer accounts must use
   ;; the daily host: another host can grant other entitlements.
   :antigravity {:base-url "https://daily-cloudcode-pa.googleapis.com"
                 :api-style :cloud-code
                 :models-shape :cloud-code
                 :live-model-limits? true
                 :pricing-source :google
                 :default-models [{:name "gemini-4-hydrogen-high"} {:name "gemini-3.8-flash-medium"}
                                  {:name "claude-opus-4-6-thinking"}]
                 :env-keys []}
   :openrouter {:base-url "https://openrouter.ai/api/v1" :env-keys ["OPENROUTER_API_KEY"]}
   ;; Mistral — OpenAI-compatible `/v1/chat/completions`. No `:api-style` needed
   ;; (default OpenAI chat wire). The `:mistral` slug already exists in the bundled
   ;; `resources/models.dev.json` (env `MISTRAL_API_KEY`, full model catalog with
   ;; real context windows), so pricing/context/capabilities auto-resolve via
   ;; `modelsdev/provider-models`; NO `KNOWN_PROVIDER_MODELS` overlay required.
   ;; See `provider-pricing-source` (router.clj) — it keys models.dev off `:id`,
   ;; and `:mistral` is already a known catalog slug.
   :mistral {:base-url "https://api.mistral.ai/v1"
             :env-keys ["MISTRAL_API_KEY"]
             :default-models [{:name "mistral-large-latest"} {:name "mistral-medium-latest"}
                              {:name "mistral-small-latest"} {:name "codestral-latest"}]}
   :github-copilot
   {:base-url "https://api.individual.githubcopilot.com"
    :models-base :host
    :models-shape :github-copilot
    :live-model-limits? true
    :default-models [{:name "claude-opus-5.5"} {:name "claude-sonnet-5.5"}
                     {:name "claude-haiku-5.5"} {:name "claude-fable-5.2"} {:name "gpt-6.2-sol"}
                     {:name "gpt-6.2-astra"} {:name "gpt-6-luna"} {:name "gpt-5.6-terra"}]
    :llm-headers {"Editor-Version" "vscode/1.100.0"
                  "Editor-Plugin-Version" "copilot-chat/0.26.7"
                  "Copilot-Integration-Id" "vscode-chat"
                  "User-Agent" "GitHubCopilotChat/0.26.7"}
    ;; Copilot currently exposes many historical GPT models; keep
    ;; the GPT family at gpt-5.3+ only. Other families (Claude,
    ;; Gemini, Grok) stay selectable.
    :min-gpt-version [5 3]
    :exclude-models #{"gpt-4o" "gpt-4.1" "gpt-5" "gpt-5-mini" "gpt-5.1" "gpt-5.2" "gpt-5.2-codex"
                      "gpt-5.1-codex" "gpt-5.1-codex-max" "gpt-5.1-codex-mini"
                      ;; Copilot advertises this on some accounts,
                      ;; then rejects inference with
                      ;; `400 model_not_supported`. Keep it out of
                      ;; cost routing until endpoint support is real.
                      "grok-code-fast-1"}
    :env-keys ["COPILOT_GITHUB_TOKEN" "GH_TOKEN" "GITHUB_TOKEN"]}
   :openai-codex {:base-url "https://chatgpt.com/backend-api"
                  :env-keys []
                  :api-style :openai-compatible-responses
                  ;; The Responses WebSocket keeps the conversation on the server, so a
                  ;; caller continues one `open-session` instead of placing breakpoints.
                  :prompt-cache {:strategy :server-continuation :ttl :5m}
                  :fast-modes {"fast" {:service-tier "priority" :cost-multiplier 2.0}
                               "ultrafast" {:service-tier "ultrafast" :cost-multiplier 6.0}}
                  :default-models [{:name "gpt-6.2-sol"} {:name "gpt-6.2-astra"}]
                  ;; ChatGPT (Codex) serves GPT-6.1+ only: older models are retired. Lists
                  ;; still hide GPT-6.1 Sol as outdated, but an explicit choice uses it.
                  :min-gpt-version [6 1]
                  :exclude-models #{"gpt-4o" "gpt-4.1" "gpt-5" "gpt-5-mini" "gpt-5.1"
                                    "gpt-5.1-codex" "gpt-5.1-codex-max" "gpt-5.1-codex-mini"
                                    "gpt-6.1-terra"}
                  ;; Codex plan: pull retail OpenAI pricing for metering
                  ;; via internal/modelsdev (`:pricing-source` overlay).
                  :pricing-source :openai
                  :responses-path "/codex/responses"
                  ;; `/codex/models` returns the live Codex inference
                  ;; catalog (gpt-5.3-codex et al.) and refuses without
                  ;; `client_version`. The bare `/models` route under
                  ;; the same host returns the chatgpt.com product
                  ;; catalog (research, agent-mode, ...) which is not
                  ;; the inference fleet. We pin a known-good
                  ;; `client_version` here so callers don't have to
                  ;; care about wire details. The shape under
                  ;; `:models` is `{slug, display_name, ...}` — the
                  ;; `normalize-models-response` in `internal/llm`
                  ;; promotes `:slug` to `:id` so downstream filters
                  ;; work unchanged.
                  ;;
                  ;; Codex gates new model rollouts behind
                  ;; `client_version`: <0.99 only sees gpt-5.2; 0.99
                  ;; adds gpt-5.4/5.3-codex; >=1.0.0 adds gpt-5.5
                  ;; and gpt-5.3-codex-spark. Pin a high version so
                  ;; svar surfaces the whole fleet — OpenAI server
                  ;; doesn't validate that we actually run Codex CLI.
                  :models-path "/codex/models"
                  :models-query-params {"client_version" "1.0.0"}
                  :extra-body {:store false
                               :include ["reasoning.encrypted_content"]
                               :reasoning {:summary "auto"}
                               :text {:verbosity "low"}}}
   ;; Ollama (v0.14.0+, Jan 2026) and LM Studio (v0.4.1+, Jan 2026) both serve
   ;; a native Anthropic Messages endpoint at `<host>/v1/messages` — base-url
   ;; ends in `/v1` and the :anthropic builder appends `/messages`. Prefer it
   ;; over chat-completions so local Claude-class models get native thinking
   ;; blocks (Ollama maps `thinking`; LM Studio supports it from v0.4.x).
   ;; Neither validates the key, but Ollama REQUIRES the header present, so a
   ;; non-blank placeholder ships by default. (Prompt caching isn't supported
   ;; locally — irrelevant for a local box.) Model discovery still uses the
   ;; OpenAI `/v1/models` (Ollama) / `/api/v0/models` (LM Studio) paths below,
   ;; independent of the chat api-style.
   :ollama
   {:base-url "http://localhost:11434/v1" :api-style :anthropic :api-key "ollama" :env-keys []}
   ;; LM Studio's OpenAI-compatible `/v1/models` omits context length, so
   ;; svar would fall back to DEFAULT_CONTEXT_LIMIT and cripple a model that
   ;; actually serves 100k+. Its native REST endpoint at `/api/v0/models`
   ;; (host root, NOT under `/v1`) reports `max_context_length`,
   ;; `loaded_context_length`, and `capabilities` — `models!` reads it via the
   ;; `:models-base :host` + `:models-shape :lmstudio` hooks below.
   :lmstudio {:base-url "http://localhost:1234/v1"
              :api-style :anthropic
              :api-key "lmstudio"
              :env-keys []
              :models-path "/api/v0/models"
              :models-base :host
              :models-shape :lmstudio}})

;; =============================================================================
;; Provider-independent model-family metadata
;; =============================================================================

(def KNOWN_MODEL_METADATA
  "Per-model static metadata. `:reasoning?` flags a model whose provider
   accepts a reasoning-depth parameter. `:reasoning-style` (optional) pins the
   wire shape to emit — see `REASONING_LEVELS` keys. When omitted, the style
   is inferred from the provider's `:api-style` (`:anthropic` → anthropic
   thinking, everything else → openai-effort). An entry refines name
   inference, so it may carry only the keys inference gets wrong."
  {;; ── OpenAI GPT-4o ────────────────────────────────────────────────────────
   "gpt-4o" {:intelligence :high :speed :medium :capabilities #{:chat :vision}}
   ;; ── OpenAI GPT-4.1 ──────────────────────────────────────────────────────
   "gpt-4.1" {:intelligence :high :speed :medium :capabilities #{:chat :vision}}
   ;; ── OpenAI GPT-5 (reasoning-capable, reasoning_effort) ──────────────────
   "gpt-5" {:intelligence :frontier
            :speed :medium
            :capabilities #{:chat :vision}
            :reasoning? true
            :reasoning-style :openai-effort}
   "gpt-5-mini" {:intelligence :high
                 :speed :fast
                 :capabilities #{:chat :vision}
                 :reasoning? true
                 :reasoning-style :openai-effort}
   "gpt-5.1" {:intelligence :frontier
              :speed :medium
              :capabilities #{:chat :vision}
              :reasoning? true
              :reasoning-style :openai-effort}
   "gpt-5.1-codex" {:intelligence :frontier
                    :speed :medium
                    :capabilities #{:chat :vision}
                    :reasoning? true
                    :reasoning-style :openai-effort}
   "gpt-5.1-codex-mini" {:intelligence :high
                         :speed :fast
                         :capabilities #{:chat :vision}
                         :reasoning? true
                         :reasoning-style :openai-effort}
   "gpt-5.1-codex-max" {:intelligence :frontier
                        :speed :medium
                        :capabilities #{:chat :vision}
                        :reasoning? true
                        :reasoning-style :openai-effort}
   "gpt-5.3-codex" {:intelligence :high
                    :speed :medium
                    :capabilities #{:chat :vision}
                    :reasoning? true
                    :reasoning-style :openai-effort}
   "gpt-5.3-codex-spark" {:intelligence :high
                          :speed :fast
                          :capabilities #{:chat :vision}
                          :reasoning? true
                          :reasoning-style :openai-effort}
   "gpt-5.4" {:intelligence :frontier
              :speed :medium
              :capabilities #{:chat :vision}
              :reasoning? true
              :reasoning-style :openai-effort}
   "gpt-5.4-mini" {:intelligence :high
                   :speed :fast
                   :capabilities #{:chat :vision}
                   :reasoning? true
                   :reasoning-style :openai-effort}
   "gpt-5.5" {:intelligence :frontier
              :speed :fast
              :capabilities #{:chat :vision}
              :reasoning? true
              :reasoning-style :openai-effort}
   "gpt-5.6-luna" {:intelligence :frontier
                   :speed :medium
                   :capabilities #{:chat :vision}
                   :reasoning? true
                   :reasoning-style :openai-effort}
   "gpt-5.6-sol" {:intelligence :frontier
                  :speed :medium
                  :capabilities #{:chat :vision}
                  :reasoning? true
                  :reasoning-style :openai-effort}
   "gpt-6-astra" {:intelligence :frontier
                  :speed :medium
                  :capabilities #{:chat :vision}
                  :reasoning? true
                  :reasoning-style :openai-effort}
   "gpt-6-sol" {:intelligence :frontier
                :speed :medium
                :capabilities #{:chat :vision}
                :reasoning? true
                :reasoning-style :openai-effort}
   "gpt-6-luna" {:intelligence :high
                 :speed :fast
                 :capabilities #{:chat :vision}
                 :reasoning? true
                 :reasoning-style :openai-effort}
   "gpt-6.1-sol" {:intelligence :frontier
                  :speed :medium
                  :capabilities #{:chat :vision}
                  :reasoning? true
                  :reasoning-style :openai-effort}
   "gpt-6.2-sol" {:intelligence :frontier
                  :speed :medium
                  :capabilities #{:chat :vision}
                  :reasoning? true
                  :reasoning-style :openai-effort}
   "gpt-6.2-astra" {:intelligence :frontier
                    :speed :medium
                    :capabilities #{:chat :vision}
                    :reasoning? true
                    :reasoning-style :openai-effort}
   ;; ── Anthropic Claude Fable / Mythos / 4.x (adaptive + extended thinking) ─
   "claude-fable-5-2" {:intelligence :frontier
                       :speed :slow
                       :capabilities #{:chat :vision}
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
   "claude-fable-5-1" {:intelligence :frontier
                       :speed :slow
                       :capabilities #{:chat :vision}
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
   "claude-fable-5" {:intelligence :frontier
                     :speed :slow
                     :capabilities #{:chat :vision}
                     :reasoning? true
                     :reasoning-style :anthropic-thinking}
   "claude-mythos-5" {:intelligence :frontier
                      :speed :slow
                      :capabilities #{:chat :vision}
                      :reasoning? true
                      :reasoning-style :anthropic-thinking}
   "claude-opus-5-5" {:intelligence :frontier
                      :speed :slow
                      :capabilities #{:chat :vision}
                      :reasoning? true
                      :reasoning-style :anthropic-thinking}
   "claude-opus-5" {:intelligence :frontier
                    :speed :slow
                    :capabilities #{:chat :vision}
                    :reasoning? true
                    :reasoning-style :anthropic-thinking}
   "claude-opus-4-8" {:intelligence :frontier
                      :speed :slow
                      :capabilities #{:chat :vision}
                      :reasoning? true
                      :reasoning-style :anthropic-thinking}
   "claude-opus-4-7" {:intelligence :frontier
                      :speed :slow
                      :capabilities #{:chat :vision}
                      :reasoning? true
                      :reasoning-style :anthropic-thinking}
   "claude-opus-4-6" {:intelligence :frontier
                      :speed :slow
                      :capabilities #{:chat :vision}
                      :reasoning? true
                      :reasoning-style :anthropic-thinking}
   "claude-opus-4-5" {:intelligence :frontier
                      :speed :slow
                      :capabilities #{:chat :vision}
                      :reasoning? true
                      :reasoning-style :anthropic-thinking}
   "claude-sonnet-4" {:intelligence :high
                      :speed :medium
                      :capabilities #{:chat :vision}
                      :reasoning? true
                      :reasoning-style :anthropic-thinking}
   "claude-sonnet-4-6" {:intelligence :high
                        :speed :medium
                        :capabilities #{:chat :vision}
                        :reasoning? true
                        :reasoning-style :anthropic-thinking}
   "claude-sonnet-5-5" {:intelligence :high
                        :speed :medium
                        :capabilities #{:chat :vision}
                        :reasoning? true
                        :reasoning-style :anthropic-thinking}
   "claude-sonnet-5" {:intelligence :high
                      :speed :medium
                      :capabilities #{:chat :vision}
                      :reasoning? true
                      :reasoning-style :anthropic-thinking}
   "claude-sonnet-4-5" {:intelligence :high
                        :speed :medium
                        :capabilities #{:chat :vision}
                        :reasoning? true
                        :reasoning-style :anthropic-thinking}
   "claude-sonnet-4-20250514" {:intelligence :high
                               :speed :medium
                               :capabilities #{:chat :vision}
                               :reasoning? true
                               :reasoning-style :anthropic-thinking}
   "claude-haiku-5-5" {:intelligence :medium
                       :speed :fast
                       :capabilities #{:chat :vision}
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
   "claude-haiku-4-5" {:intelligence :medium
                       :speed :fast
                       :capabilities #{:chat :vision}
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
   ;; ── Google Gemini 2.5 (reasoning_effort via OpenAI-compat gateway) ──────
   "gemini-2.5-pro" {:intelligence :frontier
                     :speed :medium
                     :capabilities #{:chat :vision}
                     :reasoning? true
                     :reasoning-style :openai-effort}
   "gemini-2.5-flash" {:intelligence :high
                       :speed :fast
                       :capabilities #{:chat :vision}
                       :reasoning? true
                       :reasoning-style :openai-effort}
   "gemini-3-flash-preview" {:intelligence :high
                             :speed :fast
                             :capabilities #{:chat :vision}
                             :reasoning? true
                             :reasoning-style :openai-effort}
   "gemini-3-pro-preview" {:intelligence :frontier
                           :speed :medium
                           :capabilities #{:chat :vision}
                           :reasoning? true
                           :reasoning-style :openai-effort}
   "gemini-3.1-pro-preview" {:intelligence :frontier
                             :speed :medium
                             :capabilities #{:chat :vision}
                             :reasoning? true
                             :reasoning-style :openai-effort}
   "gemini-2.0-flash" {:intelligence :high :speed :fast :capabilities #{:chat :vision}}
   ;; ── xAI / Copilot coding models ────────────────────────────────────────
   "grok-code-fast-1" {:intelligence :high
                       :speed :fast
                       :capabilities #{:chat}
                       :reasoning? true
                       :reasoning-style :openai-effort}
   ;; ── Zhipu / ZAI (GLM-4.6+ binary thinking: `thinking: {type: enabled}`) ─
   ;; Z.ai's chat/completions endpoint is OpenAI-compatible for everything
   ;; EXCEPT reasoning — it uses a binary `thinking` object at the top level.
   ;; Streaming delta surfaces reasoning_content (already handled).
   "glm-4.6" {:intelligence :high
              :speed :medium
              :capabilities #{:chat}
              :reasoning? true
              :reasoning-style :zai-thinking}
   "glm-4.6v" {:intelligence :high
               :speed :medium
               :capabilities #{:chat :vision}
               :reasoning? true
               :reasoning-style :zai-thinking}
   "glm-4.7" {:intelligence :high
              :speed :medium
              :capabilities #{:chat}
              :reasoning? true
              :reasoning-style :zai-thinking}
   "glm-5.1" {:intelligence :high
              :speed :medium
              :capabilities #{:chat}
              :reasoning? true
              :reasoning-style :zai-thinking}
   "glm-5.2" {:intelligence :high
              :speed :medium
              :capabilities #{:chat}
              :reasoning? true
              :reasoning-style :zai-effort}
   ;; GLM-5.4 is z.ai's multimodal flagship: image, video and file input.
   "glm-5.4" {:intelligence :high
              :speed :medium
              :capabilities #{:chat :vision}
              :reasoning? true
              :reasoning-style :zai-effort}
   "glm-5.3" {:intelligence :high
              :speed :medium
              :capabilities #{:chat}
              :reasoning? true
              :reasoning-style :zai-effort}
   "glm-5.3-flash" {:intelligence :high
                    :speed :fast
                    :capabilities #{:chat :vision}
                    :reasoning? true
                    :reasoning-style :zai-effort}
   ;; GLM-5.3-FlashX is GLM-5.3-Flash on the fast serving lane (up to ~200
   ;; tok/s), so every capability mirrors Flash — only the price differs.
   "glm-5.3-flashx" {:intelligence :high
                     :speed :fast
                     :capabilities #{:chat :vision}
                     :reasoning? true
                     :reasoning-style :zai-effort}
   "glm-5-turbo" {:intelligence :high
                  :speed :fast
                  :capabilities #{:chat}
                  :reasoning? true
                  :reasoning-style :zai-thinking}
   "glm-5v-turbo" {:intelligence :high
                   :speed :fast
                   :capabilities #{:chat :vision}
                   :reasoning? true
                   :reasoning-style :zai-thinking}
   ;; ── DeepSeek (reasoning_effort on reasoner only) ────────────────────────
   "deepseek-v3" {:intelligence :high :speed :medium :capabilities #{:chat}}
   "deepseek-v3.2" {:intelligence :high :speed :medium :capabilities #{:chat}}
   "deepseek-chat" {:intelligence :high :speed :medium :capabilities #{:chat}}
   "deepseek-reasoner" {:intelligence :frontier
                        :speed :slow
                        :capabilities #{:chat}
                        :reasoning? true
                        :reasoning-style :openai-effort}
   ;; ── Entries below refine name inference: omitted keys keep the inferred value ─
   ;; ── Moonshot Kimi ────────────────────────────────────────────────────────────
   "kimi-k3" {:intelligence :high :speed :medium}
   "kimi-k2.7-code" {:intelligence :high :speed :medium}
   "kimi-k2.6" {:intelligence :high :speed :medium}
   ;; ── xAI Grok ─────────────────────────────────────────────────────────────────
   "grok-4.7" {:intelligence :frontier :speed :medium}
   "grok-4.6" {:intelligence :high :speed :medium}
   ;; ── Alibaba Qwen ─────────────────────────────────────────────────────────────
   "qwen3.8-max" {:intelligence :high :speed :medium}
   "qwen3.8-flash" {:intelligence :medium :speed :fast}
   "qwen3.7-max" {:intelligence :high :speed :medium}
   "qwen3.7-plus" {:intelligence :medium :speed :medium}
   "qwen3.6-plus" {:intelligence :medium :speed :medium}
   ;; ── DeepSeek V4 ──────────────────────────────────────────────────────────────
   "deepseek-v4-pro" {:intelligence :high :speed :medium}
   "deepseek-v4.1-flash" {:intelligence :high :speed :fast}
   "deepseek-flash" {:intelligence :high :speed :fast}
   "deepseek-v4-flash" {:intelligence :medium :speed :fast}
   "deepseek-v4-flash-vision-exp" {:intelligence :medium :speed :fast}
   ;; ── MiniMax (the `mini` in the name is not a size) ───────────────────────────
   "minimax-m3" {:intelligence :high :speed :medium}
   "minimax-m2.7" {:intelligence :high :speed :medium}
   "minimax-m2.5" {:intelligence :medium :speed :medium}
   ;; ── Meituan LongCat ──────────────────────────────────────────────────────────
   "longcat-2.0" {:intelligence :high :speed :medium}
   ;; ── Xiaomi MiMo ──────────────────────────────────────────────────────────────
   "mimo-v2.6-pro" {:intelligence :high :speed :medium}
   "mimo-v2.6-flash" {:intelligence :medium :speed :fast}
   "mimo-v2.5-pro" {:intelligence :high :speed :medium}
   "mimo-v2.5" {:intelligence :medium :speed :medium}
   ;; ── OpenAI GPT-5.6 Terra ─────────────────────────────────────────────────────
   "gpt-5.6-terra" {:intelligence :high :speed :medium}
   ;; ── Tencent Hy ───────────────────────────────────────────────────────────────
   "hy3" {:intelligence :medium :speed :fast}
   "hy4-preview" {:intelligence :high :speed :medium}
   ;; ── Meta Muse Spark ──────────────────────────────────────────────────────────
   "muse-spark-1.3-contributor" {:intelligence :medium :speed :fast}
   "muse-spark-1.2-contributor" {:intelligence :medium :speed :fast}})

;; =============================================================================
;; Canonical model order
;; =============================================================================

(def MODEL_ORDER
  "Canonical cross-provider model ranking, best first. `sort-models` orders vendors by their
   best-ranked model and, inside a vendor, ranks models of one version by it; a newer version
   comes first whatever its rank.

   `:current` is today's generation in tiers — every vendor's flagship, then premium,
   mid-size and fast models — with vendors in the same sequence inside each tier.
   `:previous` is the generation before it, vendor by vendor, newest and largest first.
   `sort-models` places a model neither list names next to a listed model of its models.dev
   family by release date, or after both lists, and puts dated snapshots, previews, aliases,
   helpers and deprecated models last."
  {:current [;; Flagships
             "claude-opus-5-5" "gpt-6.2-sol" "kimi-k3" "grok-4.7" "qwen3.8-max" "glm-5.3"
             "deepseek-v4-pro" "minimax-m3" "longcat-2.0" "mimo-v2.6-pro"
             ;; Premium
             "claude-fable-5-2" "gpt-6.2-astra"
             ;; Mid-size
             "claude-sonnet-5-5" "kimi-k2.7-code"
             ;; Fast
             "claude-haiku-5-5" "gpt-6-luna" "glm-5.3-flash" "glm-5.3-flashx" "deepseek-v4.1-flash"
             "qwen3.8-flash" "mimo-v2.6-flash" "hy3" "muse-spark-1.3-contributor"]
   :previous ["claude-opus-5" "claude-fable-5-1" "claude-fable-5" "claude-sonnet-5"
              "claude-opus-4-8" "claude-opus-4-7" "claude-opus-4-6" "claude-sonnet-4-6"
              "claude-haiku-4-5" "gpt-6.1-sol" "gpt-6-astra" "gpt-6-sol" "gpt-5.6-sol"
              "gpt-5.6-terra" "gpt-5.5" "gpt-5.4" "gpt-5.6-luna" "gpt-5.3-codex" "grok-4.6"
              "kimi-k2.6" "qwen3.7-max" "qwen3.7-plus" "qwen3.6-plus" "glm-5.2" "glm-5.1"
              "glm-5-turbo" "glm-5v-turbo" "deepseek-v4-flash" "minimax-m2.7"
              "muse-spark-1.2-contributor"]})

(def SPECIAL_MODEL_NAMES
  "Model ids `sort-models` puts last although their names look ordinary: `deepseek-flash`
   is an alias that follows DeepSeek's current Flash model, and `codex-auto-review` and
   `gpt-reserve` are Codex helper models rather than general picks."
  #{"deepseek-flash" "codex-auto-review" "gpt-reserve"})

(def STEALTH_MODEL_NAMES
  "Stealth models: anonymous, time-limited builds a provider serves under a code name, such
   as OpenCode's `big-pickle`, `omen-alpha`, `ox-alpha` and `space-bunny-free`. No catalog
   marks them, so `hidden-model?` names them here."
  #{"big-pickle" "omen-alpha" "ox-alpha" "ox-alpha-free" "space-bunny-free"})

(def MIN_MODEL_VERSIONS
  "Oldest version, as [major minor], of each model family that hosted providers' model lists
   still offer, keyed by the id prefix before the version: `qwen` covers `qwen3.6-plus` and
   `qwen-2.5-72b-instruct`. `claude` covers ids that put the version before the tier, such as
   `claude-3-5-sonnet`; it stops at 4.5 because such ids also name Claude Haiku 4.5. GLM stays
   at GLM-5 because `glm-5-turbo` and `glm-5v-turbo` have no GLM-5.1 successor. GPT starts at
   GPT-5.3, the oldest version that Codex and Copilot serve."
  {"claude" [4 5]
   "claude-opus" [4 6]
   "claude-sonnet" [4 6]
   "glm" [5 0]
   "gpt" [5 3]
   "grok" [4 6]
   "kimi-k" [2 6]
   "mimo-v" [2 6]
   "minimax-m" [2 7]
   "qwen" [3 6]})

;; =============================================================================
;; Reasoning-depth translation (abstract → provider-specific)
;; =============================================================================

(def REASONING_LEVELS
  "Abstract reasoning levels translated per reasoning-style.
   Vocabulary is intentionally provider-neutral — callers pass :low|:balanced|:deep
   and svar picks the right on-the-wire shape for the selected model. `:off` has
   no row: it asks for no thinking, see `reasoning-off-extra-body`.

   Sub-key semantics:
     `:openai-effort`      → flat top-level `:reasoning_effort` string.
                             Used by GPT-5.x, o-series, Gemini 2.5 via OpenAI gateway,
                             DeepSeek Reasoner, Copilot GPT-5+, and most
                             OpenAI-compatible reasoners.
                             `:deep` names the CEILING (\"max\"), not a fixed rung:
                             `clamp-effort` lowers it to the strongest value the
                             model's models.dev row advertises, and to \"high\"
                             (`UNCATALOGUED_EFFORT_CEILING`) when the catalog knows
                             no options. Pinning \"high\" in this table instead left
                             `:deep` two rungs below what GPT-5.6 sells.
     `:anthropic-effort`   → `output_config.effort` for Claude ADAPTIVE thinking.
                             Anthropic's ladder is its own and deliberately not
                             OpenAI's: max > xhigh > high (the API DEFAULT) >
                             medium (\"may skip thinking for simple queries\") >
                             low (\"minimizes thinking\") — docs.claude.com
                             /en/docs/build-with-claude/adaptive-thinking,
                             \"Effort levels\". Reusing `:openai-effort` here (as
                             this table did until 2026-08) sent `:balanced` one
                             rung BELOW Anthropic's default and `:deep` merely
                             AT it, so a caller asking for deep thinking got
                             two-word summaries. `:balanced` is now exactly the
                             documented default and `:deep` the ceiling — clamped,
                             like every effort here, to the values models.dev
                             advertises for the exact model (`clamp-effort`).
     `:anthropic-thinking` → Claude thinking controls.
                              Claude Opus 5.5 / Opus 5 / Opus 4.8 / Opus 4.7 /
                              Opus 4.6 / Sonnet 4.6 use adaptive thinking + output_config.effort.
                             Older Claude 4 models use manual budget_tokens.
     `:zai-thinking`       → binary `:thinking {:type \"enabled\"|\"disabled\"}` on
                             Z.ai / GLM-4.6+. No budget_tokens — thinking is on/off.
                             `:low` disables, `:balanced`/`:deep` enable.
                             See also `:preserved-thinking?` below for the
                             `clear_thinking: false` flag that keeps reasoning
                             across assistant turns.
     `:server-managed`     → explicit no-op style for proxies that gate
                             reasoning server-side and reject (or silently
                             mis-route) client-supplied `reasoning_effort`
                             / `thinking` fields. Modeled on pi-ai's
                             `compat.supportsReasoningEffort: false` flag
                             for Copilot Gemini / Grok: every entry in
                             `REASONING_LEVELS` resolves to nil, so
                             `reasoning-extra-body` returns nil and the
                             wire body carries no reasoning field at all.
                             It is a property of the WIRE, not the vendor:
                             the May 2026 Copilot Claude switch from
                             `:api-style :anthropic` (Anthropic /messages
                             with thinking blocks) to
                             `:openai-compatible-chat` (with `reasoning_effort`)
                             made the Copilot proxy bias Claude into excessive
                             autonomous reasoning loops — observable on
                             session 52983a42 / 831cedee as 5K-8K output
                             tokens per iteration burned on hidden thinking.
                             Copilot Claude is back on `/v1/messages` and
                             therefore back on `:anthropic-thinking`; the
                             OpenAI-compatible Copilot rows keep this style."
  {:low {:openai-effort "low"
         :anthropic-effort "low"
         :anthropic-thinking 1024
         :zai-thinking "disabled"
         :zai-effort "low"
         :server-managed nil}
   :balanced {:openai-effort "medium"
              :anthropic-effort "high"
              :anthropic-thinking 8192
              :zai-thinking "enabled"
              :zai-effort "high"
              :server-managed nil}
   :deep {:openai-effort "max"
          :anthropic-effort "max"
          :anthropic-thinking 24000
          :zai-thinking "enabled"
          :zai-effort "max"
          :server-managed nil}})

(defn normalize-reasoning-level
  "Coerce any accepted spelling to a canonical :off|:low|:balanced|:deep keyword.
   Accepts those keywords or strings case-insensitively.
   Returns nil for unknown input.

   `:off` asks for NO thinking. It is not a `REASONING_LEVELS` row: that table
   says how much to think, and `reasoning-extra-body` handles `:off` on its own."
  [v]
  (let [raw
        (cond (keyword? v) (name v)
              (string? v) v
              :else nil)

        s
        (when raw (str/lower-case (str/trim raw)))]

    (case s
      "off"
      :off

      "low"
      :low

      "balanced"
      :balanced

      "deep"
      :deep

      nil)))

(defn- infer-reasoning-style
  "Pick a reasoning-style for a model that lacks an explicit `:reasoning-style`.
   Conservative fallback so unknown reasoning-capable models still produce
   *something* sensible:
     - `:api-style :anthropic` → `:anthropic-thinking`
     - everything else          → `:openai-effort` (most gateways accept it)"
  [api-style model-map]
  (or (:reasoning-style model-map)
      (if (= api-style :anthropic) :anthropic-thinking :openai-effort)))

(def VERBOSITY_LEVELS
  "Output-length hints accepted by the OpenAI Responses `text.verbosity` field.

   models.dev has NO verbosity concept for any model (the string does not occur
   in the catalog), so this vocabulary is svar's own and is declared exactly
   once, here, for every surface that offers the control."
  ["low" "medium" "high"])

(defn- infer-verbosity-style
  "Verbosity control this model accepts on its wire, or nil when it accepts none.

   `:openai-text` is the Responses envelope `{:text {:verbosity \"medium\"}}`;
   `llm/` strips it on every other api-style. It belongs to the WIRE, not to a
   vendor: OpenAI Codex and GitHub Copilot GPT both ride
   `:openai-compatible-responses`, so both accept it."
  [api-style model-map]
  (or (:verbosity-style model-map) (when (= api-style :openai-compatible-responses) :openai-text)))

(defn- caller-selectable-reasoning-effort?
  "True when the CALLER may choose this model's thinking depth.

   `:reasoning?` only says the model thinks. `:server-managed` (Copilot
   Gemini / Grok) and `:zai-thinking` (binary on/off) both refuse a
   depth — `reasoning-extra-body` emits nothing tunable for them — so a channel
   that shows an effort control for those models shows a control that cannot
   reach the wire."
  [api-style model-map]
  (boolean (and (:reasoning? model-map)
                (contains? #{:openai-effort :anthropic-thinking :zai-effort}
                           (infer-reasoning-style api-style model-map)))))

(def EFFORT_LADDER
  "Every reasoning-effort rung models.dev advertises, weakest → strongest.

   The vocabulary is the catalog's own (`reasoning_options[].values`) and is
   declared exactly once, here, so ordering and clamping cannot drift apart.
   `none` / `minimal` mean *do not think*; svar's abstract levels never aim
   there — `:low` is the weakest rung that still thinks. A caller may pin any
   rung through `:reasoning-effort`, but only on a model whose catalog row
   advertises it (`reasoning-effort-options`)."
  ["none" "minimal" "low" "medium" "high" "xhigh" "max"])

(def ^:private EFFORT_RANK
  "Rung → position in `EFFORT_LADDER`. A map, so comparing two rungs never
   reflects into `java.util.List/indexOf`."
  (into {}
        (map-indexed (fn [i v]
                       [v i]))
        EFFORT_LADDER))

(defn- normalize-reasoning-effort
  "The `EFFORT_LADDER` rung that `effort` names, case-insensitively, or nil."
  [effort]
  (when (string? effort)
    (let [normalized (str/lower-case (str/trim effort))]
      (when (contains? EFFORT_RANK normalized) normalized))))

(def ^:private UNCATALOGUED_EFFORT_CEILING
  "Strongest rung svar will send when models.dev advertises NO effort options
   for the model — the depth we may claim without evidence.

   `high` is the universal OpenAI-compatible ceiling: it is the top of every
   o-series / GPT-5 / GPT-5.1 row, and `xhigh` / `max` are recent additions that
   400 on older reasoners. Every Claude family that takes adaptive thinking
   advertises `max`, so a Claude row without options is a catalog gap rather
   than a weaker model."
  {:openai-effort "high" :anthropic-thinking "max"})

(defn- catalog-effort-values
  "Effort rungs models.dev advertises for this model, lowercased and
   ladder-ordered. Empty when the row carries no `effort` reasoning-option —
   either the model takes `budget_tokens`, or the catalog does not know it."
  [model-map]
  (let [advertised (->> (:reasoning-options model-map)
                        (filter #(= "effort" (:type %)))
                        (mapcat :values)
                        (keep #(when (string? %) (str/lower-case (str/trim %))))
                        set)]
    (filterv advertised EFFORT_LADDER)))

(defn- catalog-budget-tokens-option?
  "True when models.dev says this model takes manual `thinking.budget_tokens`."
  [model-map]
  (boolean (some #(= "budget_tokens" (:type %)) (:reasoning-options model-map))))

(defn- supported-efforts
  "Effort rungs svar may send for this model on `style`: models.dev's
   advertisement when the catalog carries one, else `EFFORT_LADDER` truncated at
   the style's evidence-free ceiling."
  [model-map style]
  (or (seq (catalog-effort-values model-map))
      (when-let [ceiling (get UNCATALOGUED_EFFORT_CEILING style)]
        (filterv #(<= (long (EFFORT_RANK %)) (long (EFFORT_RANK ceiling))) EFFORT_LADDER))))

(def ^:private WEAKEST_THINKING_EFFORT
  "The weakest rung of `EFFORT_LADDER` that still asks the model to THINK.

   Everything below it (`none`, `minimal`) turns reasoning OFF. An abstract
   level always means \"think this much\", never \"do not think\", so clamping
   may not cross this floor — see `clamp-effort`."
  "low")

(defn- clamp-effort
  "The rung to actually send: `wanted` when the model accepts it, otherwise the
   strongest accepted rung BELOW it — an abstract level asks for AT MOST that
   much thinking — or the weakest accepted rung when every option sits above it.
   `nil` when the model advertises no thinking rung at all, so the caller omits
   the field and leaves depth to the provider's own default.

   Clamping DOWN stops at `WEAKEST_THINKING_EFFORT`: a row that sells only
   `[\"none\" \"high\"]` (Mistral Medium, GLM-5.2 on several gateways, the Gemini
   image rows) must answer `:low` with \"high\", never \"none\" — silently
   disabling reasoning for a caller who asked for the shallow END of it is the
   one clamp direction that changes what the request MEANS.

   Without any clamp the abstract-level path sent the level table's rung blind
   while only `resolve-reasoning-effort` consulted the catalog: `:deep` → \"max\"
   is a 400 on a row that stops at \"high\" (o-series, GPT-5.1, Opus 4.5), and a
   row that grows a rung above ours would never be reached."
  [wanted supported]
  (let [want
        (EFFORT_RANK wanted)

        floor
        (long (EFFORT_RANK WEAKEST_THINKING_EFFORT))

        thinking?
        #(<= floor (long (EFFORT_RANK %)))]

    (cond (or (nil? want) (empty? supported)) wanted
          (some #{wanted} supported) wanted
          :else (let [candidates
                      (if (<= floor (long want)) (filterv thinking? supported) supported)]
                  (when (seq candidates)
                    (or (last (filter #(<= (long (EFFORT_RANK %)) (long want)) candidates))
                        (first candidates)))))))

(defn reasoning-effort-options
  "Exact rungs a caller may pin on this model through `:reasoning-effort`,
   weakest → strongest, or `[]` when the caller cannot choose its depth.

   The catalog decides: these are the `EFFORT_LADDER` rungs that the model's
   models.dev row advertises. A model without that evidence, a binary
   `:zai-thinking` switch and a `:server-managed` wire offer none."
  [api-style model-map]
  (if (caller-selectable-reasoning-effort? api-style model-map)
    (catalog-effort-values model-map)
    []))

(defn nearest-reasoning-effort
  "The rung of `reasoning-effort-options` closest to the rung `effort` names, or nil.

   An offered rung comes back unchanged. Otherwise the answer is the strongest
   offered rung below `effort`, or the weakest offered rung when every option sits
   above it (`clamp-effort`). This carries one chosen rung across models that offer
   different ladders. Nil when `effort` is not an `EFFORT_LADDER` rung or when the
   model offers no rung that matches the request."
  [api-style model-map effort]
  (let [wanted
        (normalize-reasoning-effort effort)

        options
        (reasoning-effort-options api-style model-map)]

    (when (and wanted (seq options)) (clamp-effort wanted options))))

(def THINKING_DISPLAY_OPTIONS
  "Values of the Claude adaptive `thinking.display` field, svar's default first.

   \"summarized\" streams a readable summary of the thinking. \"omitted\" sends an
   EMPTY `thinking` field and no `thinking_delta` events, so the answer can start
   sooner. An omitted block keeps its signature, so replay still works
   (docs.claude.com /en/docs/build-with-claude/thinking, \"Controlling thinking
   display\")."
  ["summarized" "omitted"])

(def ^:private ANTHROPIC_ADAPTIVE_THINKING
  "The thinking config every Claude adaptive-thinking request carries.

   `display` is NOT optional for us: it defaults to \"omitted\" on Fable 5.2 /
   Fable 5.1 / Fable 5 / Mythos 5 / Opus 5.5 / Opus 5 / Sonnet 5 / Opus 4.8 / Opus 4.7, so svar
   always names it. svar asks for the summary; the `:thinking-display` ask opt
   selects \"omitted\" instead (see `apply-thinking-display`)."
  {:type "adaptive" :display "summarized"})

(def ^:private ANTHROPIC_ADAPTIVE_NAME_PATTERN
  "Claude families that take ADAPTIVE thinking, by name.

   Fable 5.2 / Fable 5.1 / Fable 5 / Mythos 5 / Sonnet 5.5 / Sonnet 5 / Opus 5.5 / Opus 5 / Haiku 5.5 /
   Opus 4.8–4.7 reject
   manual budget_tokens; Opus 4.6 and Sonnet 4.6 still accept it but Anthropic marks it
   deprecated. Dot and dash aliases both match so Copilot-style ids
   (`claude-opus-4.8`) do not regress. This is the FALLBACK — `models.dev`
   decides first, see `anthropic-adaptive-thinking-model?`."
  #"(?i)^claude-(?:fable-5(?:[-.][12])?|mythos-5|sonnet-5(?:[-.]5)?|opus-5(?:[-.]5)?|haiku-5[-.]5|opus-4[-.][6-8]|sonnet-4[-.]6)(?:$|-)")

(defn- anthropic-adaptive-thinking-model?
  "Does this Claude model take ADAPTIVE thinking (`output_config.effort`) rather
   than manual `thinking.budget_tokens`?

   models.dev states the fact svar used to guess from the model NAME, so the
   catalog decides whenever it is unambiguous: a row advertising only `effort`
   options is adaptive, a row advertising only `budget_tokens` is manual. Rows
   that advertise BOTH (Opus 4.5, Opus 4.6, Sonnet 4.6) are genuinely ambiguous
   — `effort` there predates adaptive thinking — so the name pattern breaks the
   tie, as it does for rows the catalog does not carry at all (custom
   deployments, brand-new ids, hand-built model maps)."
  [model-map]
  (let [efforts?
        (seq (catalog-effort-values model-map))

        budget?
        (catalog-budget-tokens-option? model-map)]

    (cond (and efforts? (not budget?)) true
          (and budget? (not efforts?)) false
          :else (boolean (re-find ANTHROPIC_ADAPTIVE_NAME_PATTERN (str (:name model-map)))))))

(defn resolve-reasoning-effort
  "Resolve an exact provider-native reasoning effort for one model.

   Unlike `reasoning-extra-body`, this API does no abstract-level aliasing or
   translation: `effort` must name an `EFFORT_LADDER` rung that the model offers
   (`reasoning-effort-options`), or `:effective` is nil. The returned map is
   stable evidence callers can retain with a routed result."
  ([model-map effort] (resolve-reasoning-effort nil model-map effort))
  ([api-style model-map effort]
   (let [requested
         (when (string? effort) (str/lower-case (str/trim effort)))

         supported
         (reasoning-effort-options api-style model-map)

         raw-style
         (infer-reasoning-style api-style model-map)

         wire-style
         (if (and (= raw-style :anthropic-thinking) (not= api-style :anthropic))
           :openai-effort
           raw-style)

         effective
         (some #{(normalize-reasoning-effort effort)} supported)

         extra-body
         (when effective
           (case wire-style
             :openai-effort
             {:reasoning_effort effective}

             ;; `output_config.effort` is the Opus 4.5+ control; the
             ;; adaptive `thinking` block only belongs to families that actually
             ;; take it (Opus 4.6+ / Sonnet 5 / Fable 5.2 / Fable 5.1 / Fable 5).
             :anthropic-thinking
             (cond-> {:output_config {:effort effective}}
               (anthropic-adaptive-thinking-model? model-map)
               (assoc :thinking ANTHROPIC_ADAPTIVE_THINKING))

             :zai-effort
             {:thinking {:type "enabled"} :reasoning_effort effective}

             nil))]

     {:requested requested
      :effective effective
      :supported supported
      :wire-style wire-style
      :extra-body extra-body})))

(defn- anthropic-thinking-extra-body
  [model-map norm budget]
  (if (anthropic-adaptive-thinking-model? model-map)
    ;; No advertised thinking rung (`clamp-effort` → nil) still sends the adaptive
    ;; config: Anthropic's own default effort is a depth.
    (let [effort (clamp-effort (get-in REASONING_LEVELS [norm :anthropic-effort])
                               (supported-efforts model-map :anthropic-thinking))]
      (cond-> {:thinking ANTHROPIC_ADAPTIVE_THINKING}
        effort
        (assoc :output_config {:effort effort})))
    {:thinking {:type "enabled" :budget_tokens budget}}))

(defn- anthropic-adaptive-thinking?
  "True when requests to this model carry the adaptive thinking config: an
   adaptive Claude model that thinks on the Anthropic wire."
  [api-style model-map]
  (boolean (and (= api-style :anthropic)
                (:reasoning? model-map)
                (= :anthropic-thinking (infer-reasoning-style api-style model-map))
                (anthropic-adaptive-thinking-model? model-map))))

(defn- anthropic-adaptive-thinking-body
  "Thinking config for an adaptive Claude model when the caller named NO level.

   A level-less call keeps adaptive thinking explicit, with the same display as a
   leveled call. Without `output_config`, DEPTH stays with Anthropic's default
   effort, which is what \"no level\" means."
  [api-style model-map]
  (when (anthropic-adaptive-thinking? api-style model-map) {:thinking ANTHROPIC_ADAPTIVE_THINKING}))

(defn- normalize-thinking-display
  "The `THINKING_DISPLAY_OPTIONS` value that `v` names, or nil.

   Accepts a string or keyword in any case, such as `:omitted` or \"Summarized\"."
  [v]
  (when-let [s (cond (keyword? v) (name v)
                     (string? v) v)]
    (some #{(str/lower-case (str/trim s))} THINKING_DISPLAY_OPTIONS)))

(defn apply-thinking-display
  "Set `thinking.display` in an adaptive Claude request body.

   `display` is a `THINKING_DISPLAY_OPTIONS` value, as a string or keyword. The
   body comes back unchanged when `display` is nil or unknown, or when its
   `:thinking` is not adaptive: manual `budget_tokens` thinking, disabled
   thinking and other vendors have no display field."
  [extra-body display]
  (let [display (normalize-thinking-display display)]
    (if (and display (= "adaptive" (get-in extra-body [:thinking :type])))
      (assoc-in extra-body [:thinking :display] display)
      extra-body)))

(defn- zai-effort-rung
  "The `reasoning_effort` GLM will honor for `wanted`, or nil when it honors
   none — which means the turn must stop thinking rather than think heavily.

   `high` and `max` are GLM's baseline vocabulary: every `:zai-effort` row takes
   them. A LIGHTER rung is real only when models.dev advertises it for the exact
   model — GLM-5.3 sells \"low\", GLM-5.2 sells nothing below \"high\" — because
   z.ai answers an effort a model does not know with its heavy `max` default,
   the opposite of the short turn `:low` asked for. The catalog decides, never
   the model name."
  [wanted model-map]
  (when wanted
    (if (<= (long (EFFORT_RANK (get-in REASONING_LEVELS [:balanced :zai-effort])))
            (long (EFFORT_RANK wanted)))
      wanted
      (some #{wanted} (catalog-effort-values model-map)))))

(defn- weakest-accepted-effort
  "The effort rung that thinks LEAST among the rungs this model accepts.

   models.dev decides: `none` or `minimal` when the row sells one (GPT-5.1,
   GPT-5), else the weakest rung it sells (`low` on o3, `high` on a row that
   stops at `high`/`max`). Without catalog evidence the answer is
   `WEAKEST_THINKING_EFFORT`: an unadvertised `none` or `minimal` is a 400 on
   o-series and GPT-5 rows, and every reasoning row takes `low`."
  [model-map]
  (or (first (catalog-effort-values model-map)) WEAKEST_THINKING_EFFORT))

(defn- reasoning-off-extra-body
  "Extra-body for the `:off` level on `style`, the reasoning style of the wire.

   A wire with a thinking switch turns thinking off: `:zai-thinking`,
   `:zai-effort` and `:anthropic-thinking` on the Anthropic wire take
   `thinking: {type: \"disabled\"}`. `:openai-effort` has no switch, so `:off`
   asks for the least thinking the model accepts (`weakest-accepted-effort`)
   instead of leaving the provider's default depth, which is usually heavier.
   `:server-managed` answers nil: that server alone picks the depth."
  [style model-map]
  (case style
    (:zai-thinking :zai-effort :anthropic-thinking)
    {:thinking {:type "disabled"}}

    :openai-effort
    {:reasoning_effort (weakest-accepted-effort model-map)}

    nil))

(defn reasoning-extra-body
  "Translates an abstract reasoning level into provider-specific extra-body.
   Returns nil when:
     - the selected model is not flagged `:reasoning?`
     - the reasoning-style has no mapping in REASONING_LEVELS
     - `level` is nil / unknown AND the model is not a Claude adaptive-thinking
       model on the Anthropic wire. Those DO get a body without a level: the
       adaptive thinking config alone (see `anthropic-adaptive-thinking-body`).

   `:off` asks for NO thinking: `reasoning-off-extra-body` gives the wire shape
   per style, including the styles that cannot turn thinking off.

   Dispatches on the model's `:reasoning-style` first (explicit pin), falling
   back to inference from `api-style` when the model doesn't declare one.

   Callers pass the returned map through merge into their extra-body; silent
   nil keeps non-reasoning models untouched.

   Four-arity form takes an opts map:
     `:preserved-thinking?` — Z.ai-only. Emits `clear_thinking: false` inside
        the `:thinking` block, asking the server to retain reasoning_content
        from previous assistant turns (Preserved Thinking, GLM-5 / GLM-4.7).
        Callers using this MUST echo the complete, unmodified reasoning_content
        back to the API in subsequent assistant turns, otherwise cache hit
        rates and model quality degrade. No-op on non-z.ai reasoning styles
        and on the Coding Plan endpoint (which has preserved thinking on
        server-side by default, but setting the flag explicitly is harmless)."
  ([api-style model-map level] (reasoning-extra-body api-style model-map level nil))
  ([api-style model-map level {:keys [preserved-thinking?]}]
   (if-let [norm (normalize-reasoning-level level)]
     (when (:reasoning? model-map)
       (let [raw-style (infer-reasoning-style api-style model-map)
             ;; The emitted reasoning BODY must be valid for the WIRE, not just
             ;; the model's native convention. A model can be served across
             ;; wires — e.g. Claude Opus via GitHub Copilot's OpenAI-compatible
             ;; CHAT endpoint, or any Anthropic model behind an OpenAI proxy.
             ;; Anthropic's `{:thinking …}` / `:output_config` fields are
             ;; MEANINGLESS on an OpenAI-compatible wire: the endpoint silently
             ;; ignores them (so the model runs with NO reasoning — the "same
             ;; Opus is worse on Copilot" report) or 400s. On a non-Anthropic
             ;; wire, coerce an Anthropic-thinking pin to the OpenAI reasoning
             ;; knob (`reasoning_effort`) — the correct shape for chat
             ;; completions; ignored harmlessly if the proxy doesn't honor it.
             style (if (and (= raw-style :anthropic-thinking) (not= api-style :anthropic))
                     :openai-effort
                     raw-style)
             mapped (get-in REASONING_LEVELS [norm style])]

         (cond (= :off norm) (reasoning-off-extra-body style model-map)
               mapped (case style
                        :openai-effort
                        (when-let [effort (clamp-effort mapped
                                                        (supported-efforts model-map
                                                                           :openai-effort))]
                          {:reasoning_effort effort})

                        :anthropic-thinking
                        (anthropic-thinking-extra-body model-map norm mapped)

                        :zai-thinking
                        {:thinking (cond-> {:type mapped}
                                     ;; `clear_thinking: false` = keep reasoning_content
                                     ;; across turns. Only meaningful on Z.ai GLM-5 / 4.7+.
                                     preserved-thinking?
                                     (assoc :clear_thinking false))}

                        ;; GLM-5.2+ (DeepSeek-V4 mechanism): thinking is ON and the DEPTH
                        ;; is chosen by `reasoning_effort`. GLM's rungs are "low"/"high"/
                        ;; "max" — NOT OpenAI's low/medium/high — and they line up 1:1 with
                        ;; the abstract levels (`REASONING_LEVELS`): `:low` → "low",
                        ;; `:balanced` → "high", `:deep` → "max".
                        ;;
                        ;; "low" is the rung a row may not sell: GLM-5.2 stops at "high", and
                        ;; z.ai answers an effort a model does not know with its heavy "max"
                        ;; default rather than an error — the opposite of a quick turn. Not
                        ;; thinking is the only short turn left there, and it is verified live
                        ;; against z.ai's Anthropic endpoint: glm-5.2 honors `thinking:{type
                        ;; "disabled"}` (clean `text` answer, `stop_reason "end_turn"`, zero
                        ;; reasoning burn), whereas a small `max_tokens` cap just truncates
                        ;; mid-think and starves the answer (600-token cap → all thinking, no
                        ;; reply).
                        :zai-effort
                        (if-let [effort (zai-effort-rung mapped model-map)]
                          {:reasoning_effort effort
                           :thinking (cond-> {:type "enabled"}
                                       preserved-thinking?
                                       (assoc :clear_thinking false))}
                          {:thinking {:type "disabled"}})

                        nil))))
     ;; No level named: Claude adaptive models still get the adaptive config,
     ;; everything else keeps the historical silent nil.
     (anthropic-adaptive-thinking-body api-style model-map))))

;; =============================================================================
;; Provider-scoped model availability, pricing, and context limits
;; =============================================================================

(def ^:private GPT6_SOL_LUNA_MODELS
  ;; models.dev has no Sol/Luna rows at launch (2026-09-22), and the bundled
  ;; snapshot has no 6.1 Sol row. Use published API metadata until the catalog
  ;; catches up, shared across the three surfaces:
  ;; https://developers.openai.com/api/docs/models/gpt-6-sol
  ;; https://developers.openai.com/api/docs/models/gpt-6-luna
  ;; https://developers.openai.com/api/docs/models/gpt-6.1-sol
  ;; https://developers.openai.com/api/docs/models/gpt-6.2-sol
  ;; https://developers.openai.com/api/docs/models/gpt-6.2-astra
  (let [common {:context 922000
                ;; 1.05M total includes 128K output; enforce the input ceiling.
                :input-limit 922000
                :output-limit 128000
                :modalities {:input #{:text :image} :output #{:text}}
                :tool-call? true
                :attachment? true
                :reasoning-options [{:type "effort"
                                     :values ["none" "low" "medium" "high" "xhigh" "max"]}]
                ;; Chat Completions cannot combine tools with reasoning on these models.
                :api-style :openai-compatible-responses
                :reasoning-style :openai-effort
                :extra-body {:store false
                             :include ["reasoning.encrypted_content"]
                             :reasoning {:effort "medium" :summary "auto"}}}]
    {"gpt-6-sol" (assoc common
                   :display-name "GPT-6 Sol"
                   :pricing {:input 2.00
                             :cached-input 0.20
                             :cache-read 0.20
                             :cache-write 2.50
                             :output 10.00
                             :input-over-272k 4.00
                             :cached-input-over-272k 0.40
                             :cache-write-over-272k 5.00
                             :output-over-272k 15.00})
     "gpt-6-luna" (assoc common
                    :display-name "GPT-6 Luna"
                    :pricing {:input 0.10
                              :cached-input 0.01
                              :cache-read 0.01
                              :cache-write 0.125
                              :output 0.50
                              :input-over-272k 0.20
                              :cached-input-over-272k 0.02
                              :cache-write-over-272k 0.25
                              :output-over-272k 0.75})
     ;; 6.1 Sol drops the `none` effort and halves the cached-input rates.
     "gpt-6.1-sol" (assoc common
                     :display-name "GPT-6.1 Sol"
                     :reasoning-options [{:type "effort"
                                          :values ["low" "medium" "high" "xhigh" "max"]}]
                     :pricing {:input 2.00
                               :cached-input 0.10
                               :cache-read 0.10
                               :cache-write 2.50
                               :output 10.00
                               :input-over-272k 4.00
                               :cached-input-over-272k 0.20
                               :cache-write-over-272k 5.00
                               :output-over-272k 15.00})
     ;; 6.2 Sol keeps the 6.1 Sol efforts and rates.
     "gpt-6.2-sol" (assoc common
                     :display-name "GPT-6.2 Sol"
                     :reasoning-options [{:type "effort"
                                          :values ["low" "medium" "high" "xhigh" "max"]}]
                     :pricing {:input 2.00
                               :cached-input 0.10
                               :cache-read 0.10
                               :cache-write 2.50
                               :output 10.00
                               :input-over-272k 4.00
                               :cached-input-over-272k 0.20
                               :cache-write-over-272k 5.00
                               :output-over-272k 15.00})
     "gpt-6.2-astra" (assoc common
                       :display-name "GPT-6.2 Astra"
                       :reasoning-options [{:type "effort"
                                            :values ["low" "medium" "high" "xhigh" "max"]}]
                       :pricing {:input 8.00
                                 :cached-input 0.40
                                 :cache-read 0.40
                                 :cache-write 10.00
                                 :output 40.00
                                 :input-over-272k 16.00
                                 :cached-input-over-272k 0.80
                                 :cache-write-over-272k 20.00
                                 :output-over-272k 60.00})}))

;; Pricing data last verified: 2026-04-12.
;; USD per million tokens. Values drift — re-audit quarterly.
;; Authoritative sources:
;;   Anthropic:   https://docs.claude.com/en/docs/about-claude/models/pricing
;;   OpenAI:      https://openai.com/api/pricing/
;;   Google:      https://ai.google.dev/gemini-api/docs/pricing
;;   Z.ai / GLM:  https://docs.z.ai/guides/overview/pricing
;;   MiniMax:     https://platform.minimax.io/docs/guides/pricing-paygo
(def KNOWN_PROVIDER_MODELS
  ;; `:json-object-mode?` — flagged on models that benefit from sending
  ;; OpenAI's `response_format: {type: "json_object"}` automatically. The
  ;; GLM family is known to leak prose into `content` under `:deep` reasoning
  ;; without this flag, producing bare strings like `"Looking at..."` where
  ;; svar expects a JSON object. svar auto-injects on `:openai-compatible-chat`
  ;; api-style only; callers can override via the top-level
  ;; `:json-object-mode?` opt or by setting `:response_format` directly in
  ;; `:extra-body`.
  ;; Slimmed: pricing/context flow from models.dev catalog by default
  ;; (`internal/modelsdev`); overlays here add only what catalog can't
  ;; express — OpenAI long-context tiers (`:input-over-272k`), Anthropic
  ;; 5m/1h cache tiers, GLM `:json-object-mode?`, Copilot per-model wire
  ;; overrides (`:extra-body`, `:reasoning-style`).
  {:openai {"gpt-6-sol" (get GPT6_SOL_LUNA_MODELS "gpt-6-sol")
            "gpt-6-luna" (get GPT6_SOL_LUNA_MODELS "gpt-6-luna")
            "gpt-6.1-sol" (get GPT6_SOL_LUNA_MODELS "gpt-6.1-sol")
            "gpt-6.2-sol" (get GPT6_SOL_LUNA_MODELS "gpt-6.2-sol")
            "gpt-6.2-astra" (get GPT6_SOL_LUNA_MODELS "gpt-6.2-astra")
            ;; Long-context tier pricing (>272k tokens) — not in models.dev.
            "gpt-5.4" {:pricing
                       {:input-over-272k 5.00 :cached-input-over-272k 0.50 :output-over-272k 22.50}}
            "gpt-5.5" {:pricing {:input-over-272k 10.00
                                 :cached-input-over-272k 1.00
                                 :output-over-272k 45.00}}}
   :openai-codex
   ;; Codex prompt budgets are independent of retail product windows. The live
   ;; `/codex/models` catalog gives a 500K `context_window` for 6.2 Sol and 272K for
   ;; 6.2 Astra (checked 2026-11-17). Ultra is a client-side subagent workflow, not an
   ;; effort this single-inference client implements. `:min-gpt-version` retires every
   ;; older model; pricing flows from the shared GPT-6 rows. 6.1 Sol keeps the 272K
   ;; default of Codex's bundled catalog.
   {"gpt-6.1-sol" (assoc (get GPT6_SOL_LUNA_MODELS "gpt-6.1-sol")
                    :context 272000
                    :input-limit 272000)
    "gpt-6.2-sol" (assoc (get GPT6_SOL_LUNA_MODELS "gpt-6.2-sol")
                    :context 500000
                    :input-limit 500000)
    "gpt-6.2-astra" (assoc (get GPT6_SOL_LUNA_MODELS "gpt-6.2-astra")
                      :context 272000
                      :input-limit 272000)}
   :anthropic
   ;; Pricing/context flow from models.dev (`internal/modelsdev`). Overlay keeps
   ;; ONLY what the catalog can't supply: the 1-hour cache-write tier
   ;; (`:cache-write-1h`, ~2× input — models.dev ships a single `cache_write` = the
   ;; 5m rate, surfaced as `:cache-write-5m`), plus `:context` as svar's ENFORCED
   ;; pre-flight budget (may sit BELOW the catalog product/beta window — e.g. the
   ;; sonnets' 1M beta vs the 200K we enforce). FULL pricing stays only for models
   ;; the catalog lacks (mythos-5, sonnet-4, sonnet-4-20250514) or where the
   ;; catalog drifts from our metered retail rate (sonnet-5 → catalog 2/10 vs 3/15).
   {"claude-fable-5-2" {:pricing {:cache-write-1h 16.00} :context 1000000}
    "claude-fable-5-1" {:pricing {:cache-write-1h 20.00} :context 1000000}
    "claude-fable-5" {:pricing {:cache-write-1h 20.00} :context 1000000}
    "claude-mythos-5"
    {:pricing
     {:input 10.00 :cached-input 1.00 :cache-write-5m 12.50 :cache-write-1h 20.00 :output 50.00}
     :context 1000000}
    "claude-opus-5-5" {:pricing {:cache-write-1h 8.00} :context 1000000}
    "claude-opus-5" {:pricing {:cache-write-1h 10.00} :context 1000000}
    "claude-opus-4-8" {:pricing {:cache-write-1h 10.00} :context 1000000}
    "claude-opus-4-7" {:pricing {:cache-write-1h 10.00} :context 1000000}
    "claude-opus-4-6" {:pricing {:cache-write-1h 10.00} :context 1000000}
    "claude-opus-4-5" {:pricing {:cache-write-1h 10.00} :context 200000}
    "claude-sonnet-4"
    {:pricing
     {:input 3.00 :cached-input 0.30 :cache-write-5m 3.75 :cache-write-1h 6.00 :output 15.00}
     :context 200000}
    "claude-sonnet-4-6" {:pricing {:cache-write-1h 6.00} :context 200000}
    "claude-sonnet-5-5" {:pricing {:cache-write-1h 4.00} :context 1000000}
    "claude-sonnet-5"
    {:pricing
     {:input 3.00 :cached-input 0.30 :cache-write-5m 3.75 :cache-write-1h 6.00 :output 15.00}
     :context 200000}
    "claude-sonnet-4-5" {:pricing {:cache-write-1h 6.00} :context 200000}
    "claude-sonnet-4-20250514"
    {:pricing
     {:input 3.00 :cached-input 0.30 :cache-write-5m 3.75 :cache-write-1h 6.00 :output 15.00}
     :context 200000}
    ;; Haiku 5.5 bills a whole request at 5x once its input passes 100K tokens.
    ;; models.dev carries that tier only as `cost.tiers`, so the overlay states it.
    "claude-haiku-5-5" {:pricing {:cache-write-1h 0.20
                                  :input-over-100k 0.50
                                  :cached-input-over-100k 0.05
                                  :cache-write-5m-over-100k 0.625
                                  :cache-write-1h-over-100k 1.00
                                  :output-over-100k 2.50}
                        :context 1000000}
    "claude-haiku-4-5" {:pricing {:cache-write-1h 2.00} :context 200000}}
   :zai
   ;; Direct z.ai API — per-token billing. Pricing/context flow from models.dev
   ;; (`zai` provider — retail per-token rates). Overlay keeps ONLY the GLM
   ;; `:json-object-mode?` prose-leak guard, the deliberate `:output-limit 32768`
   ;; agentic cap, and `:context`. FULL entries stay for cloud models the catalog
   ;; lacks (minimax / gemma / qwen) and glm-4.6v's cached-input (catalog omits it).
   {"glm-4.6" {:context 200000 :json-object-mode? true}
    "glm-4.6v" {:pricing {:cached-input 0.05} :context 128000 :json-object-mode? true}
    "glm-4.7" {:context 200000 :json-object-mode? true}
    ;; `:output-limit` 32768 — a DELIBERATE agentic-responsiveness cap, not
    ;; just z.ai's hard ceiling. z.ai rejects max_tokens > 131072 with HTTP
    ;; 400, and the auto budget (context/4) is 50K–250K for these models, so
    ;; SOME overlay is mandatory to avoid 400ing every call. We cap LOWER
    ;; (32768) on purpose: GLM thinking is unbounded (`thinking.type:enabled`
    ;; has no budget — `budget_tokens` is accepted-but-ignored on the
    ;; Anthropic wire), and max_tokens caps thinking + content COMBINED. A
    ;; huge budget let GLM reason ~100K tokens and emit ZERO content; 32768
    ;; keeps coding turns bounded while leaving ample room for a real answer
    ;; (validated: merge / LRU-cache prompts produce code well within it).
    ;; `:output-ceiling` 131072 is that hard ceiling as data (live-checked: 131073
    ;; answers HTTP 400 code 1210 "range [1,131072]"). A caller that raises one
    ;; call via `:extra-body {:max_tokens N}` reads it from `context-budget`.
    "glm-5.1" {:context 200000 :output-limit 32768 :output-ceiling 131072 :json-object-mode? true}
    "glm-5.2" {:context 1000000 :output-limit 32768 :output-ceiling 131072 :json-object-mode? true}
    ;; GLM-5.3 shipped on the Coding Plan first: models.dev carries it under
    ;; `zai-coding-plan` / `zhipuai-coding-plan` but NOT yet under retail `zai`,
    ;; so this overlay is the only source of its metadata on every z.ai surface
    ;; (all three share `:pricing-source :zai`). Rates mirror glm-5.2 retail —
    ;; what the plan meters overage at, and what the catalog quotes for glm-5.3
    ;; on the gateways that already list it. The effort rungs are the catalog's
    ;; own: unlike glm-5.2, GLM-5.3 sells a "low".
    ;; GLM-5.4 (2026-11-23) is on the Coding Plan only. models.dev lists it under
    ;; `zai-coding-plan` / `zhipuai-coding-plan` with zero cost and no retail `zai`
    ;; row, and z.ai publishes no API price yet. So this overlay is its only source.
    ;; The rates mirror glm-5.3 retail until z.ai publishes the GLM-5.4 price. The
    ;; catalog gives the 1M context, the 131072 output ceiling and the effort rungs.
    "glm-5.4" {:pricing {:input 1.40 :cached-input 0.26 :output 4.40}
               :context 1000000
               :output-limit 32768
               :output-ceiling 131072
               :json-object-mode? true
               :reasoning-options [{:type "effort" :values ["low" "high" "max"]}]}
    "glm-5.3" {:pricing {:input 1.40 :cached-input 0.26 :output 4.40}
               :context 1000000
               :output-limit 32768
               :output-ceiling 131072
               :json-object-mode? true
               :reasoning-options [{:type "effort" :values ["low" "high" "max"]}]}
    ;; GLM-5.3-Flash is live on both the Coding Plan and direct API, but the
    ;; 2026-08-26 models.dev catalog has only gateway rows — no retail `zai`
    ;; row. Use Z.ai's stable list rates; its half-price launch promotion ends
    ;; 2026-09-09 and must not leave long-lived budget accounting underpriced.
    "glm-5.3-flash" {:pricing {:input 0.15 :cached-input 0.03 :output 0.50}
                     :context 1000000
                     :output-limit 32768
                     :output-ceiling 131072
                     :json-object-mode? true
                     :reasoning-options [{:type "effort" :values ["low" "high" "max"]}]}
    ;; GLM-5.3-FlashX is the same model on z.ai's fast lane at 2.5x the Flash
    ;; per-token rate, on the direct API and the Coding Plan alike. The catalog
    ;; has no row for it (it has none for glm-5.3-flash either), so this overlay
    ;; is its only source on every z.ai surface; every field but pricing mirrors
    ;; Flash.
    "glm-5.3-flashx" {:pricing {:input 0.375 :cached-input 0.075 :output 1.25}
                      :context 1000000
                      :output-limit 32768
                      :output-ceiling 131072
                      :json-object-mode? true
                      :reasoning-options [{:type "effort" :values ["low" "high" "max"]}]}
    "glm-5-turbo"
    {:context 200000 :output-limit 32768 :output-ceiling 131072 :json-object-mode? true}
    "glm-5v-turbo"
    {:context 200000 :output-limit 32768 :output-ceiling 131072 :json-object-mode? true}
    "minimax-m2.7:cloud" {:pricing {:input 0.30 :output 1.20} :context 200000}
    "gemma4:31b-cloud" {:pricing {:input 0.30 :output 0.90} :context 128000}
    "qwen3.5:397b-cloud" {:pricing {:input 1.20 :output 5.00} :context 128000}}
   ;; :zai-coding inherits :zai's overlay table via `:provider-model-source :zai`
   ;; declared on the provider — no duplicate model map.
   :github-copilot
   ;; Copilot /models reports total context for GPT reasoning models, but the
   ;; prompt/input budget is smaller because 128K output is reserved. svar's
   ;; `:context` is input budget for pre-flight checks.
   ;; Claude on Copilot routes through the NATIVE Anthropic wire
   ;; (`:api-style :anthropic` → `{base}/messages`). Probed live 2026-06-16
   ;; against api.{individual,business}.githubcopilot.com: `/v1/messages`
   ;; returns 200 with `copilot_usage` token details AND honours
   ;; `cache_control` prompt caching. `/chat/completions` exists only at the
   ;; ROOT (not under /v1) and — critically — does NOT cache the prompt
   ;; prefix, so agent loops re-read the same context every turn and
   ;; "repeat the same work over and over". svar briefly routed Claude
   ;; through `:openai-compatible-chat` (commit 33e2f0fc73) and then pushed
   ;; `reasoning_effort` (commit 30e03c1258) which spiralled agent loops
   ;; (sessions 52983a42 / 831cedee, 14 iterations). Returning to the
   ;; Anthropic wire fixes the cache regression at its root; consumers must
   ;; supply a `…/v1` base-url so `{base}/messages` resolves to
   ;; `…/v1/messages` (the vis Copilot provider does this).
   ;;
   ;; Depth is the CALLER's: `:reasoning-style :anthropic-thinking`. The
   ;; spiral came from `reasoning_effort` — an OpenAI chat-completions field —
   ;; pushed on the OpenAI-compatible wire, where Anthropic's own controls are
   ;; unreadable and the proxy picked the depth itself. `/v1/messages` reads
   ;; the NATIVE fields, so `reasoning-extra-body` emits exactly the
   ;; `{:thinking {:type "adaptive"} :output_config {:effort …}}` this catalog
   ;; already sends to api.anthropic.com for the same model, and the OpenAI
   ;; knob is never emitted on an `:api-style :anthropic` wire at all.
   ;; `:server-managed` hid the control and pinned every Copilot Claude turn to
   ;; the proxy's own depth with no way to ask for less — Gemini and Grok below
   ;; keep it because they ride the OpenAI-compatible wire, which is the wire
   ;; the lever actually misfires on.
   {"claude-opus-5.5" {:pricing {:input 0.0 :output 0.0}
                       :api-style :anthropic
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
    "claude-opus-5" {:pricing {:input 0.0 :output 0.0}
                     :api-style :anthropic
                     :reasoning? true
                     :reasoning-style :anthropic-thinking}
    "claude-opus-4.8" {:pricing {:input 0.0 :output 0.0}
                       :api-style :anthropic
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
    "claude-opus-4.7" {:pricing {:input 0.0 :output 0.0}
                       :api-style :anthropic
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
    ;; Several Claude rows once carried Anthropic-native context copied
    ;; verbatim (`:context 1000000`) or stale Copilot caps (`144000`).
    ;; Both distort `auto-params` and pre-flight checks. Let refreshed
    ;; models.dev supply Copilot limits (currently 200K total / 168K
    ;; input for Opus 4.8 / 4.7 / 4.6 / Sonnet 4.6).
    "claude-opus-4.6" {:pricing {:input 0.0 :output 0.0}
                       :api-style :anthropic
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
    "claude-opus-4.5" {:pricing {:input 0.0 :output 0.0}
                       :context 160000
                       :api-style :anthropic
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
    "claude-sonnet-4" {:pricing {:input 0.0 :output 0.0}
                       :context 216000
                       :api-style :anthropic
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
    "claude-sonnet-4.6" {:pricing {:input 0.0 :output 0.0}
                         :api-style :anthropic
                         :reasoning? true
                         :reasoning-style :anthropic-thinking}
    "claude-sonnet-5.5" {:pricing {:input 0.0 :output 0.0}
                         :api-style :anthropic
                         :reasoning? true
                         :reasoning-style :anthropic-thinking}
    "claude-sonnet-5" {:pricing {:input 0.0 :output 0.0}
                       :api-style :anthropic
                       :reasoning? true
                       :reasoning-style :anthropic-thinking}
    "claude-fable-5.2" {:pricing {:input 0.0 :output 0.0}
                        :api-style :anthropic
                        :reasoning? true
                        :reasoning-style :anthropic-thinking}
    "claude-fable-5" {:pricing {:input 0.0 :output 0.0}
                      :api-style :anthropic
                      :reasoning? true
                      :reasoning-style :anthropic-thinking}
    "claude-sonnet-4.5" {:pricing {:input 0.0 :output 0.0}
                         :context 144000
                         :api-style :anthropic
                         :reasoning? true
                         :reasoning-style :anthropic-thinking}
    "claude-haiku-5.5" {:pricing {:input 0.0 :output 0.0}
                        :api-style :anthropic
                        :reasoning? true
                        :reasoning-style :anthropic-thinking}
    "claude-haiku-4.5" {:pricing {:input 0.0 :output 0.0}
                        :context 144000
                        :api-style :anthropic
                        :reasoning? true
                        :reasoning-style :anthropic-thinking}
    "gpt-5" {:pricing {:input 0.0 :output 0.0}
             :context 128000
             :api-style :openai-compatible-responses
             :reasoning-style :openai-effort
             :extra-body {:store false
                          :include ["reasoning.encrypted_content"]
                          :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5-mini" {:pricing {:input 0.0 :output 0.0}
                  :context 264000
                  :api-style :openai-compatible-responses
                  :reasoning-style :openai-effort
                  :extra-body {:store false
                               :include ["reasoning.encrypted_content"]
                               :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.1" {:pricing {:input 0.0 :output 0.0}
               :context 264000
               :api-style :openai-compatible-responses
               :reasoning-style :openai-effort
               :extra-body {:store false
                            :include ["reasoning.encrypted_content"]
                            :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.1-codex" {:pricing {:input 0.0 :output 0.0}
                     :context 272000
                     :api-style :openai-compatible-responses
                     :reasoning-style :openai-effort
                     :extra-body {:store false
                                  :include ["reasoning.encrypted_content"]
                                  :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.1-codex-max" {:pricing {:input 0.0 :output 0.0}
                         :context 272000
                         :api-style :openai-compatible-responses
                         :reasoning-style :openai-effort
                         :extra-body {:store false
                                      :include ["reasoning.encrypted_content"]
                                      :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.1-codex-mini" {:pricing {:input 0.0 :output 0.0}
                          :context 272000
                          :api-style :openai-compatible-responses
                          :reasoning-style :openai-effort
                          :extra-body {:store false
                                       :include ["reasoning.encrypted_content"]
                                       :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.3-codex" {:pricing {:input 0.0 :output 0.0}
                     :context 272000
                     :api-style :openai-compatible-responses
                     :reasoning-style :openai-effort
                     :extra-body {:store false
                                  :include ["reasoning.encrypted_content"]
                                  :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.4" {:pricing {:input 0.0 :output 0.0}
               :context 272000
               :api-style :openai-compatible-responses
               :reasoning-style :openai-effort
               :extra-body {:store false
                            :include ["reasoning.encrypted_content"]
                            :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.4-mini" {:pricing {:input 0.0 :output 0.0}
                    :context 272000
                    :api-style :openai-compatible-responses
                    :reasoning-style :openai-effort
                    :extra-body {:store false
                                 :include ["reasoning.encrypted_content"]
                                 :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.5" {:pricing {:input 0.0 :output 0.0}
               :context 272000
               :api-style :openai-compatible-responses
               :reasoning-style :openai-effort
               :extra-body {:store false
                            :include ["reasoning.encrypted_content"]
                            :reasoning {:effort "medium" :summary "detailed"}}}
    ;; Copilot's authenticated /models catalog caps Luna at 200K input;
    ;; its 328K total window includes up to 128K output.
    "gpt-5.6-luna" {:pricing {:input 0.0 :output 0.0}
                    :context 200000
                    :input-limit 200000
                    :api-style :openai-compatible-responses
                    :reasoning-style :openai-effort
                    :extra-body {:store false
                                 :include ["reasoning.encrypted_content"]
                                 :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.6-sol" {:pricing {:input 0.0 :output 0.0}
                   :context 922000
                   :api-style :openai-compatible-responses
                   :reasoning-style :openai-effort
                   :extra-body {:store false
                                :include ["reasoning.encrypted_content"]
                                :reasoning {:effort "medium" :summary "detailed"}}}
    "gpt-5.6-terra" {:pricing {:input 0.0 :output 0.0}
                     :context 922000
                     :api-style :openai-compatible-responses
                     :reasoning-style :openai-effort
                     :extra-body {:store false
                                  :include ["reasoning.encrypted_content"]
                                  :reasoning {:effort "medium" :summary "detailed"}}}
    ;; Astra's catalog window is 1.05M total, with 922K available for input.
    ;; `:context` is our pre-flight input budget; the catalog supplies the
    ;; separate input/output limits, effort options and metered pricing.
    "gpt-6-astra" {:context 922000
                   :api-style :openai-compatible-responses
                   :reasoning-style :openai-effort
                   :extra-body {:store false
                                :include ["reasoning.encrypted_content"]
                                :reasoning {:effort "medium" :summary "detailed"}}}
    ;; Upstream metadata while Copilot's catalog rolls out these IDs; this does
    ;; not establish account availability or a separately verified Copilot cap.
    "gpt-6-sol" (get GPT6_SOL_LUNA_MODELS "gpt-6-sol")
    "gpt-6-luna" (get GPT6_SOL_LUNA_MODELS "gpt-6-luna")
    "gpt-6.1-sol" (get GPT6_SOL_LUNA_MODELS "gpt-6.1-sol")
    "gpt-6.2-sol" (get GPT6_SOL_LUNA_MODELS "gpt-6.2-sol")
    "gpt-6.2-astra" (get GPT6_SOL_LUNA_MODELS "gpt-6.2-astra")
    "gpt-4.1" {:pricing {:input 0.0 :output 0.0} :context 128000}
    "gpt-4o" {:pricing {:input 0.0 :output 0.0} :context 128000}
    ;; Gemini + Grok on Copilot also gate reasoning server-side
    ;; (pi-ai `compat.supportsReasoningEffort: false`). The proxy
    ;; routes these to their upstream backends — Anthropic for Claude,
    ;; Google for Gemini, xAI for Grok — and the upstream APIs do not
    ;; accept a top-level `reasoning_effort`. Match Claude's policy:
    ;; flag reasoning capability but stop pushing client-side hints.
    "gemini-2.5-pro" {:pricing {:input 0.0 :output 0.0}
                      :context 128000
                      :reasoning? true
                      :reasoning-style :server-managed}
    "gemini-3-flash-preview" {:pricing {:input 0.0 :output 0.0}
                              :context 128000
                              :reasoning? true
                              :reasoning-style :server-managed}
    "gemini-3-pro-preview" {:pricing {:input 0.0 :output 0.0}
                            :context 128000
                            :reasoning? true
                            :reasoning-style :server-managed}
    "gemini-3.1-pro-preview" {:pricing {:input 0.0 :output 0.0}
                              :context 128000
                              :reasoning? true
                              :reasoning-style :server-managed}
    "grok-code-fast-1" {:pricing {:input 0.0 :output 0.0}
                        :context 128000
                        :reasoning? true
                        :reasoning-style :server-managed}}
   :openrouter
   {"gpt-4o" {:pricing {:input 2.50 :cached-input 1.25 :output 10.00} :context 128000}
    "claude-sonnet-4-6"
    {:pricing
     {:input 3.00 :cached-input 0.30 :cache-write-5m 3.75 :cache-write-1h 6.00 :output 15.00}
     :context 200000}
    "gemini-2.0-flash" {:pricing {:input 0.10 :cached-input 0.025 :output 0.40} :context 1000000}
    ;; Public Google Gemini retail pricing (long-context tiered) — indexed under
    ;; openrouter since it's the multi-provider gateway in svar's defaults;
    ;; `tokens/estimate-cost` flattens by model name across providers.
    "gemini-2.5-pro" {:pricing {:input 1.25
                                :cached-input 0.125
                                :output 10.00
                                :input-over-200k 2.50
                                :cached-input-over-200k 0.25
                                :output-over-200k 15.00}
                      :context 2000000}}
   :ollama {}
   ;; :lmstudio — user-supplied local models; pricing/context come from
   ;; the caller's `:models` config (no built-in catalog).
   :lmstudio {}})

;; =============================================================================
;; Derived compatibility maps
;; =============================================================================

(defn known-provider
  "Resolve a runtime provider id to its `KNOWN_PROVIDERS` config,
   following the `:provider-model-source` redirect so plan aliases
   (`:anthropic-coding-plan` of `:anthropic`; `:zai-coding-plan` /
   `:zai-coding` of `:zai` for model catalog) pick up `:exclude-models`,
   `:min-gpt-version`, `:llm-headers`, etc. from the shared base entry
   instead of re-stating them.

   Merge order: the source entry sits UNDER the alias entry so an alias
   may override a single field (e.g. its own `:base-url`) without
   dropping the rest of the shared policy.

   Without this resolver, alias entries that only carry a
   `:provider-model-source` pointer would silently lose every
   `(get KNOWN_PROVIDERS pid)` lookup result outside the explicit
   `provider-model-source` / `provider-pricing-source` accessors
   below — the exact failure mode behind session 52983a42's looping
   claude-sonnet-4.6 turn: alias registration found no `:context`, fell
   back to the 8192 default, and capped `max_tokens` at 2048.

   Returns nil when `provider-id` is unknown so callers can still
   distinguish 'unknown' from 'known with empty policy'."
  [provider-id]
  (when-let [direct (get KNOWN_PROVIDERS provider-id)]
    (if-let [source (:provider-model-source direct)]
      (merge (get KNOWN_PROVIDERS source) direct)
      direct)))

(defn- pid-visible?
  [pid model-name]
  (letfn [(parse-gpt-version [model-name]
            (when-let [[_ major minor] (re-find #"(?i)^gpt-(\d+)(?:\.(\d+))?" (str model-name))]
              [(Long/parseLong major) (Long/parseLong (or minor "0"))]))
          (version< [a b] (neg? (compare (vec a) (vec b))))]
    (let [known
          (known-provider pid)

          excluded
          (set (:exclude-models known))

          version
          (parse-gpt-version model-name)

          min-version
          (:min-gpt-version known)]

      (not (or (contains? excluded model-name)
               (and version min-version (version< version min-version)))))))

(defn- merged-provider-models
  "Catalog ⊕ overlay model map for one svar provider id (visible entries only).
   Same merge rules as `provider-model-entry` but enumerated."
  [pid]
  (let [overlay
        (get KNOWN_PROVIDER_MODELS (or (get-in KNOWN_PROVIDERS [pid :provider-model-source]) pid))

        catalog
        (modelsdev/provider-models (or (get-in KNOWN_PROVIDERS [pid :pricing-source])
                                       (get-in KNOWN_PROVIDERS [pid :provider-model-source])
                                       pid))]

    (reduce (fn [acc nm]
              (if-not (pid-visible? pid nm)
                acc
                (let [c
                      (get catalog nm)

                      o
                      (get overlay nm)

                      merged
                      (cond-> (merge c o)
                        (and (:pricing c) (:pricing o))
                        (assoc :pricing (merge (:pricing c) (:pricing o))))]

                  (assoc acc nm merged))))
            {}
            (into (set (keys catalog)) (keys overlay)))))

(def ^:const DEFAULT_CONTEXT_LIMIT
  "Fallback context window (tokens) for a model svar knows nothing about:
   absent from models.dev, absent from any provider overlay, and carrying no
   caller-supplied `:context`. Deliberately conservative — better to
   under-promise the window than advertise tokens the backend will silently
   truncate. Local providers (LM Studio / Ollama) should override this with a
   detected `:context` (see `models!`); this is only the true-unknown floor."
  8192)

(def MODEL_CONTEXT_LIMITS
  "Best-effort flattened model context limits for legacy token utilities.
    When a model exists on multiple providers with different contexts, the most
    conservative context is used. Provider-aware code should use
    provider-model-context instead."
  (assoc (reduce (fn [acc pid]
                   (reduce-kv (fn [macc model-name {:keys [context]}]
                                (if (nil? context)
                                  macc
                                  (update macc
                                          model-name
                                          (fn [existing]
                                            (if (nil? existing)
                                              (long context)
                                              (min (long existing) (long context)))))))
                              acc
                              (merged-provider-models pid)))
                 {}
                 (keys KNOWN_PROVIDERS))
    :default DEFAULT_CONTEXT_LIMIT))

(def MODEL_PRICING
  "Best-effort flattened model pricing for legacy token utilities.
    When a model exists on multiple providers, the lowest total pricing is chosen.
    Provider-aware code should NOT use this — use provider-model-pricing instead."
  (assoc (reduce (fn [acc pid]
                   (reduce-kv (fn [macc model-name {:keys [pricing]}]
                                (if-not pricing
                                  macc
                                  (let [pricing-total (+ (double (:input pricing 0.0))
                                                         (double (:output pricing 0.0)))]
                                    ;; Subscription/local providers advertise 0/0 for
                                    ;; routing; legacy cost utilities prefer paid rates.
                                    (if (zero? pricing-total)
                                      macc
                                      (update macc
                                              model-name
                                              (fn [existing]
                                                (if (or (nil? existing)
                                                        (< pricing-total
                                                           (+ (double (:input existing))
                                                              (double (:output existing)))))
                                                  pricing
                                                  existing)))))))
                              acc
                              (merged-provider-models pid)))
                 {}
                 (keys KNOWN_PROVIDERS))
    :default {:input 5.0 :output 15.0}))

;; =============================================================================
;; Configuration Defaults
;; =============================================================================

(def DEFAULT_TIMEOUT_MS
  "Default HTTP request timeout in milliseconds (5 minutes).
   Reasoning models (e.g. glm-5-turbo) may need extended time for chain-of-thought."
  300000)

(def DEFAULT_TTFT_TIMEOUT_MS
  "Default time-to-first-token timeout (ms) for streaming HTTP responses.
   Bounds the wait between sending the HTTP request and receiving response
   headers. On fire, raises `:svar.core/stream-ttft-timeout` and the caller
   thread's interrupt unparks the underlying `CompletableFuture.get`.

   120 000 ms (2 minutes) default. Long enough for a queued or cold-starting
   provider to answer — z.ai glm-5.1 has been observed sending first headers
   between 8 and 22 s, and a busy subscription endpoint can idle far longer
   before it commits — short enough that a wedged connection is surfaced
   inside one iteration instead of burning five minutes on silence. On fire
   the abort keeps its type (`failure/STREAM_WATCHDOG_ERROR_TYPES`), so with
   no output started the router treats it as transient and RETRIES on another
   provider rather than failing the turn. Disable per-call with
   `:ttft-timeout-ms nil`; pass a larger value for slow reasoning
   models with long pre-stream queues."
  120000)

(def DEFAULT_FIRST_BYTE_TIMEOUT_MS
  "Default first-byte timeout (ms) for a streaming response BODY: the ceiling on
   the gap between the response headers and the first byte of the stream. The
   idle watchdog enforces it in place of `DEFAULT_IDLE_TIMEOUT_MS` until one line
   has been read.

   120 000 ms (2 minutes). Callers may widen this independently for providers
   that accept a request before a long local-model prefill, or pass nil/0 to
   disable it. The inter-chunk `DEFAULT_IDLE_TIMEOUT_MS` takes over after the
   first byte."
  120000)

(def DEFAULT_IDLE_TIMEOUT_MS
  "Default idle-stream timeout (ms) for streaming HTTP responses. If no
   SSE bytes arrive for this long the underlying `InputStream` is closed
   and the call surfaces `:svar.core/stream-idle-timeout`. Distinct from
   `DEFAULT_TIMEOUT_MS` (whole-request cap): the idle watchdog tolerates
   arbitrarily long total durations as long as the stream keeps emitting
   bytes (content deltas, SSE `: ping` keepalives, or even blank
   separators — the watchdog resets on every `.readLine`, so it's
   ping-aware for free).

   2 minutes (120000 ms) is the considered sweet spot:
     - Matches Anthropic's own SDK proposal (anthropics/anthropic-sdk-
       typescript#867 suggests `120_000` per-request, #959 ships 90s
       default with ping-reset).
     - ~4× Anthropic's published `ping` interval (15-30 s) for safety.
     - Catches real hangs (e.g. z.ai glm streams that simply stop
       sending body frames after headers) in 2 minutes instead of
       forever — the original 5-minute `DEFAULT_TIMEOUT_MS` doesn't
       reliably fire on JDK 25 + HTTP/2 streaming.
     - Anthropic's documented worst case for legitimate extended
       thinking on Opus 4.5 is ~185 s with zero events (see
       anthropics/claude-agent-sdk-typescript#44). Callers running
       extended-thinking workloads should bump this to 240-300 s, or
       pass `:idle-timeout-ms nil` to disable.

   Disable per-call: `(svar/ask-code! router {... :idle-timeout-ms nil})`.

   45 s default. Catches genuinely hung streams (no SSE bytes, no
   keepalive pings) in well under a minute while still allowing the
   provider to take up to ~40 s between tokens during extended
   reasoning. The original 120 s default let timeouts blow the whole
   per-task budget."
  45000)

(def DEFAULT_SEMANTIC_TIMEOUT_MS
  "Default semantic-stream timeout (ms) for streaming HTTP responses.
   Nil by default: disabled unless caller opts in. If enabled and bytes
   keep arriving (SSE pings/comments) but no model/progress event arrives
   for this long, the stream is closed and surfaced as
   `:svar.core/stream-semantic-timeout`.

   Distinct from `DEFAULT_IDLE_TIMEOUT_MS`: idle watches transport
   liveness; semantic watches model progress. Enable per-call with e.g.
   `:semantic-timeout-ms 180000`.

   Both stream transports honor it, also a Responses session on a WebSocket.
   Model progress is text, reasoning, tool-call input, a new output item or the
   terminal event. Each progress event without text reaches `:on-chunk` with
   `:thinking-alive? true`, so a caller stall clock measures the same silence."
  nil)

(def DEFAULT_RETRY
  "Default retry policy for transient HTTP errors. The numbers live in
   `failure` beside the classification that decides when they are spent."
  {:max-retries failure/RETRY_MAX_ATTEMPTS
   :initial-delay-ms failure/RETRY_INITIAL_DELAY_MS
   :max-delay-ms failure/RETRY_MAX_DELAY_MS
   :multiplier failure/RETRY_MULTIPLIER})

(def DEFAULT_RATE_LIMIT_ROUTING
  "Default router-owned transient-retry policy (429/5xx/network).

   `:same-provider-delays-ms` — sleep schedule for same-provider retries.
   `:fallback-after-ms`       — hard cap on wall time the 429 phase can
                                consume (measured from the FIRST 429
                                caught). When the configured delay vector
                                is exhausted OR elapsed ≥ budget, the
                                router falls back to the next provider.
                                Each delay clamps to remaining budget so
                                the loop never overshoots.
   `:respect-retry-after?`    — honor server `Retry-After` header value
                                in place of the configured delay; the
                                clamp to remaining budget still applies.
   `:fallback-provider?`      — when budget is exhausted, fall back to
                                the next provider/model. Set false to
                                surface the rate-limit error to the
                                caller instead.
   `:fail-fast?`              — when true, a 429 skips the same-provider
                                retries and ends the phase at once. Other
                                transient failures keep the ladder. A
                                caller that picks its own replacement
                                route (an agent parent) sets this.

   The budget is `failure/RETRY_PHASE_BUDGET_MS`: the low-level HTTP ladder
   and this loop are the same same-provider phase seen at two layers, and it
   has to outlast the `Retry-After` values Anthropic / OpenAI / z.ai answer
   with under quota pressure — one refused minute, then another, is normal, and
   a cap below them turns a throttle the provider itself scheduled into a hard
   failure."
  {:same-provider-delays-ms failure/RETRY_DELAY_LADDER_MS
   :fallback-after-ms failure/RETRY_PHASE_BUDGET_MS
   :respect-retry-after? true
   :fallback-provider? true})

(def DEFAULT_OUTPUT_RESERVE
  "Default number of tokens to reserve for model output.
   0 means no reservation — let the API handle overflow naturally."
  0)

;; =============================================================================
;; Model metadata lookup + fallback inference
;; =============================================================================

(defn- name-suggests-vision?
  "Name-only vision guess, with the one trap the catalog taught us: OpenAI's
   `gpt-4o(-mini)?-search-preview` ids match the `gpt-4o` vision pattern but
   served text only. models.dev dropped their rows on 2026-09-22, so without
   this guard the name re-invents the vision the catalog used to deny — and
   an image block sent there is a 400 that repeats on every replay of that
   attachment (see router_decisions_test)."
  [m vision-pattern]
  (and (not (re-find #"search-preview" m)) (boolean (re-find vision-pattern m))))

(defn- regex-infer-metadata
  [model-name]
  (let [m (str/lower-case (or model-name ""))]
    (cond (re-find #"mini|haiku|flash|lite|small|nano" m)
          {:intelligence :medium
           :speed :fast
           :capabilities (cond-> #{:chat}
                           (name-suggests-vision? m #"vision|claude|gemini|gpt-4o|glm.*v|pixtral")
                           (conj :vision))}
          (re-find #"reasoner|thinking" m)
          {:intelligence :frontier :speed :slow :capabilities #{:chat}}
          (re-find #"opus|frontier" m) {:intelligence :frontier
                                        :speed :slow
                                        :capabilities (cond-> #{:chat}
                                                        (re-find #"claude" m)
                                                        (conj :vision))}
          (re-find #"sonnet|gpt-4o|gpt-5|pro|large|gemini-2\.[0-9]-pro|gemini-2\.5" m)
          {:intelligence :high
           :speed :medium
           :capabilities
           (cond-> #{:chat}
             (name-suggests-vision? m #"vision|claude|gemini|gpt-4o|gpt-5|pixtral|glm.*v")
             (conj :vision))}
          :else {:intelligence :medium
                 :speed :medium
                 :capabilities (cond-> #{:chat}
                                 (re-find #"vision|glm.*v|pixtral" m)
                                 (conj :vision))})))

(defn model-key-variants
  "Catalog/overlay lookup keys for a model name, tolerant of the dotted vs
   dashed version separator. vis's canonical id and `KNOWN_MODEL_METADATA` are
   DASHED (`claude-opus-4-8`); the Copilot overlay in `KNOWN_PROVIDER_MODELS`
   is DOTTED (`claude-opus-4.8`). Without this, a dashed name reaching the
   Copilot provider misses the overlay → `:api-style` falls back to
   `:openai-compatible-chat` (the /chat/completions wire, no prompt cache) and
   Claude-on-Copilot 404s / loses caching. We try the name AS-IS first (so
   `gpt-5.4` / `glm-5.2` hit their dotted keys directly), then the dot↔dash
   variants in the numeric version tail."
  [name]
  (let [s (str name)]
    (distinct [s (str/replace s #"(\d)\.(\d)" "$1-$2") ; dotted → dashed (4.8 → 4-8)
               (str/replace s #"(\d)-(\d)" "$1.$2")]))) ; dashed → dotted (4-8 → 4.8)

(defn lookup-by-model-variants
  "First value from map `m` matching any `model-key-variants` of `name`, or nil."
  [m name]
  (some #(get m %) (model-key-variants name)))

(defn infer-model-metadata
  "Returns provider-independent model metadata.
    Infers the tier from the name and refines it with the KNOWN_MODEL_METADATA entry
    (tolerant of dotted/dashed version separators); keys an entry omits keep the
    inferred value. Explicit fields in model-map override both."
  [{:keys [name] :as model-map}]
  (let [base
        (merge (regex-infer-metadata name) (lookup-by-model-variants KNOWN_MODEL_METADATA name))

        inferred
        (assoc base :name name)]

    (merge inferred (dissoc model-map :name))))

(defn normalize-model
  "Normalizes a model entry: {:name \"gpt-4o\"} -> full provider-independent model metadata."
  [model-map]
  (when (and (:name model-map) (not (str/blank? (str (:name model-map)))))
    (infer-model-metadata model-map)))

(defn- configured-model-inputs
  [known provider-map]
  (let [configured
        (:models provider-map)

        defaults
        (:default-models known)]

    (cond (:prepend-default-models? known) (concat defaults configured)
          (seq configured) configured
          :else defaults)))

(defn- conj-model-once
  [models model]
  (if (some #(= (:name %) (:name model)) models) models (conj models model)))

(defn- parse-gpt-version
  "Extract comparable GPT version [major minor] from ids such as
   gpt-4o, gpt-5, gpt-5.3-codex, or gpt-5.4-mini. Non-GPT ids return nil."
  [model-name]
  (when-let [[_ major minor] (re-find #"(?i)^gpt-(\d+)(?:\.(\d+))?" (str model-name))]
    [(Long/parseLong major) (Long/parseLong (or minor "0"))]))

(defn- version< [a b] (neg? (compare (vec a) (vec b))))

(defn provider-excluded-model?
  "True when a provider-scoped catalog marks a model unavailable.
   Provider config may add `:exclude-models` as exact model names and/or
   `:min-gpt-version` such as [5 3] to hide older GPT family models.
   Uses `known-provider` so plan aliases inherit exclusion lists from
   the base entry they redirect to."
  [provider-id model-name]
  (let [known
        (known-provider provider-id)

        excluded
        (set (:exclude-models known))

        version
        (parse-gpt-version model-name)

        min-version
        (:min-gpt-version known)]

    (or (contains? excluded model-name) (and version min-version (version< version min-version)))))

(def ^:private preview-pattern #"[-:]preview(?=[-:]|$)")

(defn- model-line
  "`[line version]` of a model id, or nil when the id has no version after its name:
   `glm-5.2` gives `[[\"glm-\" \"\"] [5 2]]`. Models of one line differ only in their version,
   so `glm-5.2` and `glm-5.3` share a line and `glm-5-turbo` has its own. A `-preview` part
   and a date at the end are not part of the line: `qwen4-max-preview` is on the line of
   `qwen3.8-max`, and `deepseek-v4-flash-0731` on the line of `deepseek-v4.1-flash`."
  [model-name]
  (when-let [[_ prefix major minor tail] (re-matches #"([a-z][a-z-]*)(\d+)(?:-(\d{1,2}))?((?:-.*)?)"
                                                     (modelsdev/model-key model-name))]
    [[prefix
      (-> tail
          (str/replace #"-(?:\d{4}|\d{8}|\d{4}-\d{2}-\d{2})$" "")
          (str/replace #"-preview(?=-|$)" ""))] [(parse-long major) (parse-long (or minor "0"))]]))

(def ^:private current-line-versions
  "Line → newest version of the `MODEL_ORDER` `:current` models on it."
  (reduce (fn [acc model]
            (let [[line version] (model-line model)]
              (update acc line #(if (and % (version< version %)) % version))))
          {}
          (:current MODEL_ORDER)))

(defn- line-version-order
  "`compare` of `model-name`'s version with the newest current model of its line, or 0
   when no current model is on that line."
  ^long [model-name]
  (let [[line version] (model-line model-name)]
    (long (or (some->> (current-line-versions line)
                       (compare version))
              0))))

(defn hidden-model?
  "True when model lists leave `model-name` out on every provider: stealth models
   (`STEALTH_MODEL_NAMES`) and previews. A preview of a version newer than the current
   model of its line stays listed, such as `qwen4-max-preview` next to `qwen3.8-max`.
   Matching ignores case, an aggregator's `vendor/` prefix and dotted versus dashed version
   separators. Hiding affects listings only: a model configured by name still routes.
   `outdated-model?` adds the rules that depend on the provider."
  [model-name]
  (let [k (modelsdev/model-key model-name)]
    (boolean (or (contains? STEALTH_MODEL_NAMES k)
                 (and (re-find preview-pattern k) (not (pos? (line-version-order k))))))))

(defn- provider-model-source
  "Catalog id used to look up `KNOWN_PROVIDER_MODELS` (the svar wire/policy
   overlay) for a given runtime provider id. Honours
   `:provider-model-source` so plan tiers inherit their model overlay
   from the base provider — keeps the resolver one-liner intentional
   (we don't want `known-provider`'s recursive merge here; the
   models.dev lookup wants the bare catalog key)."
  [provider-id]
  (or (get-in KNOWN_PROVIDERS [provider-id :provider-model-source]) provider-id))

(defn- provider-pricing-source
  "Catalog provider-id used to resolve pricing/context/modalities from
   models.dev. Honors `:pricing-source` overlay (e.g. `:openai-codex` →
   `:openai` for retail metering, `:zai-coding` → `:zai-coding-plan` for
   id-mapping). Defaults to `provider-model-source`."
  [provider-id]
  (or (get-in KNOWN_PROVIDERS [provider-id :pricing-source]) (provider-model-source provider-id)))

(defn- local-provider?
  "True when `provider-id`'s built-in endpoint runs on this machine, as Ollama's and
   LM Studio's do."
  [provider-id]
  (boolean (some->> (known-provider provider-id)
                    :base-url
                    (re-find #"^https?://(?:localhost|127\.0\.0\.1)(?:[:/]|$)"))))

(def ^:private min-version-patterns
  "`MIN_MODEL_VERSIONS` as [pattern min-version] pairs. A pattern captures the major version
   after its family prefix and a one- or two-digit minor, which a date or a parameter count
   such as `8b` never forms."
  (mapv (fn [[prefix min-version]]
          [(re-pattern (str "(?:^|-)" prefix "-?(\\d+)(?:-(\\d{1,2})(?=[-:]|$))?")) min-version])
        MIN_MODEL_VERSIONS))

(defn outdated-model?
  "True when `provider-id`'s model lists leave `model-name` out as outdated: its version is
   older than its family's `MIN_MODEL_VERSIONS` entry, a `MODEL_ORDER` `:current` model is a
   newer version of its line (`glm-5.3` replaces `glm-5.2`), it is a dated Claude snapshot, which
   Anthropic also serves under an undated alias, or the provider's models.dev catalog marks
   it deprecated. Local providers such as Ollama and LM Studio list every model they serve.
   Like `hidden-model?`, this affects listings only."
  [provider-id model-name]
  (let [k (modelsdev/model-key model-name)]
    (and (not (local-provider? provider-id))
         (boolean (or (some (fn [[pattern min-version]]
                              (when-let [[_ major minor] (re-find pattern k)]
                                (version< [(parse-long major) (parse-long (or minor "0"))]
                                          min-version)))
                            min-version-patterns)
                      (neg? (line-version-order k))
                      (re-find #"(?:^|-)claude-.+-\d{8}$" k)
                      (= "deprecated"
                         (:status (lookup-by-model-variants (modelsdev/provider-models
                                                              (provider-pricing-source provider-id))
                                                            model-name))))))))

(def ^:private non-chat-name-pattern
  "A name part that marks a media, speech or embedding model, such as `gpt-image-1`, `wan3.0-video`,
   `kling-v3.0-t2v`, `tts-1`, `qwen-audio-3.0-asr-flash`, `gpt-realtime` or `text-embedding-3-large`."
  #"(?i)(?:^|[-_./:])(?:image|video|t2v|i2v|r2v|t2i|tts|asr|audio|realtime|speech|transcribe|whisper|embedding|dall-e|stable-diffusion|wav2vec|canary|eleven)(?=$|[-_./:\d])")

(defn chat-model?
  "True unless `model-name` cannot answer an agent turn: the provider's catalog lists no text
   output for it, or its name marks a media, speech or embedding model. A model without catalog
   data counts as a chat model unless its name marks it."
  [provider-id model-name]
  (let [catalog
        (lookup-by-model-variants (modelsdev/provider-models (provider-pricing-source provider-id))
                                  model-name)

        output
        (get-in catalog [:modalities :output])]

    (not (or (and (seq output) (not (contains? output :text)))
             (re-find non-chat-name-pattern (str model-name))))))

(defn provider-model-visible?
  "True when model lists offer `model-name` for `provider-id`: the provider's filters allow it
   (`provider-excluded-model?`), it is a `chat-model?`, and neither `hidden-model?` nor
   `outdated-model?` leaves it out."
  [provider-id model-name]
  (not (or (provider-excluded-model? provider-id model-name)
           (not (chat-model? provider-id model-name))
           (hidden-model? model-name)
           (outdated-model? provider-id model-name))))

(defn- line-limits
  "Token limits of the newest model on `model-name`'s line in `catalog-models`, for a model
   that the provider serves before models.dev lists it. Alibaba Token Plan serves
   `qwen4-max-preview` so: without the limits of `qwen3.8-max` it gets the 8192-token default
   window, and every agent turn fails its context check. Prices stay unknown."
  [catalog-models model-name]
  (when-let [[line] (model-line model-name)]
    (some->> catalog-models
             (keep (fn [[id entry]]
                     (let [[id-line version] (model-line id)]
                       (when (and (= line id-line) (or (:context entry) (:input-limit entry)))
                         [version entry]))))
             (sort-by first compare)
             last
             second
             (#(select-keys % [:context :input-limit :output-limit])))))

(defn provider-model-entry
  "Returns provider-scoped entry for a provider/model, or nil if excluded.

   Composition:
     1. Catalog entry from models.dev (pricing, context, modalities,
        capability flags, family, knowledge cutoff, release dates) —
        looked up under `:pricing-source` if declared, else `:id`.
     2. svar overlay from KNOWN_PROVIDER_MODELS (wire/policy keys:
        `:api-style`, `:reasoning-style`, `:json-object-mode?`,
        `:extra-body`, plus any pricing/context overrides).

   Overlay wins on conflicts. Pricing maps deep-merge so an overlay
   can override a single rate without dropping `:cache-read` /
   `:cache-write` from the catalog."
  [provider-id model-name]
  (when-not (provider-excluded-model? provider-id model-name)
    (let [overlay
          (lookup-by-model-variants (get KNOWN_PROVIDER_MODELS (provider-model-source provider-id))
                                    model-name)

          catalog-models
          (modelsdev/provider-models (provider-pricing-source provider-id))

          catalog
          (or (lookup-by-model-variants catalog-models model-name)
              (line-limits catalog-models model-name))]

      (when (or overlay catalog)
        (cond-> (merge catalog overlay)
          (and (:pricing catalog) (:pricing overlay))
          (assoc :pricing (merge (:pricing catalog) (:pricing overlay))))))))

(defn provider-model-pricing
  "Returns provider-scoped pricing for provider/model, falling back to flattened MODEL_PRICING."
  [provider-id model-name]
  (or (:pricing (provider-model-entry provider-id model-name))
      (get MODEL_PRICING model-name)
      (:default MODEL_PRICING)))

(defn provider-model-context
  "Returns provider-scoped context window for provider/model, falling back to flattened MODEL_CONTEXT_LIMITS."
  [provider-id model-name]
  (or (:context (provider-model-entry provider-id model-name))
      (get MODEL_CONTEXT_LIMITS model-name)
      (:default MODEL_CONTEXT_LIMITS)))

(defn provider-base-url
  "Sane default base-url svar knows for `provider-id` (honours plan-tier
   `:provider-model-source` inheritance). Vis provider extensions use this as
   their `:base-url` preset and override it only for local/custom endpoints
   (e.g. ollama, lmstudio). Returns nil for unknown providers."
  [provider-id]
  (or (get-in KNOWN_PROVIDERS [provider-id :base-url])
      (get-in KNOWN_PROVIDERS [(provider-model-source provider-id) :base-url])))

(def ^:private DEFAULT_PROMPT_CACHE
  "Prompt-cache policy of a provider without its own `:prompt-cache` entry:
   explicit breakpoints on the 5-minute tier."
  {:strategy :explicit-breakpoints :ttl :5m})

(def ^:private PROMPT_CACHE_TTL_MS
  "Lifetime of each prompt-cache tier, in milliseconds."
  {:5m 300000 :1h 3600000})

(defn- known-provider-policy
  "Policy `k` of `provider-id`, a keyword or string, with plan-tier
   `:provider-model-source` inheritance, or nil."
  [provider-id k]
  (let [id (if (string? provider-id) (keyword provider-id) provider-id)]
    (or (get-in KNOWN_PROVIDERS [id k]) (get-in KNOWN_PROVIDERS [(provider-model-source id) k]))))

(defn provider-prompt-cache
  "Prompt-cache policy svar knows for `provider-id`, with plan-tier
   `:provider-model-source` inheritance. `:strategy` is `:explicit-breakpoints`
   (the caller marks cache anchors) or `:server-continuation` (the caller keeps one
   `open-session`). `:ttl` is the tier (`:5m` or `:1h`) and `:ttl-ms` its lifetime.
   `provider-id` is a keyword or a string."
  [provider-id]
  (let [policy (merge DEFAULT_PROMPT_CACHE (known-provider-policy provider-id :prompt-cache))]
    (assoc policy :ttl-ms (get PROMPT_CACHE_TTL_MS (:ttl policy)))))

(defn provider-fast-modes
  "Map of fast modes for `provider-id`, in display order, or nil. Plan tiers
   inherit the modes of their `:provider-model-source`. Each mode has a request
   `:service-tier` and a `:cost-multiplier` for all billed token classes.
   `provider-id` is a keyword or a string."
  [provider-id]
  (known-provider-policy provider-id :fast-modes))

(defn server-fallbacks-wire
  "The Anthropic `fallbacks` body value for a request to `model-name` on `provider-id`,
   or nil when that provider or model has no server-side refusal fallback.

   `fallbacks` is `\"default\"` (or `:default`): Anthropic picks the fallback model for
   the refusal category. Else it is a list of model names or `{:model …}` maps: the
   requested model is removed, duplicates are removed and at most three stay, as the
   API requires. An empty result gives nil."
  [provider-id model-name fallbacks]
  (let [{:keys [models]}
        (known-provider-policy provider-id :server-fallback)

        model
        (some-> model-name
                str)]

    (when (and models fallbacks model (re-find (re-pattern models) model))
      (if (contains? #{"default" :default} fallbacks)
        "default"
        (not-empty (into []
                         (comp (map #(if (map? %) % {:model (str %)}))
                               (remove #(= model (str (or (:model %) (get % "model")))))
                               (distinct)
                               (take 3))
                         fallbacks))))))

(defn fast-mode-router
  "Apply the mode in `modes-by-provider` to each router entry that supports it.
   Leave all other entries unchanged so a fallback does not inherit the tier."
  [router modes-by-provider]
  (let [tier-for (fn [{:keys [id]}]
                   (get-in (provider-fast-modes id) [(get modes-by-provider id) :service-tier]))]
    (if-not (some tier-for (:providers router))
      router
      (update router
              :providers
              (fn [providers]
                (mapv (fn [provider]
                        (if-let [tier (tier-for provider)]
                          (assoc-in provider [:extra-body :service_tier] tier)
                          provider))
                      providers))))))

(defn provider-default-models
  "Sane default model NAMES (vec of strings) svar curates for `provider-id`,
   honouring plan-tier `:provider-model-source` inheritance. This is the SINGLE
   source of truth: vis provider extensions use it as their `:default-models`
   preset and override only when they want a different curated set. Empty vec
   for unknown providers."
  [provider-id]
  (->> (or (get-in KNOWN_PROVIDERS [provider-id :default-models])
           (get-in KNOWN_PROVIDERS [(provider-model-source provider-id) :default-models]))
       (keep (fn [m]
               (cond (string? m) m
                     (map? m) (:name m))))
       vec))

(def ^:private model-order-slots
  "Ranks behind `sort-models`: every `MODEL_ORDER` model by `modelsdev/model-key`, one
   slot after them for unlisted models without a listed family member, and the last slot
   for special models."
  (let [listed
        (map modelsdev/model-key (concat (:current MODEL_ORDER) (:previous MODEL_ORDER)))

        unlisted
        (count listed)]

    {:ranks (zipmap listed (range)) :unlisted unlisted :special (inc unlisted)}))

(def ^:private family-anchors
  "models.dev family → `[[rank release-date] ...]` of the `MODEL_ORDER` models in it,
   best rank first."
  (delay (let [anchors (for [[k rank] (:ranks model-order-slots)
                             :let [{:keys [families release-date]} (modelsdev/model-facts k)]
                             family families]

                         [family [rank release-date]])]
           (update-vals (group-by first anchors) #(vec (sort-by first (map second %)))))))

(def ^:private special-model-pattern
  "Dated snapshots and preview, experimental, alpha, beta or free variants."
  #"-\d{8}$|-\d{4}-\d{2}-\d{2}$|[-:](?:preview|exp|experimental|alpha|beta|free)(?=[-:]|$)")

(def ^:private special-model-statuses #{"alpha" "beta" "deprecated"})

(defn- release-order
  "Order key for a `yyyy-mm-dd` release date, newest first; undated models sort last."
  [date]
  (- (long (or (some-> date
                       str
                       (str/replace "-" "")
                       parse-long)
               0))))

(defn- unlisted-slot
  "`[rank offset release-order]` for a model `MODEL_ORDER` does not name. It goes just
   before the best-ranked listed model of its models.dev family that is not newer than
   it, or after the family's last listed model when all of them are newer. A model
   without a listed family member goes after every listed model, in the order it was
   given: without a family, a release date says little about rank."
  [{:keys [families release-date]}]
  (let [order
        (release-order release-date)

        anchors
        (->> families
             (mapcat #(get @family-anchors %))
             distinct
             (sort-by first))

        not-newer
        (when release-date
          (first (filter (fn [[_ anchor-date]]
                           (and anchor-date (not (pos? (compare anchor-date release-date)))))
                         anchors)))]

    (cond not-newer [(first not-newer) -1 order]
          (seq anchors) [(first (last anchors)) 1 order]
          :else [(:unlisted model-order-slots) 0 0])))

(defn- provider-lead-models
  "Model names `provider-id` lists ahead of the canonical order (`:lead-models`)."
  [provider-id]
  (or (get-in KNOWN_PROVIDERS [provider-id :lead-models])
      (get-in KNOWN_PROVIDERS [(provider-model-source provider-id) :lead-models])))

(def ^:private model-version-pattern
  "First version in a `modelsdev/model-key`: a one- or two-digit major after the start, a dash
   or a letter, then an optional dashed one- or two-digit minor. A parameter count such as
   `72b`, a context size such as `32k` and a date never form one."
  #"(?<![^a-z-])(\d{1,2})(?![\dbk])(?:-(\d{1,2})(?=[-:]|$))?")

(defn- model-version
  "`[major minor]` of a `modelsdev/model-key` - `[5 6]` for `gpt-5-6-terra`, `[3 0]` for
   `kimi-k3` - or nil when it names no version."
  [k]
  (when-let [[_ major minor] (re-find model-version-pattern k)]
    [(parse-long major) (parse-long (or minor "0"))]))

(defn- model-vendor
  "Leading letters of a `modelsdev/model-key`, which name its vendor's model line: `claude`,
   `gpt`, or `qwen` for `qwen3-8-max`."
  [k]
  (or (re-find #"^[a-z]+" k) ""))

(defn- model-order-facts
  "What `sort-models` orders `model` by: its `:lead` index, `:vendor`, `:version-order` -
   newest first, unversioned last - and `:rank` - `[rank offset release-order]`, nil for a
   special model."
  [provider-catalog lead model]
  (let [model-map
        (if (map? model) model {:name model})

        model-name
        (str (:name model-map))

        k
        (modelsdev/model-key model-name)

        row
        (lookup-by-model-variants provider-catalog model-name)

        facts
        (modelsdev/model-facts model-name)

        family
        (or (:family model-map) (:family row))

        lead-index
        (.indexOf ^java.util.List lead k)

        ranks
        (:ranks model-order-slots)]

    {:lead (if (neg? lead-index) (count lead) lead-index)
     :vendor (model-vendor k)
     :version-order (if-let [[major minor] (model-version k)]
                      [0 (- (long major)) (- (long minor))]
                      [1 0 0])
     :rank (cond (contains? special-model-statuses (or (:status model-map) (:status row))) nil
                 (contains? ranks k) [(get ranks k) 0 0]
                 (or (contains? SPECIAL_MODEL_NAMES k) (re-find special-model-pattern k)) nil
                 :else (unlisted-slot {:families (cond-> (set (:families facts))
                                                   family
                                                   (conj family))
                                       :release-date (or (:release-date model-map)
                                                         (:release-date row)
                                                         (:release-date facts))}))}))

(defn sort-models
  "`models` - names, or maps with `:name` - best first, returned as a vector of the same
   elements. A vendor's models stay together, newest version first: `gpt-6-luna` comes
   before `gpt-5.6-sol`. Vendors - the leading letters of an id, such as `claude` or `gpt` -
   follow their best model in `MODEL_ORDER`, which also ranks models of one version. A model
   the order does not name ranks next to a listed model of its models.dev family by release
   date, else after every listed model; vendors without a ranked model keep their given
   order. Dated snapshots, previews, aliases, helper models and models the provider marks
   alpha, beta or deprecated go last, grouped the same way.

   With `provider-id`, that provider's `:lead-models` come first, and its models.dev
   rows supply release dates, families and status. A model map's own `:family`,
   `:release-date` and `:status` win over the catalog."
  ([models] (sort-models nil models))
  ([provider-id models]
   (let [provider-catalog
         (if provider-id (modelsdev/provider-models (provider-pricing-source provider-id)) {})

         lead
         (mapv modelsdev/model-key (provider-lead-models provider-id))

         special-rank
         [(:special model-order-slots) 0 0]

         model-facts
         (mapv #(model-order-facts provider-catalog lead %) models)

         vendor-ranks
         (reduce (fn [acc {:keys [vendor rank]}]
                   (let [rank
                         (or rank special-rank)

                         best
                         (get acc vendor)]

                     (assoc acc vendor (if (and best (<= (compare best rank) 0)) best rank))))
                 {}
                 model-facts)

         vendor-positions
         (reduce-kv (fn [acc i {:keys [vendor]}]
                      (if (contains? acc vendor) acc (assoc acc vendor i)))
                    {}
                    model-facts)]

     (->> (map (fn [{:keys [lead vendor version-order rank]} model]
                 [[lead (if rank 0 1) (vendor-ranks vendor) (vendor-positions vendor) version-order
                   (or rank special-rank)] model])
               model-facts
               models)
          (sort-by first)
          (mapv second)))))

;; =============================================================================
;; Provider normalization
;; =============================================================================

(defn- explicit-capabilities
  "The `:capabilities` the CALLER wrote for one configured model, as a set, or nil.

   Config is the only place a human can tell svar something the catalog cannot know
   — a local `llava`, a private gateway deployment, a model released after this
   catalog snapshot — so an explicit set outranks every inference below it."
  [model-map]
  (when (and (map? model-map) (seq (:capabilities model-map))) (set (:capabilities model-map))))

(defn- with-vision-capability
  "Decide `:vision` for ONE model from the strongest evidence available, and write
   the verdict into `:capabilities`.

   Precedence, strongest first:
     1. `:capabilities` from the caller's own config (`explicit-capabilities`).
     2. `:vision?` DISCOVERED from the provider's own `/models` body — LiteLLM's
        `supports_vision`, LM Studio's `vision` capability. The endpoint that will
        serve the request outranks any static table.
     3. models.dev `:modalities :input`, authoritative BOTH ways whenever the catalog
        carries the row. It ADDS the vision the name heuristic misses (Copilot's
        proxied Claude/GPT, every OpenRouter slug, `mistral-medium-latest`, `o3`) and
         REMOVES the vision the name heuristic invents (`gpt-4o-transcribe` matches
         the `gpt-4o` pattern but takes no images), so an image block sent there is
         a 400 that repeats on every replay of that attachment.
     4. Whatever KNOWN_MODEL_METADATA or the name regex guessed — the only evidence
        left for a provider the catalog does not carry (Ollama, LM Studio, a custom
        base-url), where a wrong guess is the caller's to override via 1."
  [explicit model]
  (let [inputs
        (set (get-in model [:modalities :input]))

        sees?
        (cond (some? explicit) (contains? explicit :vision)
              (some? (:vision? model)) (boolean (:vision? model))
              (seq inputs) (contains? inputs :image)
              :else (contains? (set (:capabilities model)) :vision))

        capabilities
        (set (or (:capabilities model) #{:chat}))]

    (assoc model :capabilities (if sees? (conj capabilities :vision) (disj capabilities :vision)))))

(defn provider-model-metadata
  "Metadata for ONE model AS THIS PROVIDER SERVES IT: name inference ⊕ the provider's
   catalog/overlay row ⊕ the capability verdict of `with-vision-capability`.

   `infer-model-metadata` answers a provider-INDEPENDENT question from the model NAME,
   so it cannot know that Copilot proxies vision-capable Claude, that an OpenRouter
   slug is multimodal, or that one `gpt-4o` variant takes no images at all. Callers
   that hold a provider id and a model name but no built router — Vis' image gate is
   the one that matters — get here exactly the verdict `normalize-provider` reaches,
   at map arithmetic cost and with no I/O.

   `provider-id` may be nil (an unknown or caller-defined provider): the catalog layer
   is then skipped and inference stands."
  [provider-id model-map]
  (let [model-map
        (if (map? model-map) model-map {:name (str model-map)})

        normalized
        (infer-model-metadata model-map)

        entry
        (when provider-id (provider-model-entry provider-id (:name normalized)))]

    (with-vision-capability (explicit-capabilities model-map) (merge normalized entry model-map))))

(defn- apply-image-input-policy
  "Provider-level VETO on image input: `:image-input? false` strips `:vision` from
   every model this provider serves, whatever the catalog or the model name says.

   Capability is two independent facts and a model that has one can still lack the
   other. The MODEL may be multimodal while the ENDPOINT in front of it refuses to
   deserialize an image content part at all — a real gateway answers
   `unknown variant image_url, expected text` with HTTP 400 for models models.dev
   lists as taking image input. A 400 is not a preference, so this veto outranks
   even a `:capabilities` set written per model; a provider that later grows image
   support drops the flag (or sets it `true`) and the catalog decides again."
  [image-input? model]
  (if (false? image-input?) (update model :capabilities #(disj (set %) :vision)) model))

(defn- add-wire-capabilities
  "Stamp the CAPABILITY facts every surface needs onto one normalized model:
   the reasoning style the request path will actually use, whether the caller
   may pick a depth and which exact rungs it may pin, and the verbosity and
   thinking-display controls the wire accepts.

   They are decided HERE because they are decided by the WIRE, and only the
   router knows which wire a model rides: the model's own `:api-style` wins over
   the provider's (the request path does the same `or`), so Copilot Claude is
   `:anthropic` while Copilot GPT is `:openai-compatible-responses` under one
   provider id. A channel that re-derives this from a provider keyword instead
   ends up asking whether the id is `:openai-codex` — and then Copilot GPT loses
   a knob its endpoint accepts."
  [provider-api-style model]
  (let [api-style
        (or (:api-style model) provider-api-style)

        verbosity
        (infer-verbosity-style api-style model)

        effort-options
        (reasoning-effort-options api-style model)]

    (cond-> (assoc model :reasoning-effort? (caller-selectable-reasoning-effort? api-style model))
      (:reasoning? model)
      (assoc :reasoning-style (infer-reasoning-style api-style model))

      (seq effort-options)
      (assoc :reasoning-effort-options effort-options)

      verbosity
      (assoc :verbosity-style
        verbosity :verbosity-options
        VERBOSITY_LEVELS)

      ;; Only adaptive Claude on the Anthropic wire has a `thinking.display`
      ;; field; `apply-thinking-display` leaves every other body unchanged.
      (anthropic-adaptive-thinking? api-style model)
      (assoc :thinking-display-style
        :anthropic-display :thinking-display-options
        THINKING_DISPLAY_OPTIONS))))

(defn keyword-body
  "`body` with every string map key, at any depth, turned into a keyword of the
   same name. Svar reads `:extra-body` with keyword keys, while configuration,
   clients and extensions send JSON with string keys. Each layer is converted
   once where it enters svar, so a configured `\"reasoning\"` replaces or joins
   svar's `:reasoning` instead of being serialized next to it.

   The keywords have no namespace: a JSON name such as `\"svar/tools\"` never
   stands for one of svar's own `:svar/*` options, and every name serializes back
   exactly as it arrived. When one map spells a member both ways, the keyword
   entry wins."
  [body]
  (cond (map? body) (reduce-kv (fn [acc k v]
                                 (let [v' (keyword-body v)]
                                   (cond (string? k) (let [kw (keyword nil k)]
                                                       (cond-> (dissoc acc k)
                                                         (not (contains? body kw))
                                                         (assoc kw v')))
                                         (identical? v v') acc
                                         :else (assoc acc k v'))))
                               body
                               body)
        (sequential? body) (mapv keyword-body body)
        :else body))

(defn normalize-provider
  "Normalizes a provider entry:
    - resolves :base-url from KNOWN_PROVIDERS if not provided
    - derives :priority from vector index
    - derives :root from first model
    - merges provider-independent model metadata with provider-scoped pricing/context

   Uses `known-provider` for the policy lookup so plan-tier aliases
   inherit `:exclude-models`, `:llm-headers`, default
   models, and any other shared field from their base entry; only the
    tier-local overrides (`:base-url`, ...) win on conflict.

   `:image-input? false` on the provider (or on its KNOWN_PROVIDERS entry) vetoes
   `:vision` for every model it serves — see `apply-image-input-policy`."
  [idx provider-map]
  (let [id
        (:id provider-map)

        known
        (known-provider id)

        base-url
        (or (:base-url provider-map) (:base-url known))

        exclude-models
        (set (concat (:exclude-models known) (:exclude-models provider-map)))

        api-style
        (or (:api-style provider-map) (:api-style known) :openai-compatible-chat)

        image-input?
        (if (contains? provider-map :image-input?)
          (:image-input? provider-map)
          (:image-input? known))

        models
        (->> (configured-model-inputs known provider-map)
             (map #(cond-> % (and (map? %) (:extra-body %)) (update :extra-body keyword-body)))
             (keep (fn [m]
                     (when-let [normalized (normalize-model m)]
                       (when-not (contains? exclude-models (:name normalized))
                         (add-wire-capabilities
                           api-style
                           (apply-image-input-policy
                             image-input?
                             (provider-model-metadata id (if (map? m) m normalized))))))))
             (reduce conj-model-once []))

        root-name
        (:name (first models))]

    (when-not id (throw (ex-info "Provider :id is required" {:provider provider-map})))
    (when-not base-url
      (throw (ex-info (str "Provider :base-url required for unknown provider " id
                           ". Known providers: " (str/join ", " (map name (keys KNOWN_PROVIDERS))))
                      {:type :svar/unknown-provider :id id})))
    (when (empty? models)
      (throw (ex-info (str "Provider " id " has no models") {:type :svar/no-models :id id})))
    (cond-> {:id id
             :api-key (:api-key provider-map)
             :base-url base-url
             :api-style api-style
             :priority idx
             :root root-name
             :models models}
      (some? (or (:stateless-items? provider-map) (:stateless-items? known)))
      (assoc :stateless-items?
        (boolean (or (:stateless-items? provider-map) (:stateless-items? known))))

      (some? (or (:responses-path provider-map) (:responses-path known)))
      (assoc :responses-path (or (:responses-path provider-map) (:responses-path known)))

      (some? (:cache-account provider-map))
      (assoc :cache-account (:cache-account provider-map))

      (some? (or (:llm-headers provider-map) (:llm-headers known)))
      (assoc :llm-headers (merge (:llm-headers known) (:llm-headers provider-map)))

      (some? (or (:extra-body provider-map) (:extra-body known)))
      (assoc :extra-body (merge (:extra-body known) (keyword-body (:extra-body provider-map)))))))

;; =============================================================================
;; Context limit lookup
;; =============================================================================

(defn context-limit
  "Returns provider-agnostic conservative context window size for a model.

   Params:
   `model` - String. Model name.
   `context-limits` - Map, optional. Override map (merged defaults from config).

   Returns:
   Integer. Conservative context tokens."
  (^long [^String model] (context-limit model MODEL_CONTEXT_LIMITS))
  (^long [^String model context-limits]
   (or (get context-limits model)
       ;; Try partial matching for versioned model names
       (some (fn [[k v]]
               (when (and (string? k) (str/includes? model k)) v))
             context-limits)
       (:default context-limits))))

;; =============================================================================
;; Router internals — time / observability windows
;; =============================================================================

(def ^:const DEFAULT_PROMPT_CACHE_WINDOW
  "Number of recent, fresh requests summarized per provider/model route."
  8)

(def ^:const DEFAULT_PROMPT_CACHE_FRESH_FOR_MS
  "Conservative observation-freshness horizon. Both Anthropic's default cache
   and OpenAI's shortest documented in-memory retention cover five minutes."
  300000)

(def ^:private MAX_PROMPT_CACHE_SAMPLE_TOKENS
  "Defensive ceiling for one provider usage reading."
  1000000000000)

(def ^:private router-default-opts
  {:window-ms 60000
   :cooldown-ms 60000
   :max-wait-ms 30000
   :transient-status-codes failure/TRANSIENT_STATUS_CODES
   :rate-limit DEFAULT_RATE_LIMIT_ROUTING
   :prompt-cache {:window-size DEFAULT_PROMPT_CACHE_WINDOW
                  :fresh-for-ms DEFAULT_PROMPT_CACHE_FRESH_FOR_MS}
   ;; Circuit breaker defaults
   :failure-threshold 5
   :recovery-ms 60000
   :stream-recovery-delays-ms failure/STREAM_RECOVERY_DELAYS_MS
   :auth-retry-delays-ms failure/AUTH_RETRY_DELAYS_MS})

(def ^:private INTELLIGENCE_ORDER {:frontier 4 :high 3 :medium 2 :low 1})

;; NOTE: there is intentionally no COST_ORDER — the `:cost` strategy
;; dispatches on the real `:pricing {:input N :output M}` attached to
;; every normalized model (and falls back to a `:cost :low|:medium|:high`
;; tag for legacy/synthetic fixtures). A keyword-rank table would
;; quietly prefer a `:medium` $5/1M model over a `:high` $0.50/1M
;; model, which is the opposite of what the strategy promises.

(def ^:private SPEED_ORDER {:fast 3 :medium 2 :slow 1})

(defn- router-now-ms ^long [router] ((:clock router)))

(defn- router-elapsed-ms
  "Reading of the router's `:elapsed-clock`, for retry budgets and elapsed times
   only. Never compare it with `router-now-ms`: their origins differ."
  ^long [router]
  ((or (:elapsed-clock router) (:clock router))))

(defn- router-prune-window
  [router entries]
  (let [cutoff (- (router-now-ms router) (long (:window-ms router)))]
    (filterv (fn [e]
               (let [^long ts (if (map? e) (:ts e) e)]
                 (> ts cutoff)))
      entries)))

;; =============================================================================
;; Circuit Breaker — three-state: :closed → :open → :half-open → :closed
;; =============================================================================

(defn- cb-state
  "Returns the effective circuit breaker state for a provider, accounting for
   time-based open→half-open transitions."
  [router ps]
  (let [state (or (:cb-state ps) :closed)]
    (if (and (= state :open)
             (:cb-open-until ps)
             (>= (router-now-ms router) (long (:cb-open-until ps))))
      :half-open
      state)))

(defn- cb-available?
  "Returns true if the circuit breaker allows a request."
  [router ps]
  (let [state (cb-state router ps)]
    (or (= state :closed) (= state :half-open))))

(defn- cb-record-failure!
  "Records a failure. Transitions closed→open after threshold, half-open→open immediately."
  [router provider-id is-rate-limit?]
  (let [now
        (router-now-ms router)

        recovery-ms
        (long (if is-rate-limit? (:cooldown-ms router) (:recovery-ms router)))

        threshold
        (long (:failure-threshold router))]

    (swap! (:state router) update
      provider-id
      (fn [ps]
        (let [current-state
              (cb-state router ps)

              new-failures
              (unchecked-inc (long (or (:cb-failures ps) 0)))]

          (if (or (= current-state :half-open) (>= new-failures threshold))
            (do (trove/log! {:level :warn
                             :data {:provider provider-id
                                    :cb-state :open
                                    :recovery-ms recovery-ms
                                    :failures new-failures
                                    :trigger (if is-rate-limit? :rate-limit :transient-error)}
                             :msg "Circuit breaker opened"})
                (assoc ps
                  :cb-state :open
                  :cb-failures new-failures
                  :cb-open-until (+ now recovery-ms)))
            (assoc ps :cb-failures new-failures)))))))

(defn- cb-record-success!
  "Records a success. Transitions half-open→closed, resets failure count."
  [router provider-id]
  (swap! (:state router) update
    provider-id
    (fn [ps]
      (let [current-state (cb-state router ps)]
        (if (= current-state :half-open)
          (do (trove/log! {:level :info
                           :data {:provider provider-id}
                           :msg "Circuit breaker closed (probe succeeded)"})
              (assoc ps
                :cb-state :closed
                :cb-failures 0
                :cb-open-until nil))
          ;; In closed state, reset consecutive failures on success
          (assoc ps :cb-failures 0))))))

;; =============================================================================
;; Budget — pre-flight rejection when cumulative spend exceeds limits
;; =============================================================================

(defn- budget-check!
  "Throws if the router's token budget is exhausted. Called before each request."
  [router]
  (when-let [budget (:budget router)]
    (let [{:keys [total-tokens total-cost]} @(:budget-state router)
          max-tokens (:max-tokens budget)
          max-cost (:max-cost budget)]

      (when (and max-tokens (>= (long total-tokens) (long max-tokens)))
        (throw (ex-info "Token budget exhausted"
                        {:type :svar/budget-exhausted
                         :budget budget
                         :spent {:tokens total-tokens :cost total-cost}})))
      (when (and max-cost (>= (double total-cost) (double max-cost)))
        (throw (ex-info "Cost budget exhausted"
                        {:type :svar/budget-exhausted
                         :budget budget
                         :spent {:tokens total-tokens :cost total-cost}}))))))

(declare estimate-cost)

(defn- budget-record!
  "Records token usage and cost against the router's budget.

   Reads the Phase A canonical usage shape —
   `{:input-tokens N :output-tokens N :input-tokens-details {...}
   :total-tokens N}` — where `:input-tokens` is ALWAYS TOTAL (inclusive
   across providers). No provider branching needed any more."
  [router _provider-id model-name api-usage]
  (when (:budget-state router)
    (let [input-tokens
          (long (or (:input-tokens api-usage) 0))

          output-tokens
          (long (or (:output-tokens api-usage) 0))

          total-tokens
          (long (or (:total-tokens api-usage) (+ input-tokens output-tokens)))

          pricing-map
          {model-name (provider-model-pricing _provider-id model-name)}

          cost
          (estimate-cost model-name input-tokens output-tokens pricing-map {:api-usage api-usage})]

      (swap! (:budget-state router) (fn [bs]
                                      (-> bs
                                          (update :total-tokens + total-tokens)
                                          (update :total-cost + (:total-cost cost))))))))

;; =============================================================================
;; Provider prompt-cache observability
;; =============================================================================

(defn- prompt-cache-token-count
  "A malformed provider usage envelope is no reason to break routing telemetry."
  ^long [value]
  (if (number? value)
    (let [n (double value)]
      (cond (Double/isNaN n) 0
            (Double/isInfinite n) 0
            (<= n 0.0) 0
            (>= n (double MAX_PROMPT_CACHE_SAMPLE_TOKENS)) MAX_PROMPT_CACHE_SAMPLE_TOKENS
            :else (long n)))
    0))

(defn- prompt-cache-percent
  ^long [part total]
  (if (pos? (long total))
    (min 100 (long (Math/round (* 100.0 (/ (double part) (double total))))))
    0))

(defn- prompt-cache-route [scope provider-id model] [scope provider-id (str model)])

(defn- prompt-cache-status-for
  [router scope provider-id model]
  (when-let [{:keys [state] meter-window-size :window-size meter-fresh-for-ms :fresh-for-ms}
             (:prompt-cache-meter router)]
    (let [route (prompt-cache-route scope provider-id model)
          samples (get-in @state [:routes route])]

      (when (seq samples)
        (let [window-size (long meter-window-size)
              fresh-for-ms (long meter-fresh-for-ms)
              now (router-now-ms router)
              latest-at (long (:at-ms (peek samples)))
              latest-age (max 0 (- now latest-at))
              fresh (filterv #(<= (max 0 (- now (long (:at-ms %)))) fresh-for-ms) samples)
              input (reduce + 0 (map :input-tokens fresh))
              cached (reduce + 0 (map :cache-read-tokens fresh))
              hits (count (filter #(pos? (long (:cache-read-tokens %))) fresh))
              requests (count fresh)]

          (cond-> {:kind :provider-prompt-cache
                   :provider-id provider-id
                   :model (str model)
                   :fresh? (<= latest-age fresh-for-ms)
                   :latest-age-ms latest-age
                   :fresh-for-ms fresh-for-ms
                   :window-size window-size
                   :sample-count requests}
            (pos? requests)
            (assoc :hit-requests
              hits :input-tokens
              input :cache-read-tokens
              cached :token-read-percent
              (prompt-cache-percent cached input) :request-hit-percent
              (prompt-cache-percent hits requests))))))))

(defn prompt-cache-status
  "Returns Svar's cache-identity- and route-local provider prompt-cache summary,
   or nil before a measured request. `:token-read-percent` is cache-read input
   divided by total input; `:request-hit-percent` is requests with any cache read
   divided by measured requests. Only samples no older than `:fresh-for-ms`
   contribute. A stale route remains identifiable with `:fresh? false` and zero
   samples, but carries no misleading rate. The cache identity is never returned.
   This is provider prompt caching, not Responses WebSocket continuation; session
   transport counters report that separately."
  ([router]
   (when-let [[scope provider-id model] (get @(:state (:prompt-cache-meter router)) :latest-route)]
     (prompt-cache-status-for router scope provider-id model)))
  ([router scope provider-id model] (prompt-cache-status-for router scope provider-id model)))

(defn- record-prompt-cache!
  [router scope provider-id model api-usage request-start-ms]
  (let [input
        (prompt-cache-token-count (:input-tokens api-usage))

        cached
        (min input
             (prompt-cache-token-count (get-in api-usage [:input-tokens-details :cache-read])))]

    (when (and scope (pos? input))
      (let [{:keys [state] meter-window-size :window-size meter-fresh-for-ms :fresh-for-ms}
            (:prompt-cache-meter router)

            window-size
            (long meter-window-size)

            fresh-for-ms
            (long meter-fresh-for-ms)

            route
            (prompt-cache-route scope provider-id model)

            now
            (router-now-ms router)

            cutoff
            (- now fresh-for-ms)

            ;; Provider cache retention is measured from request start, not response
            ;; completion. A long reasoning call therefore ages its own observation.
            sample
            {:at-ms (long (or request-start-ms now)) :input-tokens input :cache-read-tokens cached}]

        (swap! state (fn [meter]
                       (let [active-routes
                             (into {}
                                   (filter (fn [[_ samples]]
                                             (when-let [latest (peek samples)]
                                               (>= (long (:at-ms latest)) cutoff))))
                                   (:routes meter))

                             prior
                             (get active-routes route)

                             recent
                             (filterv #(>= (long (:at-ms %)) cutoff) prior)

                             samples
                             (vec (take-last window-size (conj recent sample)))]

                         (assoc meter
                           :latest-route route
                           :routes (assoc active-routes route samples)))))
        (prompt-cache-status-for router scope provider-id model)))))

;; =============================================================================
;; Cumulative stats recording
;; =============================================================================

(defn- record-cumulative!
  "Records cumulative stats for a provider after a successful request."
  [router provider-id token-count latency-ms]
  (swap! (:state router) update
    provider-id
    (fn [ps]
      (-> ps
          (update-in [:cum :requests] (fnil inc 0))
          (update-in [:cum :total-tokens] (fnil + 0) (or token-count 0))
          (update-in [:cum :latencies] (fnil conj []) latency-ms)))))

;; =============================================================================
;; Provider availability + model selection
;; =============================================================================

(defn- provider-available?
  [router _provider ps]
  ;; Provider plans expose different, mutable limits. Guessed catalog RPM/TPM
  ;; values caused local false positives before any request reached upstream.
  ;; Route until the provider reports a real transient error; retry/fallback
  ;; and the circuit breaker handle that evidence.
  (cb-available? router ps))

(defn- preference-sort-key
  "Returns a sort key fn for a single preference keyword.
   Lower values = better (for sort-by ascending).

   `:cost` dispatches on what's actually available on the model map:
     1. `:pricing {:input N :output M}` (USD per 1M tokens, attached to every
        known model by `normalize-provider`) → sorted by `(+ input output)`.
        The real-pricing path — this is what production decisions use.
     2. legacy/test-only `:cost :low|:medium|:high` tag → scaled to match so
        existing synthetic test fixtures still work (low=0.1, medium=1, high=10).
     3. neither → `Double/POSITIVE_INFINITY` so unpriced models sort last and
        the router prefers any priced model over an unknown one."
  [pref]
  (case pref
    :cost
    (fn [m]
      (let [p
            (:pricing m)

            tag
            (:cost m)]

        (cond p (+ (double (or (:input p) 0.0)) (double (or (:output p) 0.0)))
              tag (case tag
                    :low
                    0.1

                    :medium
                    1.0

                    :high
                    10.0

                    0.0)
              :else Double/POSITIVE_INFINITY)))

    :intelligence
    (fn [m]
      (- (long (get INTELLIGENCE_ORDER (:intelligence m) 0))))

    :speed
    (fn [m]
      (- (long (get SPEED_ORDER (:speed m) 0))))

    nil))

(defn- force-provider-filter
  "Restricts a provider seq to `:force-provider` when set (explicit provider
   pin from `{:routing {:provider ...}}`). Without this, a pinned provider is
   silently ignored and selection can route to any other provider that happens
   to expose the same model name. Returns `providers` unchanged when no pin."
  [prefs providers]
  (if-let [fp (:force-provider prefs)]
    (filter #(= (:id %) fp) providers)
    providers))

(defn- resolve-model
  "Returns the best model map for a provider given preferences, or nil.
   :prefer can be a keyword (:cost, :intelligence, :speed) or a vector of keywords
   for multi-criteria sorting, e.g. [:cost :speed] = cheapest first, then fastest.

   Precedence:
     1. :force-model  — exact model name, honored across all strategies.
     2. :strategy :root with no force — provider's root (first) model.
     3. :prefer / :capabilities / :require-reasoning? — filtered & sorted selection.

   Filters applied (in order):
     - `:capabilities` — model's `:capabilities` set must be a superset.
     - `:capabilities` — model's `:capabilities` set must be a superset. A
        HARD filter, unlike `:require-reasoning?`: it decides whether the
        request can be served AT ALL (an image sent to a text-only model is
        not a weaker answer, it is a wrong one), so it also applies to
        `:strategy :root` — a provider whose models all lack the capability
        resolves to nil and is skipped. Only `:force-model` overrides it:
        there the caller named the model.
        automatically by `resolve-routing` when caller supplies a `:reasoning`
        level. Ensures `{:routing {:optimize :cost} :reasoning :deep}` picks
        the cheapest *reasoning-capable* model, not silently drops the depth.
     - `:exclude-model` — skip a named model (used for post-failure retry).
     - `:exclude-models` — set of model NAMES to skip. Honored by EVERY
        branch (root / force / prefer) so a model the endpoint rejected as
        unsupported is never re-selected — otherwise `:strategy :root` would
        keep handing back the same dead root and spin `with-provider-fallback`
        forever."
  [provider prefs]
  (let [require-reasoning?
        (:require-reasoning? prefs)

        reasoning-effort
        (:reasoning-effort prefs)

        required-caps
        (or (:capabilities prefs) #{})

        caps-ok?
        (fn [m]
          (every? (:capabilities m) required-caps))

        reasoning-ok?
        (fn [m]
          (if require-reasoning? (:reasoning? m) true))

        effort-ok?
        (fn [m]
          (if reasoning-effort
            (some? (:effective (resolve-reasoning-effort (or (:api-style m) (:api-style provider))
                                                         m
                                                         reasoning-effort)))
            true))

        exclude-set
        (or (:exclude-models prefs) #{})

        not-excluded?
        (fn [m]
          (and m (not (contains? exclude-set (:name m)))))]

    (cond
      ;; Explicit force-model wins regardless of strategy AND regardless of
      ;; `:require-reasoning?`. The caller named this model, so reasoning is a
      ;; best-effort hint: applied iff the model is `:reasoning?` (otherwise
      ;; `reasoning-extra-body` no-ops), never a reason to refuse routing. The
      ;; reasoning FILTER still applies to `:prefer`/optimize below, where svar
      ;; — not the caller — chooses among models.
      (:force-model prefs) (let [m (first (filter #(= (:name %) (:force-model prefs))
                                                  (:models provider)))]
                             (when (and (not-excluded? m) (effort-ok? m)) m))
      ;; Root model: there's nothing to choose between, so honor it regardless
      ;; of `:require-reasoning?` (same best-effort reasoning semantics as
      ;; force-model). This is what lets a single local provider (e.g. LM Studio)
      ;; serve `:reasoning`-flagged turns instead of "all providers exhausted".
      (= (:strategy prefs) :root)
      (let [root-name
            (:root provider)

            models
            (if (or reasoning-effort (seq required-caps))
              (:models provider)
              (filter #(= (:name %) root-name) (:models provider)))

            m
            (first (filter #(and (not-excluded? %) (effort-ok? %) (caps-ok? %)) models))]

        (when (not-excluded? m) m))
      :else (let [exclude
                  (:exclude-model prefs)

                  candidates
                  (->> (:models provider)
                       (filter caps-ok?)
                       (filter reasoning-ok?)
                       (filter effort-ok?)
                       (filter #(if exclude (not= (:name %) exclude) true))
                       (remove #(contains? exclude-set (:name %))))]

              (when (seq candidates)
                (let [prefer
                      (:prefer prefs)

                      prefs-vec
                      (cond (vector? prefer) prefer
                            (keyword? prefer) [prefer]
                            :else nil)]

                  (if (seq prefs-vec)
                    (let [key-fns (keep preference-sort-key prefs-vec)]
                      (first (sort-by (fn [m]
                                        (mapv #(% m) key-fns))
                                      candidates)))
                    (first candidates))))))))

(defn- candidate-sort-key
  "Composite sort key for cross-provider candidate selection.

   Default: `[model-score provider-priority]` — model-score (from the `:prefer`
   keys) dominates, so `(:optimize :intelligence)` picks the frontier-tier model
   across the whole fleet before provider priority breaks ties.

   With `:provider-order` (an explicit ordered vector of provider ids, set by
   `{:routing {:prefer-providers [...]}}`): `[provider-rank model-score
   provider-priority]` — the declared PROVIDER order dominates and model-score
   only breaks ties WITHIN a provider, so each plan still yields its optimized
   model. Providers absent from the list sort last. Combined with
   `with-provider-fallback`, this walks the preference chain natively: a failed
   provider/model is excluded and the next-ranked candidate is selected.

   Returns `[[] priority]` when no `:prefer` is set — priority-only ordering,
   which preserves the historical `:strategy :root` / force-model semantics."
  [prefs]
  (let [prefer
        (:prefer prefs)

        prefs-vec
        (cond (vector? prefer) prefer
              (keyword? prefer) [prefer]
              :else nil)

        key-fns
        (keep preference-sort-key prefs-vec)

        model-score
        (fn [m]
          (if (seq key-fns) (mapv #(% m) key-fns) []))

        order
        (:provider-order prefs)

        order-rank
        (when (seq order)
          (let [idx
                (zipmap order (range))

                miss
                (count order)]

            (fn [p]
              (long (get idx (:id p) miss)))))]

    (if order-rank
      (fn [[p m]]
        [(order-rank p) (model-score m) (:priority p 0)])
      (fn [[p m]]
        [(model-score m) (:priority p 0)]))))

(defn- resolved-candidates
  [providers prefs]
  (let [excluded (or (:exclude-providers prefs) #{})]
    (->> (force-provider-filter prefs providers)
         (remove #(contains? excluded (:id %)))
         (keep (fn [p]
                 (when-let [m (resolve-model p prefs)]
                   [p m]))))))

(defn- nan-score?
  [scores]
  (reduce (fn [_ score]
            (if (and (double? score) (Double/isNaN (double score))) (reduced true) false))
          false
          scores))

(defn- best-available-candidate
  [router current prefs sort-key resolved]
  (let [candidates
        (filter (fn [[p _]]
                  (provider-available? router p (get current (:id p) {})))
                resolved)

        score-index
        (if (seq (:provider-order prefs)) 1 0)]

    (when-let [s (seq candidates)]
      (if-let [more (next s)]
        (let [k (sort-key (first s))]
          (loop [best (first s)
                 best-key k
                 remaining more]

            (if-let [candidate (first remaining)]
              (let [candidate-key (sort-key candidate)]
                ;; NaN does not have a total order under `compare`. Preserve
                ;; stable sort behavior for configured prices that contain it.
                (cond (or (nan-score? (nth best-key score-index))
                          (nan-score? (nth candidate-key score-index)))
                      (first (sort-by sort-key candidates))
                      (neg? (compare candidate-key best-key))
                      (recur candidate candidate-key (next remaining))
                      :else (recur best best-key (next remaining))))
              best)))
        (first s)))))

(defn select-provider
  "Returns [provider model-map] or nil. Read-only.

   Cross-provider ranking: models are scored by `:prefer` first, provider
   priority second. So `:optimize :intelligence` picks the frontier model
    across the whole fleet; ties are broken by provider vector order.

   Honors `:exclude-providers` in `prefs`, exactly as the claiming path does: a
   caller that already learned a provider cannot serve THIS call — its wire refused
   the payload, its credential is missing — asks what the fleet would use instead,
   and a read-only query must not answer with the provider it just ruled out."
  [router prefs]
  (let [{:keys [providers state]}
        router

        current
        @state]

    (best-available-candidate router
                              current
                              prefs
                              (candidate-sort-key prefs)
                              (resolved-candidates providers prefs))))

(defn- select-and-claim!
  "Atomically selects best provider and records a request for observability.
   Uses the same ranking as `select-provider`.

   Honors `:exclude-providers` (a set of provider IDs) in `prefs`. Used by
   `with-provider-fallback` to route around providers that have already
   failed format-parse contracts in the current call — since a format
   failure is provider/model-specific, retrying the same combo is wasted
   tokens."
  [router prefs]
  (let [{:keys [providers state]}
        router

        sort-key
        (candidate-sort-key prefs)

        ;; Model resolution uses the provider and prefs, not the state snapshot.
        resolved
        (resolved-candidates providers prefs)]

    (loop []

      (let [current
            @state

            ts
            (router-now-ms router)]

        (when-let [[provider :as winner]
                   (best-available-candidate router current prefs sort-key resolved)]
          (let [new-state (update-in current
                                     [(:id provider) :requests]
                                     (fn [r]
                                       (conj (router-prune-window router (or r [])) ts)))]
            (if (compare-and-set! state current new-state) winner (recur))))))))

(defn- earliest-available
  [router prefs]
  (let [{:keys [providers state]}
        router

        current-state
        @state

        excluded
        (or (:exclude-providers prefs) #{})]

    (->> (force-provider-filter prefs providers)
         (remove #(contains? excluded (:id %)))
         (filter #(some? (resolve-model % prefs)))
         (keep (fn [p]
                 (let [ps (get current-state (:id p) {})]
                   ;; Real upstream failures open the circuit; local rolling
                   ;; request/token counters never delay a request.
                   (when (= :open (or (:cb-state ps) :closed)) (:cb-open-until ps)))))
         sort
         first)))

(defn- record-tokens!
  [router provider-id token-count]
  (let [ts (router-now-ms router)]
    (swap! (:state router) update-in
      [provider-id :tokens]
      (fn [t]
        (conj (router-prune-window router (or t [])) {:ts ts :n (or token-count 0)})))))

(def ^:private STREAM_WATCHDOG_ERROR_TYPES
  "See `failure/STREAM_WATCHDOG_ERROR_TYPES`."
  failure/STREAM_WATCHDOG_ERROR_TYPES)

(defn- stream-watchdog-error? [e] (contains? STREAM_WATCHDOG_ERROR_TYPES (:type (ex-data e))))

(defn- stall-restart-safe?
  "True for a stream the MODEL stalled while its transport stayed healthy and
   no non-rewindable output had reached the caller — `llm`'s own
   `:safe-to-restart?` verdict. The retry event lets a consumer discard any partial
   reasoning before replay, which is what keeps the re-issue free of duplicates."
  [e]
  (and (stream-watchdog-error? e) (true? (:safe-to-restart? (ex-data e)))))

(defn- router-transient-error?
  "Router-level soft/hard verdict. All the evidence rules live in
   `failure/transient-error?`; the router only supplies its configured
   `:transient-status-codes`."
  [router e]
  (failure/transient-error? e {:transient-status-codes (:transient-status-codes router)}))

(def ^:private DEFAULT_FORMAT_ERROR_TYPES
  "Exception `:type`s that signal a structured-output schema/format failure
   by the provider. When `:on-format-error :fallback-provider` is set on a
   call, `with-provider-fallback` treats these as transient and tries the
   next provider/model in the fleet (excluding the one that just failed)."
  #{:svar.spec/schema-rejected :svar.spec/required-field-missing})

(defn- format-error?
  "Returns true when the exception is a typed schema/format failure that
   the caller has opted into provider-fallback for via `:on-format-error
   :fallback-provider` in prefs."
  [prefs e]
  (and (= :fallback-provider (:on-format-error prefs))
       (let [t
             (:type (ex-data e))

             retry-set
             (or (:format-retry-on prefs) DEFAULT_FORMAT_ERROR_TYPES)]

         (contains? retry-set t))))

(def ^:private classify-failure
  "See `failure/classify`: canonical provider/gateway failure classification."
  failure/classify)

(defn- routing-event
  [router event-type data]
  (assoc data
    :event/id (str (UUID/randomUUID))
    :event/type event-type
    :at-ms (router-now-ms router)))

(defn- emit-routing-event!
  [prefs event]
  (when-let [on-chunk (:on-chunk prefs)]
    (on-chunk event))
  event)

(defn- append-routing-event!
  [trace prefs event]
  (swap! trace conj event)
  (emit-routing-event! prefs event))

(defn- stream-content-started?
  [e]
  (let [data (ex-data e)]
    (and (not (true? (:safe-to-restart? data)))
         (or (pos? (long (or (:content-acc-len data) 0)))
             (pos? (long (or (:reasoning-acc-len data) 0)))
             (some? (:partial-content data))
             (some? (:reasoning data))))))

(defn- transient-replay-unsafe?
  "True when re-sending the transient failure `e` would repeat output the caller kept.
   Answer text and tool calls are kept. Reasoning alone is not: the `provider-retry` or
   `provider-fallback` event tells the caller to drop it, as for stream recovery.

   Regression, vis session 3dba908d: an Anthropic 529 `overloaded_error` after 2968 chars
   of thinking counted as kept output, so no layer re-sent it and the turn died. The
   low-level ladder declines a started stream on purpose and leaves the replay to this
   router path, because only the router announces the reset."
  [e]
  (let [data (ex-data e)]
    (and (not (true? (:safe-to-restart? data))) (failure/answer-output-started? data))))

(defn- rate-limit-delay-ms
  "Configured delay for the next same-provider retry, in ms, or nil once the
   `:same-provider-delays-ms` schedule is exhausted.

   This is only the wait to use when the SERVER declared none;
   `failure/retry-sleep-plan` owns the `Retry-After` header, the budget clamp
   and the decision to stop."
  [router attempt-index]
  (nth (vec (:same-provider-delays-ms (:rate-limit router))) attempt-index nil))

(defn- provider-label
  [provider]
  (some-> (:id provider)
          name))

(defn- routed-failure
  "`e` with the route that failed, after this call already left its first attempt.
   A fallback provider's own error names no route, so the caller recorded it under
   the provider it selected. A first-attempt failure stays the same throwable."
  [^Throwable e trace selected provider model-map]
  (let [fallback? (boolean (seq (remove #(= :llm.routing/provider-retry (:event/type %)) trace)))]
    (if (and (map? (ex-data e)) (seq trace))
      (ex-info (ex-message e)
               (cond-> (assoc (ex-data e)
                         :routed/provider-id (:id provider)
                         :routed/model (:name model-map)
                         :routed/actual {:provider (provider-label provider)
                                         :model (:name model-map)}
                         :routed/fallback? fallback?
                         :routed/trace trace)
                 selected
                 (assoc :routed/selected selected))
               e)
      e)))

(defn- propagate-interrupt!
  "Re-throw an `InterruptedException` (or any cause that wraps one)
   immediately. Retry / fallback loops MUST NOT swallow interrupts —
   that defeats user cancellation (Vis `Esc`), turning an explicit
   abort into another retry slot. The `catch Exception` clauses below
   call this first so cancellation walks the stack cleanly instead of
   being mistaken for a transient provider failure. Typed stream watchdogs
   have already consumed their transport interrupt; their historical cause
   must not re-arm it. A currently pending interrupt still wins over a timeout."
  [^Throwable e]
  (when (or (.isInterrupted (Thread/currentThread))
            (and (not (stream-watchdog-error? e))
                 (or (instance? InterruptedException e)
                     (some #(instance? InterruptedException %)
                           (take-while some?
                                       (iterate (fn [^Throwable t]
                                                  (.getCause t))
                                                (.getCause e)))))))
    ;; Restore interrupt status — we caught it once; the next blocking
    ;; call up the stack should see the flag again so its own
    ;; cancellation paths fire.
    (.interrupt (Thread/currentThread))
    (throw e)))

(defn- provider-retry-reason
  "Stable UI reason for one same-provider transient retry."
  [error]
  (let [status (:status (ex-data error))]
    (cond (= 429 status) :rate-limit
          (and status (<= 500 (long status) 599)) :server-error
          :else :transient-error)))

(defn- handle-rate-limit-retries
  "Same-provider retry loop for any transient error (429/5xx/network) before any streamed content.

   Policy keys consulted:
     - `:same-provider-delays-ms` — vector of pre-retry sleeps;
     - `:fallback-after-ms`       — time budget for the whole 429
                                    phase, measured on the router's
                                    `:elapsed-clock` from `start-ms`
                                    (the start of this provider attempt
                                    on that clock), so host sleep does
                                    not spend it;
     - `:respect-retry-after?`    — let server-side `Retry-After` header
                                    override the configured delay;
     - `:fallback-provider?`      — gate on whether a budget-exhausted
                                    rate-limit error may fall through
                                    to the next provider.

   Budget semantics (`:fallback-after-ms` is a HARD CAP on the
   same-provider phase, not a minimum wait):
     1. each configured delay is clamped to remaining budget so the
        loop never overshoots `:fallback-after-ms`;
     2. once the configured delay vector is exhausted OR `elapsed
        ≥ :fallback-after-ms`, we return `:rate-limit-budget-exhausted?`
        immediately so the outer fallback fires with no extra wait;
     3. when `:fallback-after-ms` is 0 we fall back without any
        same-provider retry, regardless of `:same-provider-delays-ms`.

   Returns either `{:success ...}` (next call after sleep succeeded) or
   `{:error e :rate-limit-budget-exhausted? true :fallback-provider? ?
     :elapsed-ms N}` so the caller can emit a fallback event with the
   measured elapsed time."
  [router prefs trace provider model-map f e start-ms]
  (let [policy
        (:rate-limit router)

        budget
        (some-> (:fallback-after-ms policy)
                long)

        budget?
        (some? budget)

        elapsed*
        #(- (long (router-elapsed-ms router)) (long start-ms))

        budget-exhausted-result
        (fn [last-error]
          {:error last-error
           :rate-limit-budget-exhausted? true
           :fallback-provider? (:fallback-provider? policy)
           :elapsed-ms (long (elapsed*))})]

    (loop [retry-index
           0

           last-error
           e]

      (let [configured
            (rate-limit-delay-ms router retry-index)

            ;; A caller that reroutes by itself gets the 429 at once. Waiting out
            ;; the provider's window only delays that decision.
            fail-fast?
            (and (true? (:fail-fast? policy)) (= 429 (:status (ex-data last-error))))

            ;; `failure/retry-sleep-plan` is the ONE policy both same-provider
            ;; ladders spend: a server-declared `Retry-After` is honored in
            ;; full or not at all, and only an undeclared wait clamps to the
            ;; remaining budget. Sleeping a truncated cooldown just re-enters
            ;; the window the provider named and is refused again.
            plan
            (when (and (some? configured) (not fail-fast?))
              (failure/retry-sleep-plan last-error
                                        {:fallback-ms configured
                                         :elapsed-ms (elapsed*)
                                         :budget-ms (when budget? budget)
                                         :respect-retry-after? (:respect-retry-after? policy)}))

            delay-ms
            (:delay-ms plan)]

        (cond
          ;; A retry is still in budget — sleep, then re-invoke `f`.
          (some? plan)
          (do (append-routing-event! trace
                                     prefs
                                     (routing-event
                                       router
                                       :llm.routing/provider-retry
                                       (cond-> {:status (:status (ex-data last-error))
                                                :reason (provider-retry-reason last-error)
                                                :provider (provider-label provider)
                                                :model (:name model-map)
                                                :attempt (inc retry-index)
                                                :delay-ms delay-ms
                                                :elapsed-ms (long (elapsed*))
                                                :error (ex-message last-error)}
                                         ;; Name the cooldown as the SERVER's when it is: a minute of
                                         ;; waiting reads as a hang unless the surface can say who
                                         ;; asked for it.
                                         (some? (:retry-after-ms plan))
                                         (assoc :retry-after-ms (long (:retry-after-ms plan))))))
              ;; Plain `Thread/sleep` instead of `(async/<!! (async/timeout
              ;; ...))` so a Vis-side `Esc` (= thread interrupt) wakes the
              ;; loop immediately with an `InterruptedException`. Core.async
              ;; parks block on a CountDownLatch whose interrupt semantics
              ;; vary by version; `Thread/sleep` is the contract we want.
              (when (pos? (long delay-ms)) (Thread/sleep (long delay-ms)))
              (let [outcome (try {:success (f provider model-map)}
                                 (catch Exception next-error
                                   ;; Cancellation MUST escape the retry loop —
                                   ;; otherwise an interrupted sleep gets
                                   ;; classified as `next-error` and the loop
                                   ;; spins on every subsequent Esc tick (vis
                                   ;; user-reported regression: \"clicking Esc
                                   ;; over and over, nothing happens\").
                                   (propagate-interrupt! next-error)
                                   {:error next-error}))]
                (if (and (:error outcome) (router-transient-error? router (:error outcome)))
                  (if (transient-replay-unsafe? (:error outcome))
                    (throw (:error outcome))
                    (recur (inc retry-index) (:error outcome)))
                  ;; Non-transient outcome (success, or a terminal error like
                  ;; 401 / format-reject that retrying cannot cure). Forward as-is
                  ;; so the outer handler classifies it. Attach `:elapsed-ms` on
                  ;; the error path so the fallback event still carries the
                  ;; wall-time the same-provider phase consumed.
                  (cond-> outcome
                    (:error outcome)
                    (assoc :elapsed-ms (long (elapsed*)))))))
          ;; Configured schedule exhausted OR budget gone — fall back
          ;; now. No extra padding; `:fallback-after-ms` is a cap, not
          ;; a target.
          :else (budget-exhausted-result last-error))))))

(defn- stream-recovery-allowance
  "Same-provider re-sends a stream failure may spend before the router crosses
   providers. A stream that broke before its answer (`failure/stream-recovery-safe?`)
   gets the whole `:stream-recovery-delays-ms` schedule when no other candidate can
   take the call, and one re-send when it is a model stall that another candidate
   could serve. Every other failure gets none."
  [router single-candidate? e]
  (let [schedule (count (:stream-recovery-delays-ms router))]
    (cond (not (failure/stream-recovery-safe? e)) 0
          single-candidate? schedule
          (stall-restart-safe? e) (min 1 schedule)
          :else 0)))

(defn- handle-stream-recovery
  "Re-send a stream that broke before its answer on the SAME provider, at most
   `allowance` times, before the caller crosses providers.

   Each re-send waits its `:stream-recovery-delays-ms` step (an interruptible
   `Thread/sleep`, so a caller's Stop still wins) and is announced first as
   `:llm.routing/provider-retry` with `failure/stream-recovery-reason`. That event
   is the marker a consumer drops its partial stream on, which keeps the replay
   free of duplicated output.

   Anything OTHER than a further restart-safe stream failure is handed back
   untouched so the fallback ladder takes it: a request that stalled and then met
   a real refusal has stopped being a stream failure, and re-entering here for it
   would rebuild the nested ladder this router deliberately collapsed."
  [router prefs trace provider model-map f e start-ms allowance]
  (let [elapsed*
        #(- (router-elapsed-ms router) (long start-ms))

        delays
        (vec (:stream-recovery-delays-ms router))]

    (loop [restarts
           0

           last-error
           e]

      (if (>= restarts (long allowance))
        {:error last-error :elapsed-ms (long (elapsed*))}
        (let [delay-ms (long (nth delays restarts (or (peek delays) 0)))]
          (append-routing-event! trace
                                 prefs
                                 (routing-event router
                                                :llm.routing/provider-retry
                                                {:status (:status (ex-data last-error))
                                                 :reason (failure/stream-recovery-reason last-error)
                                                 :provider (provider-label provider)
                                                 :model (:name model-map)
                                                 :attempt (inc restarts)
                                                 :max-retries (long allowance)
                                                 :delay-ms delay-ms
                                                 :elapsed-ms (long (elapsed*))
                                                 :error (ex-message last-error)}))
          ;; Interruptible sleep — see comment in handle-rate-limit-retries.
          (when (pos? delay-ms) (Thread/sleep delay-ms))
          (let [outcome (try {:success (f provider model-map)}
                             (catch Exception next-error
                               ;; Cancellation MUST escape — see propagate-interrupt!.
                               (propagate-interrupt! next-error)
                               {:error next-error}))]
            (cond (:success outcome) outcome
                  (failure/stream-recovery-safe? (:error outcome)) (recur (inc restarts)
                                                                          (:error outcome))
                  (stream-content-started? (:error outcome)) (throw (:error outcome))
                  :else (assoc outcome :elapsed-ms (long (elapsed*))))))))))

(defn- refreshed-credentials
  "Ask the caller's `:refresh-credentials` hook for credentials to re-send with
   after `provider` rejected its own. Answers the provider map to use, keyed to the
   rejected provider's id, or nil when the hook declines, answers something other
   than a map or throws. A throwing hook is logged; cancellation still escapes."
  [hook provider model-map e attempt max-retries]
  (let [answer (try (hook {:provider provider
                           :model (:name model-map)
                           :error e
                           :attempt attempt
                           :max-retries max-retries})
                    (catch Exception hook-error
                      ;; Cancellation MUST escape — see propagate-interrupt!.
                      (propagate-interrupt! hook-error)
                      (trove/log! {:level :warn
                                   :id ::credential-refresh-failed
                                   :data {:provider-id (:id provider)
                                          :model (:name model-map)
                                          :attempt attempt
                                          :error (ex-message hook-error)}
                                   :msg "credential refresh failed: keeping the auth rejection"})
                      nil))]
    (when (map? answer) (assoc answer :id (:id provider)))))

(defn- credential-recovering-sender
  "Wrap the per-candidate send `f` so a provider that rejects its credentials is
   re-sent with new ones before the caller crosses providers.

   The routing pref `:refresh-credentials` is the caller's credential source (see
   `resolve-routing`); without it `f` comes back unchanged. With it, an auth
   rejection that painted no visible output asks the hook for credentials, at most
   `(count (:auth-retry-delays-ms router))` times per provider in one routed call.
   Each re-send waits its step (an interruptible `Thread/sleep`, so a caller's Stop
   still wins) and is announced first as `:llm.routing/provider-retry` with reason
   `:authentication`. `credentials` keeps the answer by provider id, so every later
   send to that provider in the call, stream recovery and rate-limit retries
   included, uses it.

   A declined or exhausted refresh rethrows the rejection untouched, so
   `:on-auth-error` still decides between provider fallback and failure."
  [router prefs trace credentials f]
  (let [hook
        (:refresh-credentials prefs)

        delays
        (vec (:auth-retry-delays-ms router))

        max-retries
        (count delays)

        refreshes
        (atom {})]

    (if (or (nil? hook) (zero? max-retries))
      f
      (fn [provider model-map]
        (let [pid
              (:id provider)

              start-ms
              (router-elapsed-ms router)]

          (loop []

            (let [current
                  (get @credentials pid provider)

                  outcome
                  (try {:success (f current model-map)}
                       (catch Exception e
                         ;; Cancellation MUST escape — see propagate-interrupt!.
                         (propagate-interrupt! e)
                         {:error e}))

                  e
                  (:error outcome)

                  attempt
                  (inc (long (get @refreshes pid 0)))

                  next-provider
                  (when (and e
                             (<= attempt max-retries)
                             (= :auth (:category (classify-failure e)))
                             (not (stream-content-started? e)))
                    (refreshed-credentials hook current model-map e attempt max-retries))]

              (cond (nil? e) (:success outcome)
                    (nil? next-provider) (throw e)
                    :else (let [delay-ms (long (nth delays (dec attempt)))]
                            (swap! refreshes assoc pid attempt)
                            (swap! credentials assoc pid next-provider)
                            (append-routing-event!
                              trace
                              prefs
                              (routing-event router
                                             :llm.routing/provider-retry
                                             {:status (:status (ex-data e))
                                              :reason :authentication
                                              :provider (provider-label provider)
                                              :model (:name model-map)
                                              :attempt attempt
                                              :max-retries max-retries
                                              :delay-ms delay-ms
                                              :elapsed-ms (- (router-elapsed-ms router) start-ms)
                                              :error (ex-message e)}))
                            ;; Interruptible sleep — see comment in handle-rate-limit-retries.
                            (when (pos? delay-ms) (Thread/sleep delay-ms))
                            (recur))))))))))

(defn- record-routed-success!
  "Records one successful call on `provider`: prompt-cache state, token rate,
   circuit breaker, cumulative stats and budget. Returns the prompt-cache
   record."
  [router prefs provider model-map result start-ms]
  (let [pid
        (:id provider)

        token-count
        (or (get-in result [:api-usage :total-tokens]) (get-in result [:tokens :total]) 0)

        latency-ms
        (- (router-now-ms router) (long start-ms))

        prompt-cache
        (record-prompt-cache! router
                              (:prompt-cache-scope prefs)
                              pid
                              (:name model-map)
                              (:api-usage result)
                              start-ms)]

    (record-tokens! router pid token-count)
    (cb-record-success! router pid)
    (record-cumulative! router pid token-count latency-ms)
    (budget-record! router
                    pid
                    (:name model-map)
                    (or (:api-usage result)
                        {:input-tokens 0
                         :output-tokens 0
                         :total-tokens 0
                         :input-tokens-details {:regular 0 :cache-write 0 :cache-read 0}}))
    prompt-cache))

(defn with-provider-fallback
  [router prefs f]
  (budget-check! router)
  (let [reasoning-effort
        (:reasoning-effort prefs)

        scoped-providers
        (force-provider-filter prefs (:providers router))

        scoped-models
        (for [provider
              scoped-providers

              model
              (:models provider)

              :when (or (nil? (:force-model prefs)) (= (:force-model prefs) (:name model)))]

          [provider model])

        ;; Stream recovery spends its whole schedule only where no other
        ;; candidate could take the call.
        single-candidate?
        (<= (count scoped-models) 1)

        effort-resolutions
        (when reasoning-effort
          (mapv (fn [[provider model]]
                  (resolve-reasoning-effort (or (:api-style model) (:api-style provider))
                                            model
                                            reasoning-effort))
                scoped-models))

        supported-efforts
        (when reasoning-effort (vec (distinct (mapcat :supported effort-resolutions))))

        _
        (when (and reasoning-effort (not-any? :effective effort-resolutions))
          (throw (ex-info (str
                            "Reasoning effort " (pr-str reasoning-effort)
                            " is unsupported; accepted values: "
                            (if (seq supported-efforts) (str/join ", " supported-efforts) "none"))
                          {:type :svar/unsupported-reasoning-effort
                           :requested reasoning-effort
                           :supported supported-efforts
                           :provider (:force-provider prefs)
                           :model (:force-model prefs)})))

        tried
        (atom #{})

        ;; Providers that hit a non-format failure (rate-limit budget
        ;; exhausted, transient 5xx, etc.) get added here so the next
        ;; `select-and-claim!` skips them. Without this guard the loop
        ;; would pick the SAME provider again and emit a bogus
        ;; `provider-fallback: codex/gpt-5.3 → codex/gpt-5.3` event —
        ;; observed in production when a single-model chain hits 429
        ;; repeatedly (every fallback resolved back to the offender).
        rate-limited
        (atom #{})

        format-failed
        (atom #{})

        last-format-error
        (atom nil)

        ;; Auth fallback is opt-in. Failed provider ids become fleet exclusions.
        auth-failed
        (atom #{})

        last-auth-error
        (atom nil)

        ;; Unsupported model excludes name, not provider; siblings remain eligible.
        model-unsupported
        (atom #{})

        last-unsupported-error
        (atom nil)

        provider-limited
        (atom #{})

        last-provider-limit-error
        (atom nil)

        last-transient-error
        (atom nil)

        trace
        (atom [])

        selected
        (atom nil)

        pending-fallback
        (atom nil)

        ;; Ordered record of EVERY failed attempt — `{:provider :model :status
        ;; :reason :error}` per provider tried. Unlike `pending-fallback` (which
        ;; is last-wins) this accumulates, so an "all providers exhausted" failure
        ;; can name WHY each provider bowed out (`anthropic: 429 · openai: 401`)
        ;; instead of a generic message. Surfaced on the terminal ex-info.
        failed-attempts
        (atom [])

        ;; Credentials a `:refresh-credentials` hook answered after an auth
        ;; rejection, by provider id; see `credential-recovering-sender`.
        credentials
        (atom {})

        call-provider
        (credential-recovering-sender router prefs trace credentials f)

        max-wait-ms
        (:max-wait-ms router)]

    (loop [attempts 0]
      (let [auth-fallback? (seq @auth-failed)
            ;; An opted-in auth failure releases an explicit pin only AFTER the
            ;; pinned provider rejects credentials. Known-bad providers stay out.
            iter-prefs (cond-> (if auth-fallback? (dissoc prefs :force-provider :force-model) prefs)
                         (seq @format-failed)
                         (update :exclude-providers (fnil into #{}) @format-failed)

                         (seq @provider-limited)
                         (update :exclude-providers (fnil into #{}) @provider-limited)

                         (seq @rate-limited)
                         (update :exclude-providers (fnil into #{}) @rate-limited)

                         auth-fallback?
                         (update :exclude-providers (fnil into #{}) @auth-failed)

                         (seq @model-unsupported)
                         (update :exclude-models (fnil into #{}) @model-unsupported))]

        (if-let [[provider model-map] (select-and-claim! router iter-prefs)]
          (let [pid (:id provider)
                start-ms (router-now-ms router)
                ;; Retry budgets measure from here, not from the wall clock
                ;; `start-ms`: host sleep must not spend them (vis#476).
                elapsed-start-ms (router-elapsed-ms router)]

            (swap! tried conj pid)
            (when-not @selected
              (reset! selected {:provider (provider-label provider) :model (:name model-map)}))
            (when-let [{:keys [from-provider from-model status reason error elapsed-ms]}
                       @pending-fallback]
              (append-routing-event! trace
                                     prefs
                                     (routing-event router
                                                    (case reason
                                                      :format-error
                                                      :llm.routing/format-fallback

                                                      :model-unsupported
                                                      :llm.routing/model-fallback

                                                      :llm.routing/provider-fallback)
                                                    (cond-> {:status status
                                                             :reason (if (= reason :rate-limit)
                                                                       :rate-limit-budget-exhausted
                                                                       reason)
                                                             :from-provider (name from-provider)
                                                             :from-model from-model
                                                             :to-provider (provider-label provider)
                                                             :to-model (:name model-map)
                                                             :error error}
                                                      (some? elapsed-ms)
                                                      (assoc :elapsed-ms (long elapsed-ms)))))
              (reset! pending-fallback nil))
            (let [result
                  (try
                    {:success (call-provider provider model-map)}
                    (catch Exception e
                      ;; Cancellation MUST escape — see propagate-interrupt!.
                      (propagate-interrupt! e)
                      (let [recovery-allowance
                            (stream-recovery-allowance router single-candidate? e)]
                        (cond
                          ;; The stream broke before its answer and only rewindable
                          ;; reasoning was painted: announce the reset and re-send on
                          ;; the provider whose cache is warm, before spending a
                          ;; fallback on a request that never produced an answer.
                          (pos? (long recovery-allowance)) (handle-stream-recovery
                                                             router
                                                             prefs
                                                             trace
                                                             provider
                                                             model-map
                                                             call-provider
                                                             e
                                                             elapsed-start-ms
                                                             recovery-allowance)
                          (if (router-transient-error? router e)
                            (transient-replay-unsafe? e)
                            (and (or (stream-watchdog-error? e)
                                     (= :quota-exhausted (:category (classify-failure e)))
                                     (and (= :fallback-provider (:on-auth-error prefs))
                                          (= :auth (:category (classify-failure e)))))
                                 (stream-content-started? e)))
                          (throw (routed-failure e @trace @selected provider model-map))
                          ;; Watchdog spent its wait budget. Cross providers now.
                          (stream-watchdog-error? e)
                          {:error e :elapsed-ms (- (router-elapsed-ms router) elapsed-start-ms)}
                          (router-transient-error? router e) (handle-rate-limit-retries
                                                               router
                                                               prefs
                                                               trace
                                                               provider
                                                               model-map
                                                               call-provider
                                                               e
                                                               elapsed-start-ms)
                          (= :quota-exhausted (:category (classify-failure e)))
                          {:provider-limit-error e}
                          (format-error? prefs e) {:format-error e}
                          (and (= :fallback-provider (:on-auth-error prefs))
                               (= :auth (:category (classify-failure e))))
                          {:auth-error e}
                          (= :model-unavailable (:category (classify-failure e)))
                          {:model-unsupported e}
                          :else (throw (routed-failure e @trace @selected provider model-map))))))]
              (cond
                (:success result)
                (let [result (:success result)
                      effort-resolution (when reasoning-effort
                                          (resolve-reasoning-effort (or (:api-style model-map)
                                                                        (:api-style provider))
                                                                    model-map
                                                                    reasoning-effort))
                      trace-value @trace
                      prompt-cache
                      (record-routed-success! router prefs provider model-map result start-ms)]

                  (cond-> (assoc result
                            :routed/provider-id pid
                            :routed/model (:name model-map)
                            :routed/base-url (:base-url (get @credentials pid provider))
                            :routed/selected @selected
                            :routed/actual {:provider (provider-label provider)
                                            :model (:name model-map)}
                            :routed/fallback? (boolean (seq (filter #(not=
                                                                       :llm.routing/provider-retry
                                                                       (:event/type %))
                                                                    trace-value))))
                    prompt-cache
                    (assoc :prompt-cache prompt-cache)

                    effort-resolution
                    (assoc :routed/reasoning-effort effort-resolution)

                    (seq trace-value)
                    (assoc :routed/trace trace-value)))
                (:format-error result) (let [e (:format-error result)]
                                         (trove/log! {:level :warn
                                                      :id ::format-error-fallback
                                                      :data {:provider-id pid
                                                             :model (:name model-map)
                                                             :ex-type (:type (ex-data e))}
                                                      :msg "format error: trying next provider"})
                                         (swap! format-failed conj pid)
                                         (reset! last-format-error e)
                                         (reset! pending-fallback {:from-provider pid
                                                                   :from-model (:name model-map)
                                                                   :status (:status (ex-data e))
                                                                   :reason :format-error
                                                                   :error (ex-message e)})
                                         (swap! failed-attempts conj
                                           {:provider pid
                                            :model (:name model-map)
                                            :status (:status (ex-data e))
                                            :reason :format-error
                                            :error (ex-message e)})
                                         (recur (inc attempts)))
                (:provider-limit-error result) (let [e (:provider-limit-error result)
                                                     status (:status (ex-data e))]

                                                 (swap! provider-limited conj pid)
                                                 (reset! last-provider-limit-error e)
                                                 (reset! pending-fallback {:from-provider pid
                                                                           :from-model (:name
                                                                                         model-map)
                                                                           :status status
                                                                           :reason :quota-exhausted
                                                                           :error (ex-message e)})
                                                 (swap! failed-attempts conj
                                                   {:provider pid
                                                    :model (:name model-map)
                                                    :status status
                                                    :reason :quota-exhausted
                                                    :error (ex-message e)})
                                                 (recur (inc attempts)))
                (:auth-error result)
                (let [e (:auth-error result)
                      status (:status (ex-data e))]

                  (trove/log! {:level :warn
                               :id ::auth-provider-fallback
                               :data {:provider-id pid :model (:name model-map) :status status}
                               :msg "provider auth rejected: trying next provider"})
                  (swap! auth-failed conj pid)
                  (reset! last-auth-error e)
                  (reset! pending-fallback {:from-provider pid
                                            :from-model (:name model-map)
                                            :status status
                                            :reason :authentication
                                            :error (ex-message e)})
                  (swap! failed-attempts conj
                    {:provider pid
                     :model (:name model-map)
                     :status status
                     :reason :authentication
                     :error (ex-message e)})
                  (recur (inc attempts)))
                (:model-unsupported result)
                (let [e (:model-unsupported result)]
                  (trove/log!
                    {:level :warn
                     :id ::model-unsupported
                     :data {:provider-id pid :model (:name model-map) :status (:status (ex-data e))}
                     :msg "model unsupported by endpoint: excluding model, trying next"})
                  ;; Exclude the MODEL name (not the provider): sibling models
                  ;; on the same provider may still serve the call.
                  (swap! model-unsupported conj (:name model-map))
                  (reset! last-unsupported-error e)
                  (reset! pending-fallback {:from-provider pid
                                            :from-model (:name model-map)
                                            :status (:status (ex-data e))
                                            :reason :model-unsupported
                                            :error (ex-message e)})
                  (swap! failed-attempts conj
                    {:provider pid
                     :model (:name model-map)
                     :status (:status (ex-data e))
                     :reason :model-unsupported
                     :error (ex-message e)})
                  (recur (inc attempts)))
                (:error result)
                (let [e (:error result)
                      status (:status (ex-data e))
                      ;; :rate-limit drives cooldown; watchdogs retain a distinct
                      ;; trace reason; other exhausted transients stay generic.
                      reason (cond (= 429 status) :rate-limit
                                   (stream-watchdog-error? e) :stream-timeout
                                   :else :transient-error)]

                  (trove/log! {:level :warn
                               :id ::provider-retry
                               :data {:provider-id pid :error (ex-message e)}
                               :msg "provider attempt failed"})
                  (cb-record-failure! router pid (= 429 status))
                  ;; Mark this provider as rate-limited / transient so the
                  ;; next `select-and-claim!` skips it. Otherwise a chain
                  ;; with a single model would loop forever resolving the
                  ;; offender right back into itself.
                  (swap! rate-limited conj pid)
                  (reset! last-transient-error e)
                  (if (and (= reason :rate-limit) (false? (:fallback-provider? result)))
                    (throw e)
                    (do (reset! pending-fallback (cond-> {:from-provider pid
                                                          :from-model (:name model-map)
                                                          :status status
                                                          :reason reason
                                                          :error (ex-message e)}
                                                   (some? (:elapsed-ms result))
                                                   (assoc :elapsed-ms (:elapsed-ms result))))
                        (swap! failed-attempts conj
                          (cond-> {:provider pid
                                   :model (:name model-map)
                                   :status status
                                   :reason reason
                                   :error (ex-message e)}
                            (some? (:elapsed-ms result))
                            (assoc :elapsed-ms (:elapsed-ms result))))
                        (recur (inc attempts))))))))
          (cond (and @last-format-error (seq @format-failed))
                (let [e @last-format-error]
                  (throw (ex-info (ex-message e)
                                  (merge (ex-data e)
                                         {:routed/trace @trace
                                          :tried @tried
                                          :format-failed @format-failed
                                          :attempts @failed-attempts})
                                  e)))
                ;; Account exhaustion is final for one provider, not for the fleet.
                (and @last-provider-limit-error
                     (= :quota-exhausted (:reason (peek @failed-attempts))))
                (let [e @last-provider-limit-error]
                  (throw (ex-info (ex-message e)
                                  (merge (ex-data e)
                                         {:routed/trace @trace
                                          :tried @tried
                                          :provider-limited @provider-limited
                                          :attempts @failed-attempts})
                                  e)))
                ;; Preserve concrete auth rejection after the auth-fallback fleet ends.
                (and @last-auth-error (= :authentication (:reason (peek @failed-attempts))))
                (let [e @last-auth-error]
                  (throw (ex-info (ex-message e)
                                  (merge (ex-data e)
                                         {:routed/trace @trace
                                          :tried @tried
                                          :auth-failed @auth-failed
                                          :attempts @failed-attempts})
                                  e)))
                ;; Every candidate model was rejected as unsupported and nothing
                ;; else can take the call — surface the concrete upstream reason
                ;; rather than a generic "all providers exhausted".
                (and @last-unsupported-error (seq @model-unsupported))
                (let [e @last-unsupported-error]
                  (throw (ex-info (ex-message e)
                                  (merge (ex-data e)
                                         {:routed/trace @trace
                                          :tried @tried
                                          :model-unsupported @model-unsupported
                                          :attempts @failed-attempts})
                                  e)))
                :else (let [earliest (earliest-available router iter-prefs)]
                        (if (and earliest (< attempts 3))
                          (let [wait-ms (min (- (long earliest) (router-now-ms router))
                                             (long max-wait-ms))]
                            (when (pos? wait-ms)
                              (trove/log! {:level :info
                                           :data {:wait-ms wait-ms :prefs iter-prefs}
                                           :msg "All providers busy, waiting"})
                              ;; Interruptible sleep — see comment in handle-rate-limit-retries.
                              (Thread/sleep (long wait-ms)))
                            (recur (inc attempts)))
                          ;; No candidate could take the call. A SINGLE provider having been
                          ;; in play is NOT a fleet exhaustion — it's one provider being
                          ;; unavailable, and the CALLER owns where to go next. Surface it as
                          ;; `:provider-unavailable` (carrying the upstream transient's
                          ;; status/body) so the fleet-wide "all exhausted" wording is
                          ;; reserved for a real multi-provider walk.
                          (let [single? (<= (count @tried) 1)
                                te @last-transient-error
                                te-data (when te (ex-data te))]

                            (throw (ex-info
                                     (if single? "Provider unavailable" "All providers exhausted")
                                     (cond-> {:type (if single?
                                                      :svar.llm/provider-unavailable
                                                      :svar.llm/all-providers-exhausted)
                                              :prefs iter-prefs
                                              :tried @tried
                                              :format-failed @format-failed
                                              :attempts @failed-attempts
                                              :routed/trace @trace}
                                       (and single? (:status te-data))
                                       (assoc :status (:status te-data))

                                       (and single? (:body te-data))
                                       (assoc :body (:body te-data)))
                                     te)))))))))))

(defn with-pinned-provider
  "Calls `(f provider model-map)` once on the candidate that
   `with-provider-fallback` tries first. Use it when only that provider can
   serve the request, for example a prompt-cache warm. It has no fallback,
   retry or stream recovery: a failure throws to the caller and records
   nothing. A success records the same router state as `with-provider-fallback`.
   Throws `:svar/no-provider-available` when no candidate is available."
  [router prefs f]
  (budget-check! router)
  (if-let [[provider model-map] (select-and-claim! router prefs)]
    (let [start-ms (router-now-ms router)
          result (f provider model-map)
          prompt-cache (record-routed-success! router prefs provider model-map result start-ms)]

      (cond-> (assoc result
                :routed/provider-id (:id provider)
                :routed/model (:name model-map)
                :routed/actual {:provider (provider-label provider) :model (:name model-map)})
        prompt-cache
        (assoc :prompt-cache prompt-cache)))
    (throw (ex-info "No available provider matches the routing preferences."
                    {:type :svar/no-provider-available
                     :provider (:force-provider prefs)
                     :model (:force-model prefs)}))))

;; =============================================================================
;; Router creation
;; =============================================================================

(defn make-router
  "Creates a router from a vector of provider maps.

   Vector order = priority (first provider is highest priority).
   First model in provider vector = root model.
   Provider :base-url auto-resolved from KNOWN_PROVIDERS for known IDs.
   Model metadata auto-inferred from :name and merged with provider-scoped pricing/context.
   Duplicate provider :id values are a hard error.
   A provider map can carry `:cache-account`, the stable account of a rotating
   OAuth token. The prompt-cache context then uses it in place of `:api-key`, so
   a renewed token keeps the cache identity and another account changes it.

   `opts` - Optional map:
     :network   - {:timeout-ms N :ttft-timeout-ms N :first-byte-timeout-ms N
                   :idle-timeout-ms N :semantic-timeout-ms N :max-retries N ...}
                  router-level network defaults
     :budget    - {:max-tokens N :max-cost N} spend limits (nil = no limit)
     :rate-limit - {:same-provider-delays-ms [...] :fallback-after-ms N ...}
     :stream-recovery-delays-ms - waits before each same-provider re-send of a
                  stream that broke before its answer (default [1000 3000];
                  [] turns stream recovery off)
     :auth-retry-delays-ms - waits before each same-provider re-send after an auth
                  rejection that the routing pref :refresh-credentials answers
                  (default [0 2400 3600 4800]; [] turns the re-send off)
     :failure-threshold - Int. Failures before circuit opens (default: 5)
     :recovery-ms       - Int. Ms before open→half-open (default: 60000)
     :clock     - fn of no arguments that gives epoch ms (default: the wall clock).
                  Rate-limit windows, reset times, the circuit breaker and
                  prompt-cache samples use it.
     :elapsed-clock - fn of no arguments that gives ms, for retry budgets and
                  elapsed times only (default: `:clock` when given, else the
                  monotonic clock). Host sleep does not move the monotonic clock,
                  so a wait across a sleep does not spend a retry budget.

   Example:
     (make-router [{:id :blockether :api-key <key>
                    :models [{:name <model-a>} {:name <model-b>}]}
                   {:id :openai :api-key <key>
                    :models [{:name <model-a>} {:name <model-b>}]}]
                  {:budget {:max-tokens 1000000 :max-cost 5.0}})"
  ([providers] (make-router providers {}))
  ([providers opts]
   (when-not (sequential? providers)
     (throw (ex-info "make-router expects a vector of provider maps"
                     {:type :svar/invalid-providers :got (type providers)})))
   (when (empty? providers)
     (throw (ex-info "make-router requires at least one provider" {:type :svar/no-providers})))
   (let [normalized
         (vec (map-indexed normalize-provider providers))

         ids
         (map :id normalized)

         dupes
         (keys (filter (fn [[_ n]]
                         (> (long n) 1))
                       (frequencies ids)))

         merged
         (update (merge router-default-opts opts)
                 :prompt-cache
                 #(merge (:prompt-cache router-default-opts) %))

         prompt-cache-config
         (:prompt-cache merged)

         budget
         (:budget opts)

         init-provider-state
         {:requests []
          :tokens []
          :cb-state :closed
          :cb-failures 0
          :cb-open-until nil
          :cum {:requests 0 :total-tokens 0 :latencies []}}]

     (when (seq dupes)
       (throw (ex-info (str "Duplicate provider IDs: " (str/join ", " (map name dupes)))
                       {:type :svar/duplicate-provider-ids :ids dupes})))
     {:providers normalized
      :state (atom (zipmap ids (repeat init-provider-state)))
      :prompt-cache-meter {:state (atom {:routes {} :latest-route nil})
                           :window-size (max 1 (long (:window-size prompt-cache-config)))
                           :fresh-for-ms (max 1 (long (:fresh-for-ms prompt-cache-config)))}
      :budget budget
      :budget-state (when budget (atom {:total-tokens 0 :total-cost 0.0}))
      :network (merge DEFAULT_RETRY
                      {:timeout-ms DEFAULT_TIMEOUT_MS
                       :ttft-timeout-ms DEFAULT_TTFT_TIMEOUT_MS
                       :first-byte-timeout-ms DEFAULT_FIRST_BYTE_TIMEOUT_MS
                       :idle-timeout-ms DEFAULT_IDLE_TIMEOUT_MS
                       :semantic-timeout-ms DEFAULT_SEMANTIC_TIMEOUT_MS}
                      (:network opts))
      :tokens {:check-context? (let [cc (:check-context? (:tokens opts))]
                                 (if (some? cc) cc true))
               :pricing (merge MODEL_PRICING (:pricing (:tokens opts)))
               :context-limits (merge MODEL_CONTEXT_LIMITS (:context-limits (:tokens opts)))
               :output-reserve (:output-reserve (:tokens opts))}
      :clock (get opts :clock #(System/currentTimeMillis))
      :elapsed-clock (get opts :elapsed-clock (get opts :clock #(failure/monotonic-ms)))
      :window-ms (:window-ms merged)
      :cooldown-ms (:cooldown-ms merged)
      :max-wait-ms (:max-wait-ms merged)
      :rate-limit (merge DEFAULT_RATE_LIMIT_ROUTING (:rate-limit merged))
      :failure-threshold (:failure-threshold merged)
      :recovery-ms (:recovery-ms merged)
      :stream-recovery-delays-ms (vec (:stream-recovery-delays-ms merged))
      :auth-retry-delays-ms (vec (:auth-retry-delays-ms merged))
      :transient-status-codes (:transient-status-codes merged)})))

;; =============================================================================
;; Routing resolution
;; =============================================================================

(defn resolve-routing
  "Resolves :routing opts to prefs for with-provider-fallback.
   Returns {:prefs prefs-map :error-strategy kw}.
   Throws on invalid provider/model combinations.

   `:prefer-providers` declares ordered provider preference. Providers omitted
   from the list remain eligible afterward.

   `:on-auth-error :fallback-provider` opts into provider-scoped credential
   failover. `:exclude-providers` seeds providers already known unusable for this
   call, `:exclude-models` model NAMES it must not land on — a refusal that names the
   MODEL is a fact about the model, wherever it is served from.
   Auth fallback may release a provider/model pin only after that provider
   rejects auth, and never after visible streamed output.

   `:refresh-credentials` is the caller's credential source for a provider that
   rejected its credentials: `(fn [{:keys [provider model error attempt
   max-retries]}])` answering the provider map to re-send with, or nil to decline.
   The router re-sends on the same provider before `:on-auth-error` applies; the
   router option `:auth-retry-delays-ms` sets how often and how long it waits.

   `:reasoning` implies `:require-reasoning? true`, filtering selection to
   reasoning-capable models. `:reasoning :off` does not: any model can skip thinking.

   `:capabilities` is a set of model capabilities the call REQUIRES (today
   `#{:vision}`). It is a hard filter: providers with no model carrying every
   capability are skipped and routing fails rather than sending input the model
   cannot read. An explicit `:model`/`:provider`+`:model` pin still wins."
  [router routing-opts]
  (let [{:keys [optimize provider model on-transient-error reasoning reasoning-effort
                prefer-providers on-format-error format-retry-on on-auth-error exclude-providers
                exclude-models on-chunk capabilities prompt-cache-scope refresh-credentials]}
        routing-opts

        error-strategy
        (or on-transient-error :hybrid)

        ;; Build prefs map for with-provider-fallback
        base-prefs
        (cond
          ;; Exact provider + model override
          (and provider model) (let [p (first (filter #(= (:id %) provider) (:providers router)))]
                                 (when-not p
                                   (throw (ex-info (str "Unknown provider: " provider)
                                                   {:type :svar/routing-resolution-failed
                                                    :provider provider
                                                    :available (mapv :id (:providers router))})))
                                 (when-not (some #(= (:name %) model) (:models p))
                                   (throw (ex-info (str "Model " model
                                                        " not found in provider " provider)
                                                   {:type :svar/routing-resolution-failed
                                                    :provider provider
                                                    :model model
                                                    :available (mapv :name (:models p))})))
                                 {:strategy :root :force-provider provider :force-model model})
          ;; Provider override + optimize: honor the optimization
          ;; WITHIN the pinned provider (force-provider restricts to
          ;; it; :prefer selects the model). Without optimize, keep
          ;; the historical `:strategy :root` so a bare provider pin
          ;; still resolves to that provider's root model.
          (and provider optimize) {:force-provider provider :prefer optimize}
          provider {:strategy :root :force-provider provider :prefer :cost}
          ;; Model override — find in any provider
          model {:strategy :root :force-model model}
          ;; Ordered provider preference: pick the `:optimize`-best
          ;; model WITHIN each provider, walking the declared order
          ;; (with-provider-fallback handles fall-through on
          ;; failure). Use for cheap side-channel tasks where the
          ;; caller wants a deliberate plan order + smallest model
          ;; per plan, not a single global cost winner.
          (seq prefer-providers) {:prefer (or optimize :cost)
                                  :provider-order (vec prefer-providers)}
          ;; Optimize across all
          optimize {:prefer optimize}
          ;; Default — first model of first provider
          :else {:strategy :root})

        prefs
        (cond-> base-prefs
          prompt-cache-scope
          (assoc :prompt-cache-scope prompt-cache-scope)

          ;; `:off` asks for no thinking, which every model can serve.
          (and reasoning (not= :off (normalize-reasoning-level reasoning)))
          (assoc :require-reasoning? true)

          (seq capabilities)
          (assoc :capabilities (set capabilities))

          reasoning-effort
          (assoc :reasoning-effort reasoning-effort)

          on-format-error
          (assoc :on-format-error on-format-error)

          format-retry-on
          (assoc :format-retry-on format-retry-on)

          on-auth-error
          (assoc :on-auth-error on-auth-error)

          refresh-credentials
          (assoc :refresh-credentials refresh-credentials)

          (seq exclude-providers)
          (assoc :exclude-providers (set exclude-providers))

          (seq exclude-models)
          (assoc :exclude-models (set exclude-models))

          ;; Routing events fire live and remain in final `:routed/trace`.
          on-chunk
          (assoc :on-chunk on-chunk))]

    {:prefs prefs :error-strategy error-strategy}))

;; =============================================================================
;; Token Encoding Registry
;; =============================================================================

(def ^:private ^EncodingRegistry registry
  "Shared registry; load only the encoding requested by the first token count."
  (Encodings/newLazyEncodingRegistry))

(defn- model->encoding
  "Gets the encoding for a given model name.

   jtokkit only ships OpenAI (tiktoken) encodings. When a model is in
   jtokkit's `ModelType` table (e.g. `gpt-4o` → o200k_base, `gpt-4` →
   cl100k_base) we use that exact mapping. Everything else — Claude,
   Gemini, GLM, and newer OpenAI models not yet in this jtokkit version
   (`gpt-5.x`) — falls back to o200k_base.

   o200k_base is the right fallback, NOT cl100k_base. This is the only
   place token counts are ESTIMATED; the real per-call counts always come
   from the provider's `usage` (see `count-and-estimate`, which prefers
   `:api-usage`). The estimate is used for pre-flight context checks and
   `truncate-text`. Measured against live provider `usage.prompt_tokens`
   on a 674-char mixed English/Polish/code/unicode prompt:

     model           provider  cl100k   o200k
     gpt-4o            230      +4.3%   -3.0%
     gemini-2.5-pro    219      +9.6%   +1.8%
     glm-4.7           231      +3.9%   -3.5%

   o200k is closer for EVERY provider measured (Gemini dramatically so),
   and ties cl100k on plain English/code while cutting overcount ~18-23%
   on diacritics/CJK/emoji. Fixed per-family multipliers are deliberately
   avoided: Anthropic re-tokenizes between model versions (Opus 4.6→4.7
   shifted 1.0-1.35×), so any hard-coded factor goes stale. Callers who
   need exact Claude/Gemini counts should use the provider count_tokens
   API; this fallback is a fast, dependency-free, version-stable estimate."
  (^Encoding [^String model-name] (model->encoding model-name nil))
  (^Encoding [^String model-name tokenizer]
   (case tokenizer
     "o200k_base"
     (.getEncoding registry EncodingType/O200K_BASE)

     "cl100k_base"
     (.getEncoding registry EncodingType/CL100K_BASE)

     (try (let [^ModelType model-type (.orElseThrow (ModelType/fromName model-name))]
            (.getEncodingForModel registry model-type))
          (catch Exception _ (.getEncoding registry EncodingType/O200K_BASE))))))

;; =============================================================================
;; Token Input Limits
;; =============================================================================

(defn model-input-budget
  "Usable input tokens: the independent input cap, bounded also by a known total
   window minus output. An input-only cap is never reduced by output again."
  ^long [{:keys [context input-limit]} output-reserve]
  (let [window-budget (when context (max 0 (- (long context) (long output-reserve))))]
    (long (cond (and input-limit window-budget) (min (long input-limit) (long window-budget))
                input-limit input-limit
                window-budget window-budget
                :else (max 0 (- (long DEFAULT_CONTEXT_LIMIT) (long output-reserve)))))))

(defn model-output-budget
  "Default generation budget, bounded by the model's independent output cap."
  ^long [{:keys [context input-limit output-limit]}]
  (let [window
        (long (or context input-limit DEFAULT_CONTEXT_LIMIT))

        input
        (if input-limit (min window (long input-limit)) window)

        quarter
        (max 1 (quot input 4))]

    (if output-limit (min quarter (long output-limit)) quarter)))

(defn model-output-ceiling
  "Largest `max_tokens` the provider accepts for this model: the declared
   `:output-ceiling` when `:output-limit` is a deliberately lower default cap,
   else `:output-limit` itself. Nil when neither is known."
  [{:keys [output-limit output-ceiling]}]
  (or output-ceiling output-limit))

(defn max-input-tokens
  "Input budget respecting independent prompt and total-window limits."
  (^long [^String model] (max-input-tokens model {}))
  (^long [^String model {:keys [output-reserve trim-ratio context-limits input-limit]}]
   (let [limits
         (or context-limits MODEL_CONTEXT_LIMITS)

         limit
         (when (or (nil? input-limit) (contains? limits model)) (context-limit model limits))

         budget
         (model-input-budget {:context limit :input-limit input-limit}
                             (or output-reserve DEFAULT_OUTPUT_RESERVE))]

     (if trim-ratio
       (min budget (long (* (long (or limit input-limit)) (double trim-ratio))))
       budget))))

;; =============================================================================
;; Token Counting
;; =============================================================================

(defn count-tokens
  "Counts tokens for a given text string using the specified model's encoding.

   Counts ORDINARY: a tokenizer's own special tokens (`<|endoftext|>`,
   `<|endofprompt|>` in o200k) are counted as the plain text they are. The
   special-token-aware `countTokens` THROWS on them — and a conversation quotes
   such a string the moment an agent reads a tiktoken vocabulary table or a
   harmony prompt. That killed whole sessions: once a tool result carried the
   literal, every later turn re-counted it and the turn worker died, so the
   session could never be continued. Counting is an ESTIMATE for pre-flight
   context checks; nothing here encodes text for a model, so there is nothing
   these tokens could confuse."
  (^long [^String model ^String text] (count-tokens model text {}))
  (^long [^String model ^String text {:keys [tokenizer]}]
   (let [encoding (model->encoding model tokenizer)]
     (.countTokensOrdinary encoding text))))

(defn- tokens-per-message
  "Returns the number of overhead tokens per message for a model."
  [^String model]
  (cond (str/includes? model "gpt-4o") 4
        (str/includes? model "gpt-4") 3
        (str/includes? model "gpt-3.5") 4
        (str/includes? model "claude") 3
        (str/includes? model "llama") 3
        (str/includes? model "mistral") 3
        :else 4))

(defn- tokens-per-name
  "Returns additional tokens if a message has a 'name' field."
  [^String _model]
  1)

;; =============================================================================
;; Image Token Estimation (OpenAI Vision Formula)
;; =============================================================================

(def ^:private ^:const IMAGE_TOKEN_FALLBACK
  "Fallback token estimate when image dimensions can't be determined."
  765)

(def ^:private ^:const IMAGE_URL_TIMEOUT_MS
  "Timeout in milliseconds for fetching image headers from URLs."
  3000)

(defn- image-dimensions
  "Reads [width height] straight out of an image's HEADER bytes, without
   decoding pixels and without `javax.imageio` (which drags in `java.desktop`).

   The parsing itself is plain Java — [[com.blockether.svar.ImageHeader]] —
   which understands PNG, JPEG, GIF, BMP and WebP, every format an LLM vision
   endpoint accepts. Returns nil for anything unrecognised or truncated, and
   the caller then falls back to [[IMAGE_TOKEN_FALLBACK]]."
  [^bytes b]
  (when-some [wh (ImageHeader/dimensions b)]
    [(aget ^ints wh 0) (aget ^ints wh 1)]))

(defn- image-dimensions-from-base64
  "Extracts image dimensions from a base64-encoded image string."
  [^String base64-str]
  (try (image-dimensions (.decode (Base64/getDecoder) base64-str)) (catch Exception _ nil)))

(defn- image-dimensions-from-url
  "Fetches image dimensions from an HTTP(S) URL by reading only the
   image header metadata."
  [^String url-str]
  (try (let [url
             (.toURL (URI. url-str))

             conn
             ^HttpURLConnection (.openConnection url)]

         (.setConnectTimeout conn IMAGE_URL_TIMEOUT_MS)
         (.setReadTimeout conn IMAGE_URL_TIMEOUT_MS)
         (.setRequestMethod conn "GET")
         (.setRequestProperty conn "Range" "bytes=0-65535")
         (try (with-open [is (.getInputStream conn)]
                (image-dimensions (.readAllBytes is)))
              (finally (.disconnect conn))))
       (catch Exception _ nil)))

(defn- calculate-image-tokens
  "Applies OpenAI's vision token formula given image dimensions."
  ^long [^long width ^long height detail]
  (if (= "low" detail)
    85
    (let [max-side
          (double (max width height))

          scale1
          (if (> max-side 2048.0) (/ 2048.0 max-side) 1.0)

          w1
          (* (double width) scale1)

          h1
          (* (double height) scale1)

          min-side
          (min w1 h1)

          scale2
          (if (> min-side 768.0) (/ 768.0 min-side) 1.0)

          w2
          (* w1 scale2)

          h2
          (* h1 scale2)

          tiles-w
          (long (Math/ceil (/ w2 512.0)))

          tiles-h
          (long (Math/ceil (/ h2 512.0)))

          tiles
          (* tiles-w tiles-h)]

      (+ (* 170 tiles) 85))))

(defn- estimate-image-block-tokens
  "Estimates tokens for a single image_url message block."
  ^long [block]
  (let [url
        (get-in block [:image_url :url] "")

        detail
        (get-in block [:image_url :detail])]

    (if (= "low" detail)
      85
      (let [dims (cond (str/starts-with? url "data:") (let [comma-idx (str/index-of url ",")]
                                                        (when comma-idx
                                                          (image-dimensions-from-base64
                                                            (subs url (inc (long comma-idx))))))
                       (or (str/starts-with? url "http://") (str/starts-with? url "https://"))
                       (image-dimensions-from-url url)
                       :else nil)]
        (if dims
          (calculate-image-tokens (long (first dims)) (long (second dims)) detail)
          IMAGE_TOKEN_FALLBACK)))))

;; =============================================================================
;; Content Extraction for Token Counting
;; =============================================================================

(defn- encoded-tokens
  ^long [^Encoding encoding value]
  ;; ordinary, for the reason in `count-tokens`
  (long (.countTokensOrdinary encoding (str (or value "")))))

(defn- block-field [block k] (if (contains? block k) (get block k) (get block (name k))))

(defn- responses-reasoning-tokens
  "Coarse hidden-reasoning estimate for a serialized or prepared Responses item.
   Like Codex, approximate base64 decoded bytes minus the 650-byte envelope, then
   ceil(bytes / 4). Other providers' signatures are not this format. Usage or a
   provider's exact counter remains authoritative; never BPE-tokenize ciphertext."
  ^long [signature]
  (let [item
        (if (map? signature)
          signature
          (when (and (string? signature) (str/starts-with? (str/trim signature) "{"))
            (try (json/read-json signature) (catch Exception _ nil))))

        encrypted
        (when (and (map? item) (= "reasoning" (block-field item :type)))
          (block-field item :encrypted_content))]

    (if (string? encrypted) (quot (+ (max 0 (- (quot (* 3 (count encrypted)) 4) 650)) 3) 4) 0)))

(defn- content-tokens
  "Counts canonical message content without mistaking image base64 for text.

   Text and images retain their native estimates. Thinking counts the larger of
   readable text and the Responses hidden-reasoning estimate, not both. Ordinary
   signatures and text echoes add no tokens. Tool payloads and nested results count normally."
  ^long [^Encoding encoding content]
  (letfn
    [(json-tokens ^long [value] (encoded-tokens encoding (json/write-json-str value)))
     (tokens ^long [value]
       (cond (string? value) (encoded-tokens encoding value)
             (sequential? value) (long (reduce + 0 (map tokens value)))
             (not (map? value)) 0
             :else (let [kind (some-> (block-field value :type)
                                      name)]
                     (case kind
                       ("text" "input_text" "output_text" "summary_text" "reasoning_text")
                       (encoded-tokens encoding (block-field value :text))

                       "image_url"
                       (long (estimate-image-block-tokens value))

                       "input_image"
                       (long (estimate-image-block-tokens {:image_url
                                                           {:url (block-field value :image_url)
                                                            :detail (block-field value :detail)}}))

                       "reasoning"
                       (max (long (tokens (block-field value :summary)))
                            (long (tokens (block-field value :content)))
                            (responses-reasoning-tokens value))

                       "function_call"
                       (+ (long (json-tokens {:call_id (block-field value :call_id)
                                              :name (block-field value :name)}))
                          (encoded-tokens encoding (block-field value :arguments)))

                       "function_call_output"
                       (+ (long (json-tokens {:call_id (block-field value :call_id)}))
                          (long (tokens (block-field value :output))))

                       "thinking"
                       (max (encoded-tokens encoding (block-field value :thinking))
                            (responses-reasoning-tokens (block-field value :thinking-signature)))

                       "tool_use"
                       (json-tokens {:id (block-field value :id)
                                     :name (block-field value :name)
                                     :input (or (block-field value :input) {})})

                       "tool_result"
                       (long (+ (long (json-tokens {:tool_use_id (block-field value :tool_use_id)
                                                    :is_error (boolean (block-field value
                                                                                    :is_error))}))
                                (long (tokens (block-field value :content)))))

                       (json-tokens value)))))]
    (tokens content)))

(defn count-messages
  "Estimates canonical message tokens, including Responses hidden reasoning,
   readable thinking, tool payloads, text and images. Replay signatures are not text;
   provider usage or exact counting remains authoritative."
  (^long [^String model messages] (count-messages model messages {}))
  (^long [^String model messages {:keys [tokenizer]}]
   (let [encoding
         (model->encoding model tokenizer)

         tpm
         (tokens-per-message model)

         tpn
         (tokens-per-name model)

         message-tokens
         (reduce (fn [^long acc {:keys [role content name] :as _message}]
                   (+ acc
                      (long tpm)
                      (encoded-tokens encoding
                                      (some-> role
                                              clojure.core/name))
                      (content-tokens encoding content)
                      (if name (+ (long tpn) (encoded-tokens encoding name)) 0)))
                 0
                 messages)

         reply-priming
         3]

     (+ (long message-tokens) reply-priming))))

(defn responses-request-accounting
  "Content-free estimate of a prepared Responses request, after replay filtering.

   Components sum to :input-tokens. Messages/instructions include their framing;
   reply priming is charged once. Tools and output formats use their wire schemas.
   Generation/cache controls are not input. Opaque reasoning uses the hidden-token
   heuristic, never ciphertext BPE. Provider usage remains authoritative."
  ([^String model body] (responses-request-accounting model body {}))
  ([^String model body {:keys [tokenizer] :as opts}]
   (let [input
         (block-field body :input)

         items
         (if (string? input) [{:role "user" :content input}] input)

         messages
         (mapv (fn [item]
                 {:role
                  (or (block-field item :role)
                      (if (= "function_call_output" (block-field item :type)) "tool" "assistant"))
                  :content (if (or (= "message" (block-field item :type)) (block-field item :role))
                             (block-field item :content)
                             item)})
               items)

         instructions
         (block-field body :instructions)

         encoding
         (model->encoding model tokenizer)

         tools
         (block-field body :tools)

         format
         (some-> (block-field body :text)
                 (block-field :format))

         priming
         (count-messages model [] opts)

         components
         {:messages (- (count-messages model messages opts) priming)
          :instructions (if (seq instructions)
                          (- (count-messages model [{:role "system" :content instructions}] opts)
                             priming)
                          0)
          :tools (if (seq tools) (encoded-tokens encoding (json/write-json-str tools)) 0)
          :output-format (if (seq format) (encoded-tokens encoding (json/write-json-str format)) 0)
          :reply-priming priming}]

     {:source :svar-estimate
      :projection :prepared-request
      :model model
      :api-style :openai-compatible-responses
      :input-tokens (reduce + 0 (vals components))
      :components components})))

(defn count-responses-request
  "Estimate a prepared Responses request. See `responses-request-accounting` for
   the component counts and their scope. Provider usage remains authoritative."
  ^long [^String model body]
  (long (:input-tokens (responses-request-accounting model body))))

;; =============================================================================
;; Cost Estimation
;; =============================================================================

(defn- get-model-pricing
  "Gets pricing for a model, with fallback to default.
   Handles model name variations by checking for partial matches."
  ([^String model] (get-model-pricing model MODEL_PRICING))
  ([^String model pricing]
   (or (get pricing model)
       (some (fn [[k v]]
               (when (and (string? k) (str/includes? model k)) v))
             pricing)
       (:default pricing))))

(defn- million-cost
  [tokens rate]
  (* (/ (double (max 0 (long (or tokens 0)))) 1000000.0) (double (or rate 0.0))))

(defn- tiered-rate
  "Rate of the long-input tier of `k` that `selector-tokens` reaches, or nil.
   Some providers price full requests differently above a public input size."
  [pricing k selector-tokens]
  (let [selector-tokens
        (long (or selector-tokens 0))

        over-272k
        (keyword (str (name k) "-over-272k"))

        over-200k
        (keyword (str (name k) "-over-200k"))

        over-100k
        (keyword (str (name k) "-over-100k"))]

    (or (when (> selector-tokens 272000) (get pricing over-272k))
        (when (> selector-tokens 200000) (get pricing over-200k))
        (when (> selector-tokens 100000) (get pricing over-100k)))))

(defn- tier-rate
  "Rate of `k` for a request of `selector-tokens` input: its reached tier, else its base."
  [pricing k selector-tokens]
  (or (tiered-rate pricing k selector-tokens) (get pricing k)))

(defn- cache-write-rate
  "`:cache-write` and `:cache-write-5m` name one 5-minute rate. A reached tier of either
   beats both base rates, because models.dev tiers only `cache_write`."
  [pricing ttl input-tokens]
  (or (if (= :1h ttl)
        (tier-rate pricing :cache-write-1h input-tokens)
        (or (some #(tiered-rate pricing % input-tokens) [:cache-write-5m :cache-write])
            (get pricing :cache-write-5m)))
      (tier-rate pricing :cache-write input-tokens)
      (tier-rate pricing :input input-tokens)))

(defn- usage-cache-tokens
  "Pull cache-read / cache-write tokens out of the Phase A canonical
   `:input-tokens-details` shape. Returns 0 / 0 when the shape is
   absent."
  [api-usage]
  (let [details (:input-tokens-details api-usage)]
    {:cached-tokens (long (or (:cache-read details) 0))
     :cache-creation-tokens (long (or (:cache-write details) 0))}))

(defn estimate-cost
  "Estimates USD cost with separate uncached input, cached input, cache
   creation, and output components. Rates are USD per 1M tokens.

   Since svar 0.6.0 the canonical usage shape is INCLUSIVE —
   `:input-tokens` is always the TOTAL prompt tokens regardless of
   provider (Anthropic-additive raw values are summed at the canonical
   normalizer boundary). Cached and cache-creation tokens are
   SUBSETS of `:input-tokens`, so they're subtracted to compute the
   uncached-regular portion before pricing. No more
   `:cache-tokens-in-input?` flag — the meaning is uniform."
  ([model input-tokens output-tokens]
   (estimate-cost model input-tokens output-tokens MODEL_PRICING))
  ([model input-tokens output-tokens pricing-map]
   (estimate-cost model input-tokens output-tokens pricing-map {}))
  ([model input-tokens output-tokens pricing-map opts]
   (let [pricing
         (get-model-pricing model pricing-map)

         {:keys [cached-tokens cache-creation-tokens]}
         (merge (usage-cache-tokens (:api-usage opts))
                (select-keys opts [:cached-tokens :cache-creation-tokens]))

         cached-tokens
         (long (or cached-tokens 0))

         cache-creation-tokens
         (long (or cache-creation-tokens 0))

         input-uncached-tokens
         (max 0 (- (long input-tokens) cached-tokens cache-creation-tokens))

         input-rate
         (tier-rate pricing :input input-tokens)

         cached-rate
         (or (tier-rate pricing :cached-input input-tokens) input-rate)

         output-rate
         (tier-rate pricing :output input-tokens)

         cache-write-rate
         (cache-write-rate pricing (or (:cache-creation-ttl opts) :5min) input-tokens)

         input-uncached-cost
         (double (million-cost input-uncached-tokens input-rate))

         input-cached-cost
         (double (million-cost cached-tokens cached-rate))

         input-cache-write-cost
         (double (million-cost cache-creation-tokens cache-write-rate))

         input-cost
         (+ input-uncached-cost input-cached-cost input-cache-write-cost)

         output-cost
         (double (million-cost output-tokens output-rate))

         total-cost
         (+ input-cost output-cost)]

     {:input-cost input-cost
      :input-uncached-cost input-uncached-cost
      :input-cached-cost input-cached-cost
      :input-cache-write-cost input-cache-write-cost
      :cache-read-cost input-cached-cost
      :cache-write-cost input-cache-write-cost
      :output-cost output-cost
      :total-cost total-cost
      :input-uncached-tokens input-uncached-tokens
      :input-cached-tokens cached-tokens
      :input-cache-write-tokens cache-creation-tokens
      :output-tokens output-tokens
      :model model
      :pricing pricing})))

;; =============================================================================
;; Convenience Functions
;; =============================================================================

(defn- content-cache-ttl
  [content]
  (cond (map? content) (when (:svar/cache content) (:svar/cache-ttl content))
        (sequential? content) (some content-cache-ttl content)
        :else nil))

(defn- messages-cache-creation-ttl
  [messages]
  (if (some #(= :1h (content-cache-ttl (:content %))) messages) :1h :5min))

(defn count-and-estimate
  "Counts tokens and estimates cost in one call. Cost map separates
   uncached input, cached-read input, cache-write input, output, and total."
  ([^String model messages ^String output-text] (count-and-estimate model messages output-text {}))
  ([^String model messages ^String output-text
    {:keys [pricing input-tokens api-usage cache-creation-ttl]}]
   (let [;; Canonical shape (Phase A): :input-tokens is TOTAL,
         ;; :input-tokens-details holds subset breakdown.
         input-tokens
         (long (or (:input-tokens api-usage) input-tokens (count-messages model messages)))

         output-tokens
         (long (or (:output-tokens api-usage) (count-tokens model output-text)))

         reasoning-tokens
         (long (or (get-in api-usage [:output-tokens-details :reasoning]) 0))

         details
         (:input-tokens-details api-usage)

         cached-tokens
         (long (or (:cache-read details) 0))

         cache-creation-tokens
         (long (or (:cache-write details) 0))

         total-tokens
         (+ input-tokens output-tokens)

         cost
         (estimate-cost model
                        input-tokens
                        output-tokens
                        (or pricing MODEL_PRICING)
                        {:api-usage api-usage
                         :cached-tokens cached-tokens
                         :cache-creation-tokens cache-creation-tokens
                         :cache-creation-ttl (or cache-creation-ttl
                                                 (messages-cache-creation-ttl messages))})]

     {:input-tokens input-tokens
      :output-tokens output-tokens
      :reasoning-tokens reasoning-tokens
      :cached-tokens cached-tokens
      :cache-creation-tokens cache-creation-tokens
      :total-tokens total-tokens
      :cost cost})))

(defn format-cost
  "Formats a cost value as a human-readable USD string."
  [cost]
  (if (< (double cost) 0.0001)
    "<$0.0001"
    (String/format Locale/US "$%.4f" (into-array Object [(double cost)]))))

;; =============================================================================
;; Token-Aware Truncation
;; =============================================================================

(defn truncate-text
  "Truncates text to fit within a token limit.
   Uses proper tokenization to ensure accurate truncation."
  ([^String model ^String text ^long max-tokens] (truncate-text model text max-tokens {}))
  ([^String model ^String text ^long max-tokens {:keys [truncation-marker from] :or {from :end}}]
   (when (nil? text) (anomaly/incorrect! "Cannot truncate nil text" {:type :svar.tokens/nil-input}))
   (when (<= max-tokens 0)
     (anomaly/incorrect! "max-tokens must be positive"
                         {:type :svar.tokens/invalid-limit :max-tokens max-tokens}))
   (let [^Encoding encoding
         (model->encoding model)

         ^IntArrayList tokens
         ;; ordinary, for the reason in `count-tokens`: text carrying a literal
         ;; `<|endoftext|>` must truncate, not throw
         (.encodeOrdinary encoding text)

         token-count
         (.size tokens)]

     (if (<= token-count max-tokens)
       text
       (let [marker-tokens
             (if truncation-marker (.size (.encodeOrdinary encoding ^String truncation-marker)) 0)

             effective-max
             (int (- max-tokens (long marker-tokens)))

             ;; Convert IntArrayList to int[] for slicing
             token-array
             (.toArray tokens)

             truncated-ints
             (case from
               :end
               (take effective-max token-array)

               :start
               (drop (- token-count effective-max) token-array)

               :middle
               (let [half
                     (quot effective-max 2)

                     first-half
                     (take half token-array)

                     second-half
                     (drop (- token-count half) token-array)]

                 (concat first-half second-half)))

             truncated-list
             (let [list (IntArrayList.)]
               (doseq [t truncated-ints]
                 (.add list (int t)))
               list)

             truncated-text
             (.decode encoding truncated-list)]

         (if truncation-marker
           (case from
             :end
             (str truncated-text truncation-marker)

             :start
             (str truncation-marker truncated-text)

             :middle
             (let [parts (str/split truncated-text #"\s+" 2)]
               (if (> (count parts) 1)
                 (str (first parts) truncation-marker (second parts))
                 (str truncated-text truncation-marker))))
           truncated-text))))))

;; =============================================================================
;; Pre-flight Context Checking
;; =============================================================================

(def ^:const CONTEXT_REFINE_UTILIZATION
  "Utilization threshold above which an offline tiktoken estimate is no
   longer trustworthy enough to decide the overflow verdict. When the
   offline estimate puts a prompt at or above this fraction of the input
   budget AND the caller supplied an `:exact-count-fn` (e.g. Anthropic's
   `count_tokens` API), `check-context-limit` re-counts exactly. Below it
   the offline estimate already decides correctly, so no exact count is
   fetched — this is the policy that keeps a network round-trip off the
   hot path for the common small-prompt case."
  0.85)

(defn check-context-limit
  "Checks if messages fit within model context limit.

   Token-count sources, in priority order:

   1. `:input-tokens` (optional) — a pre-counted value used verbatim.
   2. `:exact-count-fn` (optional) — a 0-arg thunk returning an exact
      count (long) or nil. Called ONLY when the offline estimate's
      utilization is at/above `CONTEXT_REFINE_UTILIZATION`, i.e. near the
      limit where precision flips the verdict; nil result falls back to
      the offline estimate. This is where the refinement *policy* lives —
      callers (e.g. the Anthropic `count_tokens` path) inject only the
      *transport*.
   3. Offline `count-messages` tiktoken estimate. `:message-token-counter`
      (optional) replaces it with a host counter of the same result, called
      as `(f model messages {:tokenizer t})`, so a host can reuse its counts."
  ([^String model messages] (check-context-limit model messages {}))
  ([^String model messages
    {:keys [output-reserve throw? context-limits input-tokens exact-count-fn tokenizer
            message-token-counter]
     :or {output-reserve DEFAULT_OUTPUT_RESERVE throw? false}
     :as opts}]
   (let
     [ctx-limit
      (context-limit model (or context-limits MODEL_CONTEXT_LIMITS))

      effective-reserve
      (long output-reserve)

      max-input
      (max-input-tokens model opts)

      offline-tokens
      (long (or input-tokens
                ((or message-token-counter count-messages) model messages {:tokenizer tokenizer})))

      ;; Refine near the limit: only when the cheap estimate says we're
      ;; close enough that its imprecision could change ok?/overflow.
      refine?
      (and exact-count-fn
           (nil? input-tokens)
           (>= (/ (double offline-tokens) (double (max 1 max-input)))
               (double CONTEXT_REFINE_UTILIZATION)))

      input-tokens
      (long (or (when refine? (exact-count-fn)) offline-tokens))

      ok?
      (<= input-tokens max-input)

      overflow
      (if ok? 0 (- input-tokens max-input))

      result
      {:ok? ok?
       :input-tokens input-tokens
       :max-input-tokens max-input
       :context-limit ctx-limit
       :output-reserve effective-reserve
       :overflow overflow
       :utilization (double (/ input-tokens (max 1 max-input)))
       :error
       (when-not ok?
         (format
           "Context overflow: %d tokens exceed limit of %d (model %s has %d context, reserving %d for output). Reduce input by %d tokens."
           input-tokens
           max-input
           model
           ctx-limit
           effective-reserve
           overflow))}]

     (when (and throw? (not ok?))
       (anomaly/incorrect! (:error result)
                           {:type :svar.tokens/context-overflow
                            :model model
                            :input-tokens input-tokens
                            :max-input-tokens max-input
                            :overflow overflow}))
     result)))

;; =============================================================================
;; Router observability + management
;; =============================================================================

(defn router-stats
  "Returns cumulative + windowed stats for the router."
  [router]
  (let [current-state
        @(:state router)

        budget-state
        (when (:budget-state router) @(:budget-state router))

        provider-stats
        (reduce-kv (fn [acc pid ps]
                     (let [windowed-requests
                           (router-prune-window router (:requests ps []))

                           windowed-tokens
                           (router-prune-window router (:tokens ps []))

                           cum
                           (or (:cum ps) {})

                           latencies
                           (or (:latencies cum) [])

                           avg-latency
                           (if (seq latencies)
                             (/ (double (reduce + 0 latencies)) (long (count latencies)))
                             0.0)]

                       (assoc acc
                         pid {:circuit-breaker (cb-state router ps)
                              :cb-failures (or (:cb-failures ps) 0)
                              :windowed {:requests (count windowed-requests)
                                         :tokens (reduce + 0 (map :n windowed-tokens))}
                              :cumulative {:requests (or (:requests cum) 0)
                                           :total-tokens (or (:total-tokens cum) 0)
                                           :avg-latency-ms avg-latency}})))
                   {}
                   current-state)

        total-requests
        (reduce + 0 (map #(get-in % [1 :cumulative :requests]) provider-stats))

        total-tokens
        (reduce + 0 (map #(get-in % [1 :cumulative :total-tokens]) provider-stats))]

    (cond-> {:total {:requests total-requests :tokens total-tokens} :providers provider-stats}
      budget-state
      (assoc :budget {:limit (:budget router) :spent budget-state}))))

(defn reset-budget!
  "Resets the router's token/cost budget counters to zero."
  [router]
  (when-let [bs (:budget-state router)]
    (reset! bs {:total-tokens 0 :total-cost 0.0}))
  router)

(defn reset-provider!
  "Manually resets a provider's circuit breaker to :closed."
  [router provider-id]
  (swap! (:state router) update
    provider-id
    (fn [ps]
      (assoc ps
        :cb-state :closed
        :cb-failures 0
        :cb-open-until nil)))
  router)

(defn resolve-effective-model
  "Resolves the effective routed model from the router, optionally applying
   routing overrides.

   Returns a model descriptor map (or nil when no provider is available):
   {:name :reasoning? :capabilities :provider :api-style :pricing :context ...}

   `overrides` (optional map):
     :optimize  — :cost | :speed | :intelligence (translated to :prefer)
     :provider  — explicit provider id keyword
     :model     — explicit model name string
     :reasoning — reasoning level keyword (implies reasoning-capable model)
     :capabilities — set of capabilities the call REQUIRES, e.g. `#{:vision}`;
                      nil when no routable model carries every one of them
     :exclude-providers — set of provider ids this call must NOT land on; a caller
                      that already learned a provider's wire refuses its payload asks
                     what it would use INSTEAD
     :exclude-models — set of model NAMES this call must NOT land on
     :prefer-providers — ordered provider ids tried first; the ranking key the ask
                      path builds from the same key, so a caller that asks what it
                      WOULD use sees the provider it is about to prefer

   (resolve-effective-model router)                                         ;; root model
   (resolve-effective-model router {:optimize :cost})                       ;; cheapest
   (resolve-effective-model router {:optimize :intelligence})               ;; frontier
   (resolve-effective-model router {:provider :openai :model \"gpt-5-mini\"}) ;; exact"
  ([router] (resolve-effective-model router nil))
  ([router overrides]
   (when router
     (let [routing-opts
           (select-keys overrides
                        [:optimize :provider :model :reasoning :capabilities :exclude-providers
                         :exclude-models :prefer-providers])

           {:keys [prefs]}
           (resolve-routing router routing-opts)

           [provider model-map]
           (select-provider router prefs)

           reasoning-level
           (some-> (:reasoning overrides)
                   normalize-reasoning-level)]

       (when model-map
         (cond-> {:name (:name model-map)
                  :reasoning? (boolean (:reasoning? model-map))
                  ;; What the model can READ, not just how it thinks: a channel
                  ;; holding an image asks this before deciding whether to send
                  ;; the pixels or route the description elsewhere.
                  :capabilities (or (:capabilities model-map) #{})
                  ;; Capability, not vendor: `normalize-provider` stamped these
                  ;; from the wire the model actually rides, so a channel can
                  ;; decide whether to OFFER a reasoning-depth, verbosity or
                  ;; thinking-display control without owning a model table of
                  ;; its own.
                  :reasoning-style (:reasoning-style model-map)
                  :reasoning-effort? (boolean (:reasoning-effort? model-map))
                  :reasoning-effort-options (:reasoning-effort-options model-map)
                  :verbosity-style (:verbosity-style model-map)
                  :verbosity-options (:verbosity-options model-map)
                  :thinking-display-style (:thinking-display-style model-map)
                  :thinking-display-options (:thinking-display-options model-map)
                  :provider (:id provider)
                  ;; The model's own api-style wins, exactly as the request path
                  ;; resolves it — one Copilot provider serves an Anthropic wire
                  ;; for Claude and a Responses wire for GPT.
                  :api-style (or (:api-style model-map) (:api-style provider))
                  :pricing (:pricing model-map)
                  :context (:context model-map)
                  :intelligence (:intelligence model-map)
                  :speed (:speed model-map)}
           reasoning-level
           (assoc :reasoning reasoning-level)))))))
