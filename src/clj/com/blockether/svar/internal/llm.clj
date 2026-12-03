(ns com.blockether.svar.internal.llm
  "LLM client layer: HTTP transport, message construction, and all LLM interaction
   functions (ask!, abstract!, eval!, refine!, models!, sample!)."
  (:require [babashka.http-client :as http]
            [charred.api :as json]
            [clojure.string :as str]
            [com.blockether.anomaly.core :as anomaly]
            [com.blockether.svar.internal.anthropic-threads :as threads]
            [com.blockether.svar.internal.jsonish :as jsonish]
            [com.blockether.svar.internal.failure :as failure]
            [com.blockether.svar.internal.router :as router]
            [com.blockether.svar.internal.ratelimit :as ratelimit]
            [com.blockether.svar.internal.spec :as spec]
            [com.blockether.svar.internal.util :as util]
            [taoensso.trove :as trove]
            [com.blockether.svar.internal.usage :as usage])
  (:import
    (java.io BufferedReader Closeable InputStreamReader)
    (java.net URI)
    (java.net.http HttpClient HttpResponse WebSocket WebSocket$Listener WebSocketHandshakeException)
    (java.util.concurrent CompletableFuture LinkedBlockingQueue TimeUnit TimeoutException)))

;; =============================================================================
;; Correlation context
;; =============================================================================

(def ^:dynamic *log-context*
  "Optional map bound by callers to add context to SVAR logs.
   e.g. {:query-id \"abc\" :iteration 0}
   When bound, all HTTP logs include this context."
  nil)

(def ^:private stream-line-trace-enabled?
  "True when -Dsvar.stream.trace=true (or =1) was passed at JVM start.
   Reads the system property ONCE at load time so the hot per-line
   trace branch reduces to a single cached boolean check; no
   property lookup per SSE line.

   When enabled, the SSE reader loop emits one
   `::stream-line-trace` log entry per N lines (and ALWAYS when the
   inter-line gap is >= STREAM_LINE_TRACE_GAP_MS), carrying:
     :line-count, :gap-ms, :line-preview (capped),
     :content-acc-len, :reasoning-acc-len, :last-event-type.
   Use to prove whether a long-running stream is (a) silent
   server-side, (b) producing periodic pings only, or (c) producing
   real model deltas - the three cases the watchdogs treat
   differently."
  (let [v (some-> (System/getProperty "svar.stream.trace")
                  str/lower-case)]
    (contains? #{"true" "1" "yes" "on"} v)))

(def ^:private ^:const STREAM_LINE_TRACE_EVERY_N
  "Periodic-summary line interval when stream-line-trace is on."
  25)

(def ^:private ^:const STREAM_LINE_TRACE_GAP_MS
  "Force a stream-line-trace log when inter-line gap >= this many ms,
   regardless of the periodic interval. Catches 'real thinking pause'
   moments where N consecutive lines arrive in <1ms and then nothing
   for seconds."
  2000)

(def ^:private ^:const STREAM_LINE_TRACE_PREVIEW_CHARS
  "Cap on :line-preview length carried in each trace log."
  240)

(defn- log-data
  "Merges optional log context into structured log data."
  [data]
  (if-let [ctx *log-context*]
    (merge (select-keys ctx [:query-id :iteration]) data)
    data))

;; =============================================================================
;; HTTP Utilities
;; =============================================================================

(def ^:private connection-error? "See `failure/connection-error?`." failure/connection-error?)

(def ^:private connection-error->ex-info
  "See `failure/connection-error->ex-info`."
  failure/connection-error->ex-info)

(def ^:private mark-connection-healthy!
  "See `failure/mark-connection-healthy!`."
  failure/mark-connection-healthy!)

(def ^:private shared-http-executor
  "Cached thread pool that backs the shared HttpClient.

   Used to use a virtual-thread-per-task executor, but JDK virtual threads
   on HTTP/2 + JDK 25 occasionally pinned `CompletableFuture.get` past every
   timer (see TTFT watchdog rationale) and complicated cancellation. A
   plain cached thread pool with daemon threads keeps HTTP/1.1 streaming
   responsive and lets the JVM exit cleanly when `shutdown-http-client!`
   runs."
  (delay (let [counter
               (java.util.concurrent.atomic.AtomicInteger.)

               factory
               (reify
                 java.util.concurrent.ThreadFactory
                   (newThread [_ r]
                     (doto (Thread. ^Runnable r (str "svar-http-" (.incrementAndGet counter)))
                       (.setDaemon true))))]

           (java.util.concurrent.Executors/newCachedThreadPool factory))))

(defn- build-shared-http-client
  "Construct the shared JDK HttpClient. HTTP/1.1 PIN - some remote providers
   and local LLM servers (LM Studio, Ollama) choke on HTTP/2 trailers; if you
   need HTTP/2 for a specific call build a second client, do NOT flip this."
  []
  (http/client (assoc http/default-client-opts
                 :executor @shared-http-executor
                 :version :http1.1)))

(def ^:private shared-http-client*
  "Resettable holder (atom) for the single shared HttpClient reused across
   ALL LLM requests. Shared because each fresh JDK HttpClient spins its own
   never-GC'd SelectorManager thread (OOM after ~108 4clojure tasks).

   RESETTABLE because the JDK client's SelectorManager thread can DIE mid-life
   (its run loop catches an unexpected Throwable, or an interrupted/aborted
   exchange wedges it) - after which EVERY send fails with 'selector manager
   closed'. `reset-shared-http-client!` rebuilds it; `with-http-client-heal`
   wires the rebuild+retry into the request paths so a dead client self-heals
   instead of failing every subsequent turn until a process restart."
  (atom nil))

(defn- current-http-client
  "The live shared HttpClient, built on first use."
  []
  (or @shared-http-client*
      (swap! shared-http-client* (fn [c]
                                   (or c (build-shared-http-client))))))

(defn- reset-shared-http-client!
  "Rebuild the shared HttpClient (its predecessor's SelectorManager died).
   Returns the fresh client."
  []
  (reset! shared-http-client* (build-shared-http-client)))

(defn- dead-http-client-error?
  "True when a throwable (anywhere in its cause chain) signals the shared JDK
   HttpClient is unusable - its SelectorManager thread exited ('selector
   manager closed') or its executor was shut down (RejectedExecutionException).
   The cure is rebuilding the client."
  [^Throwable t]
  (boolean (some (fn [e]
                   (or (instance? java.util.concurrent.RejectedExecutionException e)
                       (let [m (str/lower-case (or (ex-message e) ""))]
                         (or (str/includes? m "selector manager")
                             (str/includes? m "httpclient is stopped")
                             (str/includes? m "client is stopped")))))
                 (take-while some? (iterate ex-cause t)))))

(defn- stale-connection-error?
  "True when a throwable (anywhere in its cause chain) shows that the peer closed
   the connection before it sent any response byte ('header parser received no
   bytes'). This happens when a request reuses a pooled HTTP/1.1 connection that
   the server closed right after its previous response. The server sent nothing,
   so one immediate resend is safe."
  [^Throwable t]
  (boolean (some (fn [e]
                   (str/includes? (str/lower-case (or (ex-message e) ""))
                                  "header parser received no bytes"))
                 (take-while some? (iterate ex-cause t)))))

(defn- with-http-client-heal
  "Run `(f client)` with the live shared client. Retry ONCE in two cases:

   - a dead-client error: rebuild the client, then retry.
   - a stale pooled connection that sent no response byte: retry at once with
     the same client. The pool already dropped that connection.

   A second failure goes to the caller, so the router still sees it. An
   interrupted thread never retries. Happy path is a single try/catch."
  [f]
  (try (f (current-http-client))
       (catch Throwable t
         (cond (dead-http-client-error? t)
               (do (trove/log!
                     {:level :warn
                      :id ::http-client-rebuilt
                      :data {:error (ex-message t)}
                      :msg
                      "shared HttpClient was dead (selector manager closed) — rebuilt + retried"})
                   (f (reset-shared-http-client!)))
               (and (stale-connection-error? t) (not (.isInterrupted (Thread/currentThread))))
               (do (trove/log! {:level :info
                                :id ::stale-connection-retried
                                :data {:error (ex-message t)}
                                :msg
                                "pooled connection closed before any response byte — resent once"})
                   (f (current-http-client)))
               :else (throw t)))))

(defn shutdown-http-client!
  "Closes the shared HTTP client's virtual-thread executor.
   Idempotent - safe to call multiple times. Call before JVM exit in
   scripts/tests to avoid hanging on non-daemon threads. Registered as
   a shutdown hook automatically; manual invocation is only needed when
   the JVM would otherwise not exit.

   After shutdown, subsequent HTTP calls will fail with
   RejectedExecutionException. Do not call during active request traffic."
  []
  (when (realized? shared-http-executor)
    (try (.shutdown ^java.util.concurrent.ExecutorService @shared-http-executor)
         (catch Exception e
           (trove/log! {:level :warn
                        :id ::http-executor-shutdown-failed
                        :data {:error (ex-message e)}
                        :msg "Failed to shutdown shared HTTP executor"}))))
  nil)

;; Register a JVM shutdown hook so the executor is always closed on normal exit.
;; Users don't need to call shutdown-http-client! manually in typical usage.
#_{:clj-kondo/ignore [:unused-private-var]}

(defonce ^:private http-shutdown-hook-registered?
  (do (.addShutdownHook (Runtime/getRuntime)
                        (Thread. ^Runnable shutdown-http-client! "svar-http-shutdown-hook"))
      true))

(defn- without-request
  "`e` without `:request` in its ex-data. The HTTP client puts the sent request, with
   its Authorization header, there, and an error must not carry a credential."
  ^Throwable [^Throwable e]
  (if (contains? (ex-data e) :request)
    (ex-info (ex-message e) (dissoc (ex-data e) :request) (ex-cause e))
    e))

(defn- http-post!
  "Makes an HTTP POST request with JSON body. Reuses the shared HttpClient.

   Returns an ENVELOPE map:
     {:parsed   <parsed JSON body or nil if parse failed>
                A provider response is MODEL-AUTHORED JSON, so its keys stay
                exactly the strings the wire delivered - svar interns nothing.
                A key like a/b, 1 :aa or one with a space is DATA, not an
                identifier: interning it would corrupt every render back out (JSON, a
                Python literal, a dict lookup), hand callers a second shape to
                check, and leak every model-invented key into the JVM keyword
                table for the life of the process. Requests are the mirror
                image: svar authors those, so they stay keyword maps.
      :raw-body <original response body string>
      :url      <request URL that was hit>
      :status   <HTTP status code, e.g. 200>}

   Exposing the envelope (instead of just the parsed body) lets downstream
   error sites include the raw response in ex-data - critical when a
   provider returns HTTP 200 with a shape we don't understand (reasoning
   only, partial JSON, undocumented fields) and vanilla `:message :content`
   extraction loses the evidence."
  [url body headers timeout-ms]
  (let [response
        (try (with-http-client-heal (fn [client]
                                      (http/post url
                                                 {:client client
                                                  :headers headers
                                                  :body (json/write-json-str body)
                                                  :timeout timeout-ms})))
             (catch Exception e
               (if (connection-error? e)
                 (throw (connection-error->ex-info e url))
                 (throw (without-request e)))))

        _
        (mark-connection-healthy! url)

        raw-body
        (:body response)

        parsed
        (try (json/read-json raw-body :key-fn identity) (catch Exception _ nil))]

    {:parsed parsed
     :raw-body raw-body
     :url url
     :headers (:headers response)
     :status (:status response)}))

(declare make-llm-headers)

(defn- http-get!
  "Makes an HTTP GET request.

   Reuses the shared HttpClient to avoid thread/resource leaks.

   Default header dispatcher mirrors chat: api-style + provider-id
   determine whether the call needs Anthropic OAuth headers
   (`anthropic-version`, `anthropic-beta`, `user-agent`, `x-app`),
   Anthropic API-key headers (`x-api-key`), or generic Bearer auth.
   Provider-supplied `:llm-headers` (e.g. Codex `chatgpt-account-id`)
   are merged on top.

   Throws an `ex-info` with `:type :svar/http-error` on non-2xx so
   callers can decide whether to fall back to a catalog default.

   The body is parsed with `:key-fn identity`: a response is DATA, and svar
   never interns provider-chosen key names. Callers read it with `get`."
  ([url api-key] (http-get! url api-key {}))
  ([url api-key
    {:keys [api-style provider-id llm-headers query-params]
     :or {api-style :openai-compatible-chat}}]
   (let [headers
         (cond-> (make-llm-headers api-style api-key provider-id)
           (seq llm-headers)
           (merge llm-headers))

         req-opts
         (cond-> {:headers headers :throw false}
           (seq query-params)
           (assoc :query-params query-params))

         response
         (with-http-client-heal (fn [client]
                                  (http/get url (assoc req-opts :client client))))

         _
         (mark-connection-healthy! url)

         status
         (:status response)

         raw-body
         (:body response)]

     (when-not (and (integer? status) (<= 200 status 299))
       (throw (ex-info (str "GET " url " failed: HTTP " status)
                       {:type :svar/http-error
                        :status status
                        :body raw-body
                        :url url
                        :provider-id provider-id
                        :api-style api-style})))
     (json/read-json raw-body :key-fn identity))))

;; =============================================================================
;; API-style dispatch (OpenAI vs Anthropic)
;; =============================================================================

(defn- anthropic-oauth-token?
  [token]
  (boolean (and (string? token) (str/includes? token "sk-ant-oat"))))

(def ^:private anthropic-oauth-identity
  "System identity injected before caller messages on Anthropic's subscription OAuth path."
  "You are Claude Code, Anthropic's official CLI for Claude.")

(def ^:private claude-cli-version
  "Version string sent as `claude-cli/<v>` in the OAuth-path user-agent,
   mirroring the officially-installed Claude Code CLI. Bump toward the
   current official CLI over time."
  "2.1.322")

(defn- anthropic-oauth-headers
  "Headers for a Claude subscription OAuth token (`sk-ant-oat-*`): the Claude
   Code identity the Anthropic API expects on the OAuth path — Bearer auth,
   the `claude-code-20250219` + `oauth-2025-04-20` betas, a `claude-cli/<v>`
   user-agent, and `x-app: cli`. Mirrors the official Claude Code CLI and the
   known-working pi `@earendil-works/pi-ai` OAuth client verbatim.

   We intentionally send NOTHING that self-labels the request as a third-party
   SDK. A prior revision added an `x-anthropic-billing-header` carrying
   `cc_entrypoint=sdk-cli` plus an `(external, sdk-cli)` user-agent suffix, on
   the theory that Anthropic routes subscription billing on a machine-parsed
   entrypoint label. That was verified FALSE against api.anthropic.com: a 2x2
   header probe returned HTTP 200 both with and without those headers, so the
   header is unrecognised — and `sdk-cli` only advertises us AS the very
   third-party path the `extra usage` gate targets. An `extra usage` 400 is an
   account-limit refusal: failure classification surfaces it immediately instead
   of retrying an unchanged rejected request."
  [api-key]
  {"Authorization" (str "Bearer " api-key)
   "anthropic-version" "2023-06-01"
   "Content-Type" "application/json"
   "accept" "application/json"
   "anthropic-dangerous-direct-browser-access" "true"
   "anthropic-beta" "claude-code-20250219,oauth-2025-04-20"
   "user-agent" (str "claude-cli/" claude-cli-version)
   "x-app" "cli"})

(defn- copilot-provider-id?
  "True for ANY GitHub Copilot provider id — the bare `:github-copilot` svar
   ships, plus split-by-wire variants a config may declare (Claude on
   `/v1/messages` alongside GPT on `/responses` and Gemini/Grok on
   `/chat/completions`, all sharing one Copilot token). Copilot's auth +
   required headers (Copilot-Integration-Id, Editor-Version, X-Initiator,
   Openai-Intent) are identical across seat tiers AND api-styles, so they must
   apply to every Copilot id on every wire — not just the bare
   `:github-copilot` on chat-completions."
  [provider-id]
  (boolean (and provider-id (str/starts-with? (name provider-id) "github-copilot"))))

(defn- make-llm-headers
  "Builds HTTP headers for the given API style.
   A nil API key adds no key header: the JDK refuses a nil header value with the
   bare message `value`, while the provider answers with its own words."
  ([api-style api-key] (make-llm-headers api-style api-key nil))
  ([api-style api-key provider-id]
   (case api-style
     :anthropic
     (cond (copilot-provider-id? provider-id) {"Authorization" (str "Bearer " api-key)
                                               "anthropic-version" "2023-06-01"
                                               "Content-Type" "application/json"}
           (anthropic-oauth-token? api-key) (anthropic-oauth-headers api-key)
           :else (cond-> {"anthropic-version" "2023-06-01" "Content-Type" "application/json"}
                   (some? api-key)
                   (assoc "x-api-key" api-key)))

     ;; Gemini authenticates with the API key in a dedicated header.
     :gemini
     (cond-> {"Content-Type" "application/json"}
       (some? api-key)
       (assoc "x-goog-api-key" api-key))

     ;; :openai-compatible-chat and everything else - Bearer token
     {"Authorization" (str "Bearer " api-key) "Content-Type" "application/json"})))

(defn- message-has-image?
  [message]
  (some (fn [block]
          (= "image_url" (:type block)))
        (when (sequential? (:content message)) (:content message))))

(defn- copilot-agent-initiated?
  [messages]
  ;; Copilot classifies a request with prior assistant/tool context as agent
  ;; initiated. Last-role-only is wrong for multi-turn agent loops where the
  ;; final prompt is still a user-role continuation/journal message.
  (boolean (some (fn [message]
                   (contains? #{"assistant" "tool"} (:role message)))
                 messages)))

(defn- copilot-static-headers [] (get-in router/KNOWN_PROVIDERS [:github-copilot :llm-headers]))

(defn- copilot-dynamic-headers
  [messages]
  (cond-> {"X-Initiator" (if (copilot-agent-initiated? messages) "agent" "user")
           "Openai-Intent" "conversation-edits"}
    (some message-has-image? messages)
    (assoc "Copilot-Vision-Request" "true")))

(defn- copilot-stream-required?
  [provider-id base-url]
  (and (copilot-provider-id? provider-id)
       (string? base-url)
       (boolean (re-find #"(?i)(proxy|api)\.(individual|business|enterprise)\.githubcopilot\.com"
                         base-url))))

(declare messages-have-1h-cache?)

(defn- append-anthropic-beta
  "Append `value` to the comma-separated `anthropic-beta` header on
   `headers`. No-op when the value is already present."
  [headers value]
  (if-let [existing (get headers "anthropic-beta")]
    (let [tokens (->> (str/split (str existing) #",\s*")
                      (remove str/blank?)
                      set)]
      (if (contains? tokens value)
        headers
        (assoc headers "anthropic-beta" (str/join "," (conj (vec (sort tokens)) value)))))
    (assoc headers "anthropic-beta" value)))

(defn- request-headers
  [api-style api-key provider-id messages llm-headers extra-body]
  (cond-> (make-llm-headers api-style api-key provider-id)
    (copilot-provider-id? provider-id)
    (merge (copilot-static-headers))

    (copilot-provider-id? provider-id)
    (merge (copilot-dynamic-headers messages))

    ;; Server-side refusal fallback (beta): when the caller asks Anthropic to
    ;; auto-retry a refused Fable 5 / Opus 5 request on a fallback model (by
    ;; putting `:fallbacks` in `:extra-body`, which rides into the request
    ;; body), the `server-side-fallback-2026-07-01` beta header MUST accompany
    ;; it or Anthropic ignores the `fallbacks` field. Anthropic-wire only; the
    ;; field is unsupported on Bedrock/Vertex/Foundry and the Batches API.
    (and (= api-style :anthropic) (contains? extra-body :fallbacks))
    (append-anthropic-beta "server-side-fallback-2026-07-01")

    ;; Auto-add the 1h-cache beta header when any block in this
    ;; request opts into the 1-hour cache tier. Without this header
    ;; Anthropic silently degrades `cache_control.ttl: "1h"` to the
    ;; 5-minute tier; cache writes still succeed but expire much
    ;; sooner than the caller asked for. Live wire-body inspection
    ;; (svar 0.5.10) confirmed the gap. Bug S6 in vis PLAN.md.
    (and (= api-style :anthropic) (messages-have-1h-cache? messages))
    (append-anthropic-beta "extended-cache-ttl-2025-04-11")

    ;; Caller headers win. Lets apps force Copilot X-Initiator through
    ;; :llm-headers when auto inference is wrong for internal calls.
    :always
    (merge llm-headers)))

(defn- host-root
  "Return scheme://authority, without a provider-specific API path."
  [base-url]
  (try (let [u (URI. base-url)]
         (str (.getScheme u) "://" (.getAuthority u)))
       (catch Exception _ base-url)))

(defn- provider-api-base
  "Copilot serves OpenAI wires at host root and Anthropic under /v1."
  [base-url provider-id api-style]
  (if (and base-url (copilot-provider-id? provider-id))
    (str (host-root base-url) (when (= :anthropic api-style) "/v1"))
    base-url))

(defn- make-chat-url
  "Builds the chat endpoint URL for the given API style.
   Returns nil when base-url is nil (provider not configured)."
  [base-url api-style]
  (when base-url
    (case api-style
      :anthropic
      (if (str/ends-with? base-url "/messages") base-url (str base-url "/messages"))

      ;; Responses transport builds its final endpoint from base-url +
      ;; :responses-path later; keep the provider root unchanged here.
      :openai-compatible-responses
      base-url

      ;; Gemini builds `{base}/models/{model}:generateContent` in
      ;; `gemini-completion` (needs the model + stream flag); root unchanged.
      :gemini
      base-url

      ;; Cloud Code builds `{base}/v1internal:generateContent` in
      ;; `cloud-code-completion`; root unchanged.
      :cloud-code
      base-url

      ;; :openai-compatible-chat default
      (if (str/ends-with? base-url "/chat/completions")
        base-url
        (str base-url "/chat/completions")))))

(def ^:private ^:const ANTHROPIC_THINKING_OUTPUT_RESERVE
  "Tokens reserved for the visible response above Anthropic's thinking budget.
   Anthropic's API rejects requests where `max_tokens <= thinking.budget_tokens`
   because max_tokens counts thinking + output as one pool. We keep a small
   margin so the model can always produce at least a short visible answer
   even when the caller forgets to raise max_tokens for deep thinking."
  1024)

(defn- clamp-anthropic-thinking-max-tokens
  "When `:thinking` is enabled, ensures `max_tokens` leaves room for a visible
   response on top of the thinking budget. Silent-but-logged upgrade; keeps
   thinking enabled rather than failing the request.

   Does nothing when thinking is absent or already sized correctly."
  [body]
  (let [thinking
        (:thinking body)

        enabled?
        (and (map? thinking) (= "enabled" (:type thinking)))

        budget
        (long (if enabled? (or (:budget_tokens thinking) 0) 0))

        current-max
        (long (or (:max_tokens body) 0))

        required-min
        (+ budget (long ANTHROPIC_THINKING_OUTPUT_RESERVE))]

    (if (and enabled? (pos? budget) (< current-max required-min))
      (do (trove/log!
            {:level :warn
             :id ::thinking-max-tokens-clamp
             :data {:budget-tokens budget :requested-max current-max :clamped-max required-min}
             :msg (str "Clamping :max_tokens to "
                       required-min
                       " (budget_tokens="
                       budget
                       " + "
                       ANTHROPIC_THINKING_OUTPUT_RESERVE
                       " response reserve). Anthropic API requires max_tokens > budget_tokens.")})
          (assoc body :max_tokens required-min))
      body)))

;; =============================================================================
;; Cache Control + Multi-block Content
;; =============================================================================
;;
;; Schema placement (see `ask!*`): the full schema body is inlined into the
;; system message (head, cache-friendly) and a short tail pointer is
;; appended to the last user message (recency-friendly). Tail pointer sits
;; past the cache breakpoint so it is billed but never cached.
;;
;; Prompt caching marker: any content block carrying `:svar/cache true` is
;; emitted with `cache_control: {type: "ephemeral"}` on the `:anthropic`
;; api-style. Optional `:svar/cache-ttl :1h` selects Anthropic's 1-hour
;; tier (requires `extended-cache-ttl-2025-04-11` beta header on the
;; provider; without it the tier is silently ignored server-side and
;; behaves as 5min).
;;
;; On older non-Anthropic styles (OpenAI, Z.ai, gateway-style proxies) the
;; marker is stripped from the wire body. OpenAI's implicit caching still
;; kicks in for stable ≥1024-token prefixes - no client signal required.
;; GPT-5.6 Responses is different: it matches exact eligible breakpoints and
;; does not fall back to an older unmarked prefix. Its body builder translates
;; markers to `prompt_cache_breakpoint` and adds the previous input boundary,
;; allowing an append-only conversation to read the prefix written by its
;; preceding request.
;;
;; Up to 4 cache breakpoints per Anthropic call. A `cache_control` on a
;; block caches everything in the request UP TO and INCLUDING that
;; block, so order your stable prefix accordingly: caller-system →
;; spec-prompt → (breakpoint) → dynamic user/assistant turns.

(defn- text-block?
  "True for an Anthropic-style text block: `{:type \"text\" :text str ...}`."
  [m]
  (and (map? m) (= "text" (:type m)) (string? (:text m))))

(defn- normalize-content
  "Coerces message :content into a vec of canonical content blocks.
   Also accepts JSON-restored canonical thinking maps with string keys."
  [content]
  (cond (nil? content) []
        (string? content) [{:type "text" :text content}]
        (map? content) (normalize-content [content])
        (vector? content)
        (mapv (fn [block]
                (cond (string? block) {:type "text" :text block}
                      (and (map? block) (string? (:type block))) block
                      (and (map? block) (= "thinking" (get block "type")))
                      (cond-> {:type "thinking"
                               :thinking (get block "thinking")
                               :thinking-signature (get block "thinking_signature")}
                        (contains? block "is_redacted")
                        (assoc :redacted? (get block "is_redacted")))
                      :else (throw (ex-info "Content block must be a string or {:type \"...\" ...}"
                                            {:type :svar.core/invalid-content-block :got block}))))
              content)
        :else (throw (ex-info "Unsupported :content shape"
                              {:type :svar.core/invalid-content :got (type content)}))))

(defn- cache-control-for
  "Returns Anthropic `cache_control` map for a `:svar/cache true` block,
   or nil. Honors `:svar/cache-ttl :1h` for the 1-hour tier."
  [block]
  (when (:svar/cache block)
    (let [ttl (:svar/cache-ttl block)]
      (case ttl
        nil
        {:type "ephemeral"}

        :5min
        {:type "ephemeral"}

        :1h
        {:type "ephemeral" :ttl "1h"}

        (throw (ex-info "Unknown :svar/cache-ttl. Expected :5min or :1h."
                        {:type :svar.core/invalid-cache-ttl :got ttl}))))))

(defn- strip-svar-keys
  "Drop svar-internal `:svar/*` markers from a content block - used for
   wire formats that don't speak our markers (OpenAI etc)."
  [block]
  (into {}
        (remove (fn [[k _]]
                  (and (keyword? k) (= "svar" (namespace k)))))
        block))

;; ====================================================================
;; Caller-opt → wire-body chokepoint (Phase 0 / svar 0.6.0).
;;
;; `apply-llm-opts` runs once per call from both `ask!*` and `ask-code!*`
;; (the only two direct LLM call paths). Wrapper helpers (`abstract!*` /
;; `eval!*` / `refine!*` / `sample!*`) delegate to `ask!*` so they
;; inherit the same transformations through the existing
;; `llm-passthrough` merge.
;;
;; Effects — every one is silently a no-op on api-styles that don't care:
;;   - `:role :system` (keyword) normalises to `"system"` (string).
;;   - Top-level `:system` opt becomes a leading `{:role "system"}`
;;     message ahead of any caller-supplied system messages.
;;   - When no block already carries `:svar/cache true`, auto-tag the
;;     LAST block of the LAST system message so Anthropic gets exactly
;;     one cache breakpoint without caller boilerplate. (`anthropic-block`
;;     emits the `cache_control` marker; OpenAI / Z.ai / Gemini bodies
;;     strip the `:svar/*` keys via `strip-svar-keys`.)
;;   - `:cache-key` opt lifts to `:extra-body {:prompt_cache_key key}`
;;     for `:openai-compatible-chat` / `:openai-compatible-responses`
;;     api-styles. Boosts OpenAI's hash-of-first-256-tokens cache
;;     routing stickiness (per OpenAI docs: 60% → 87% hit-rate).
(defn- normalize-role
  "Turn `:role :system` (keyword) into `:role \"system\"` (string) so
   downstream filters that string-compare match either input. Idempotent."
  [msg]
  (if (keyword? (:role msg)) (update msg :role name) msg))

(defn- merge-top-level-system
  "Prepend the top-level `:system` opt (string OR vec-of-content-blocks)
   as the FIRST `:role \"system\"` message. Caller-supplied role-system
   messages append after. Returns the (possibly augmented) messages vec."
  [messages system-arg]
  (if (or (nil? system-arg)
          (and (string? system-arg) (str/blank? system-arg))
          (and (sequential? system-arg) (empty? system-arg)))
    messages
    (vec (cons {:role "system" :content system-arg} messages))))

(defn- content-has-marker? [content] (when (sequential? content) (some :svar/cache content)))

(defn- any-block-marker?
  "True when any content block in `messages` carries `:svar/cache true`.
   Used to skip auto-cache when the caller did manual placement —
   anthropic's 4-breakpoint budget shouldn't burn two slots on the
   same position."
  [messages]
  (boolean (some #(content-has-marker? (:content %)) messages)))

(defn- last-system-index
  "Return the index of the LAST `:role \"system\"` message in the vec,
   or nil if no system message is present."
  [messages]
  (->> messages
       (map-indexed vector)
       (filter (fn [[_ m]]
                 (= "system"
                    (some-> (:role m)
                            name))))
       last
       first))

(defn- auto-cache-last-system-block
  "Tag the LAST content block of the LAST system message with
   `:svar/cache true`. No-op when no system message exists OR when any
   block already carries the marker (manual placement wins).

   This implements the auto-cache default: callers get the Anthropic
   cache hit for free. `anthropic-block` translates the marker to the
   wire `cache_control` field; other api-styles strip it via
   `strip-svar-keys`."
  [messages]
  (if (any-block-marker? messages)
    messages
    (if-let [idx (last-system-index messages)]
      (let [sys-msg (nth messages idx)
            blocks (vec (normalize-content (:content sys-msg)))
            n (count blocks)]

        (if (zero? n)
          messages
          (assoc messages
            idx (assoc sys-msg :content (update blocks (dec n) assoc :svar/cache true)))))
      messages)))

;; Rolling prompt-cache placement. Anthropic allows four breakpoints per call: one
;; on the system prefix that sessions share, three on the trailing transcript. The
;; trailing anchors move with recency and keep the previous request's write anchor.
(def ^:private PROMPT_CACHE_TRANSCRIPT_ANCHORS
  "Trailing transcript messages that carry a breakpoint. The shared system
   prefix takes the fourth slot of Anthropic's limit."
  3)

(def ^:private UNCACHEABLE_BLOCK_TYPES
  "Content-block types that refuse a `cache_control` marker: preserved thinking is
   signed reasoning, not a cache anchor."
  #{"thinking" "redacted_thinking"})

(defn prompt-cache-placement
  "Static descriptor of the rolling placement for `provider-id`. Pass it as
   `:prompt-cache-policy` to `prompt-cache-context`, so the cache-context id changes
   when the placement or the provider's prompt-cache policy changes."
  [provider-id]
  (let [{:keys [strategy ttl]} (router/provider-prompt-cache provider-id)]
    {:version 2
     :strategy strategy
     :system-anchor :last-shared-system
     :transcript-anchors PROMPT_CACHE_TRANSCRIPT_ANCHORS
     :ttl ttl}))

(defn prompt-cache-breakpoint-indexes
  "Ordered indexes of the messages that `place-prompt-cache-breakpoints` marks: the
   last system message that is not session-scoped, then the last three messages after
   the last system message. `:session-scoped?` is a predicate on one message. It marks
   system text that names one session, so no other session can reuse that prefix."
  ([messages] (prompt-cache-breakpoint-indexes messages {}))
  ([messages {:keys [session-scoped?]}]
   (let [messages
         (vec messages)

         n
         (count messages)

         system-indexes
         (keep-indexed (fn [i message]
                         (when (= "system"
                                  (some-> (:role message)
                                          name))
                           i))
                       messages)

         last-system
         (last system-indexes)

         system-anchor
         (last (cond->> system-indexes
                 session-scoped?
                 (remove #(session-scoped? (nth messages %)))))

         transcript-from
         (max (long (if last-system (inc (long last-system)) 0))
              (- (long n) (long PROMPT_CACHE_TRANSCRIPT_ANCHORS)))]

     (vec (cond->> (range transcript-from n)
            system-anchor
            (cons system-anchor))))))

(defn- cacheable-block-index
  "Index of the LAST block of `content` that may carry a breakpoint, or nil when
   every block refuses one."
  [content]
  (last (keep-indexed (fn [i blk]
                        (when-not (and (map? blk) (contains? UNCACHEABLE_BLOCK_TYPES (:type blk)))
                          i))
                      content)))

(defn- tag-message-cached
  "Mark the last cacheable content block of message `m` with `:svar/cache true` and,
   when `ttl` is `:1h`, `:svar/cache-ttl :1h`. Coerces a string `:content` into a text
   block first. Leaves other shapes, and a message with no cacheable block, unchanged."
  [m ttl]
  (let [mark
        (fn [blk]
          (cond-> (assoc blk :svar/cache true)
            (= :1h ttl)
            (assoc :svar/cache-ttl :1h)))

        content
        (:content m)]

    (cond (string? content) (assoc m :content [(mark {:type "text" :text content})])
          (and (vector? content) (seq content))
          (if-let [i (cacheable-block-index content)]
            (let [blk (nth content i)
                  blk (if (map? blk) (mark blk) (mark {:type "text" :text (str blk)}))]

              (assoc m :content (assoc content i blk)))
            m)
          :else m)))

(defn place-prompt-cache-breakpoints
  "Mark the rolling prompt-cache breakpoints of `messages` for `provider-id`, on the
   tier of its `provider-prompt-cache` policy. The marks disable the automatic system
   marker. Anchors collapse instead of overlapping, so a call with only system
   messages marks one. `opts` takes `:session-scoped?`, as in
   `prompt-cache-breakpoint-indexes`."
  ([messages provider-id] (place-prompt-cache-breakpoints messages provider-id {}))
  ([messages provider-id opts]
   (let [ttl (:ttl (router/provider-prompt-cache provider-id))]
     (reduce (fn [ms i]
               (update ms i tag-message-cached ttl))
             (vec messages)
             (prompt-cache-breakpoint-indexes messages opts)))))

(defn- message-text
  "Concatenated text of ONE message's content. Handles both the plain-string
   and the block-vector shapes; returns nil when the message carries no text
   (pure image / tool-result blocks)."
  [m]
  (let [c (:content m)]
    (-> (cond (string? c) c
              (sequential? c) (str/join "\n" (keep :text c))
              :else nil)
        not-empty)))

(defn- sha1-hex
  "Lowercase hex SHA-1 of `s`, truncated to the first `n` BYTES of the digest
   (2n hex chars). Only the first 4096 chars of `s` are hashed — that is
   plenty, since OpenAI's own routing hash consumes roughly the first 256
   tokens of the prompt. Stable across processes; idempotent for identical
   content."
  [^String s ^long n]
  (let [bytes
        (.getBytes ^String (subs s 0 (min 4096 (count s))) "UTF-8")

        md
        (doto (java.security.MessageDigest/getInstance "SHA-1") (.update bytes))

        digest
        (.digest md)]

    (apply str (take n (map #(format "%02x" (bit-and (long %) 0xff)) (vec digest))))))

(defn- stable-auto-cache-key
  "Deterministic fallback `:cache-key` for callers that did not pass one.

   Identifies the CONVERSATION, not just the system prompt:

     svar-auto-<sha1(system text):16B>-<sha1(first non-system message):8B>

   Both halves matter.

   - The SYSTEM half keeps every call of one agent on one routing bucket, so
     the shared prefix actually hits the server-side prefix cache. It also
     makes Codex surface `cached_tokens`, which it otherwise reports as 0 even
     when the cache fires server-side.

   - The HEAD half (first non-system message — the conversation's opening user
     turn, which never changes as the conversation grows) is what stops every
     concurrent session that shares a system prompt from COLLIDING on one key.
     A single key is a single bucket with a per-key request ceiling: aggregate
     traffic on it overflows onto cold replicas and the sessions evict each
     other's prefixes, which is exactly the pathology this key shape exists to
     avoid. Distinct conversations now get distinct keys; the same conversation
     keeps ONE key for its whole life, because appending turns never touches
     the head.

   Returns nil when there is no system content — nothing stable to anchor on,
   so keep provider auto-routing.

   Caveat: a caller that COMPACTS its history away (dropping the opening turn)
   rotates the key. Pass an explicit `:cache-key` — a session id — when the
   conversation identity must survive trimming; `vis` does exactly that."
  [messages]
  (let [sys-text
        (->> messages
             (filter #(= "system"
                         (some-> (:role %)
                                 name)))
             (keep message-text)
             (str/join "\n")
             not-empty)

        head-text
        (->> messages
             (remove #(= "system"
                         (some-> (:role %)
                                 name)))
             (some message-text))]

    (when sys-text
      (str "svar-auto-" (sha1-hex sys-text 16) (when head-text (str "-" (sha1-hex head-text 8)))))))

(defn- openai-style?
  [api-style]
  (or (= api-style :openai-compatible-chat) (= api-style :openai-compatible-responses)))

(defn- apply-cache-key-opt
  "Forward the caller's `:cache-key` opt onto `:extra-body` as
   `:prompt_cache_key`. When the caller did NOT pass `:cache-key`
   AND the api-style is OpenAI / Responses / Z.ai (openai-compatible-*),
   AUTO-GENERATE a stable PER-CONVERSATION key (`stable-auto-cache-key`).
   Codex specifically refuses to surface `cached_tokens` in
   `response.completed` unless `prompt_cache_key` is on the wire, so
   the auto-key turns Codex cache hits from invisible (latency-only
   evidence) into reported (canonical-shape `:cached` field non-zero).

   The Anthropic body builder strips `:prompt_cache_key` before wire
   send (Anthropic 400s on unknown fields), so it's safe to set the
   field unconditionally regardless of api-style — the downstream
   builder decides keep-or-drop. Net effect: every Anthropic call
   silently ignores the field, every OpenAI / Codex / Z.ai call gets
   sticky routing + cache visibility for free."
  [messages opts]
  (let [k (or (:cache-key opts)
              ;; Only auto-generate for openai-style. Anthropic doesn't
              ;; need it (caching is marker-based) and the field is
              ;; stripped from the wire anyway, so spending a hash on a
              ;; doomed value is wasted work.
              (when (openai-style? (:api-style opts)) (stable-auto-cache-key messages)))]
    (cond-> opts
      k
      (update :extra-body
              (fn [eb]
                (assoc (or eb {}) :prompt_cache_key k))))))

(defn- prepare-llm-opts
  "Pure wire-affecting transformation shared by calls and cache preflight."
  [messages opts]
  (let [msgs0
        (-> messages
            vec
            (->> (mapv normalize-role))
            (merge-top-level-system (:system opts)))

        msgs
        (auto-cache-last-system-block msgs0)]

    [msgs0 msgs (apply-cache-key-opt msgs opts)]))

(defn apply-llm-opts
  "Single chokepoint where caller opts that affect the WIRE BODY get
   applied to the messages vec + opts map. Called once per direct LLM
   call (`ask!*` and `ask-code!*`); wrappers inherit by virtue of
   passing opts through `ask!*`.

   Returns `[messages opts]`.

   Telemere `::cache-decision` debug log fires once per call with the
   final cache-related decisions (`:api-style`, `:final-cache-key`,
   `:auto-key?`, `:auto-cache-marker-added?`). Trace surface for
   cache-bisection debugging — read the log handler output instead
   of adding ad-hoc prints."
  [messages opts]
  (let [[msgs0 msgs opts'] (prepare-llm-opts messages opts)]
    (trove/log! {:level :debug
                 :id ::cache-decision
                 :data {:api-style (:api-style opts')
                        :explicit-cache-key (:cache-key opts)
                        :final-cache-key (get-in opts' [:extra-body :prompt_cache_key])
                        :auto-key? (and (nil? (:cache-key opts))
                                        (some? (get-in opts' [:extra-body :prompt_cache_key])))
                        :auto-cache-marker-added? (not= msgs0 msgs)
                        :system-msg-count (count (filter #(= "system"
                                                             (some-> (:role %)
                                                                     name))
                                                         msgs))}})
    [msgs opts']))

(defn- log-cache-outcome!
  "Telemere `::cache-outcome` debug log, fired ONCE per COMPLETED call with the
   cache efficiency the provider actually DELIVERED. Counterpart of
   `::cache-decision`, which only records what svar ASKED for.

   Without an outcome log a degraded server-side prefix cache — a stale
   replica, an overflowing key, a key that silently rotated — is invisible in
   svar's own logs and can only be reconstructed afterwards by mining a
   downstream usage database. `:cache-hit-ratio` (cache-read / input-tokens)
   and `:uncached-tokens` (what was re-prefilled and billed at the full input
   rate) are the two numbers that make the regression obvious in place.

   Returns the logged data map, or nil when the provider reported no usage or
   a zero input count (nothing to say)."
  [{:keys [api-style model provider-id cache-key api-usage duration-ms]}]
  (let [input
        (long (or (:input-tokens api-usage) 0))

        cached
        (long (or (get-in api-usage [:input-tokens-details :cache-read]) 0))

        write
        (long (or (get-in api-usage [:input-tokens-details :cache-write]) 0))]

    (when (pos? input)
      (let [data {:api-style api-style
                  :model model
                  :provider-id provider-id
                  :cache-key cache-key
                  :input-tokens input
                  :cached-tokens cached
                  :cache-write-tokens write
                  :uncached-tokens (- input cached)
                  :cache-hit-ratio (/ (Math/round (* 1000.0 (/ (double cached) input))) 1000.0)
                  :duration-ms duration-ms}]
        (trove/log! {:level :debug :id ::cache-outcome :data data})
        data))))

(defn- messages-have-1h-cache?
  "True when any content block in `messages` is tagged for the 1-hour
   cache TTL tier. Used to auto-append the `extended-cache-ttl-2025-04-11`
   beta header on Anthropic so the API actually honors the `ttl: \"1h\"`
   field instead of silently degrading to 5min."
  [messages]
  (boolean (some (fn [m]
                   (let [content (:content m)]
                     (cond (sequential? content) (some #(= :1h (:svar/cache-ttl %)) content)
                           :else false)))
                 messages)))

(defn- image-url-block->anthropic
  "Translate one canonical `image_url` block → Anthropic native `image`
   block. Canonical multimodal content (built by `user` + `image`) carries
   OpenAI-shaped `{:type \"image_url\" :image_url {:url ...}}` blocks; the
   Anthropic Messages API rejects that type, expecting
   `{:type \"image\" :source ...}` with a `base64` or `url` source.
   Data URIs are unpacked into the base64 source; plain http(s) URLs ride
   the url source."
  [block]
  (let [url (get-in block [:image_url :url] "")]
    (if-let [[_ media-type data] (re-matches #"(?s)data:([^;,]+);base64,(.*)" url)]
      {:type "image" :source {:type "base64" :media_type media-type :data data}}
      {:type "image" :source {:type "url" :url url}})))

(defn- anthropic-block
  "Translate one canonical block → Anthropic wire shape, attaching
   `cache_control` when the block was tagged `:svar/cache true`.
   Canonical `image_url` blocks become native `image` blocks — Anthropic
   400s on the OpenAI-shaped type."
  [block]
  (let [cc
        (cache-control-for block)

        clean
        (strip-svar-keys block)

        clean
        (if (= "image_url" (:type clean)) (image-url-block->anthropic clean) clean)]

    (cond-> clean
      cc
      (assoc :cache_control cc))))

(defn- openai-content
  "Walks canonical blocks → OpenAI wire content. Cache markers are
   stripped; OpenAI's implicit caching benefits from a stable prefix
   without any client signal."
  [blocks]
  (let [wire (mapv strip-svar-keys blocks)]
    (cond (zero? (count wire)) ""
          (and (= 1 (count wire)) (text-block? (first wire))) (-> wire
                                                                  first
                                                                  :text)
          :else wire)))

(def ^:private MAX_HTTP_ERROR_BODY_CHARS
  "Cap on raw upstream response body chars carried in `:svar.core/http-error`
   ex-data. Tradeoff: large enough that Anthropic / OpenAI / z.ai full JSON
   error envelopes survive intact (their longest `error.message` strings stay
   well below 4 KB), small enough that nothing pathological (entire failed
   stream body, retry-attempt logs, etc.) gets pinned on the exception and
   echoed by every downstream telemetry sink. 8 KiB matches Anthropic's own
   max-error-body documented limit."
  8192)

(defn- http-error-message
  "Construct a non-nil, human-readable message for an `:svar.core/http-error`
   ex-info from the original exception. Falls back through several signals
   so the downstream `(ex-message …)` is never nil:

     1. `(ex-message e)` when set
     2. `(.getMessage (ex-cause e))` when set
     3. summary built from ex-data `:status` / `:url` (e.g. `HTTP 503 at
        https://api.anthropic.com/v1/messages`)
     4. exception class name (e.g. `java.net.http.HttpTimeoutException`)
     5. literal fallback `\"HTTP request failed\"`

   Pre-fix: babashka's HttpClient occasionally surfaces low-level
   `IOException` / `HttpTimeoutException` with nil message, and svar
   blindly piped that into `anomaly/fault!`, producing the
   user-hostile `ExceptionInfo: null` trace (Vis conv c8dc39b1: model
   saw `:com.blockether.anomaly.core/message nil` and could not even
   pattern-match on the failure to retry intelligently)."
  [^Throwable e]
  (let [direct
        (some-> (ex-message e)
                (#(when-not (str/blank? %) %)))

        cause
        (some-> (ex-cause e)
                ex-message
                (#(when-not (str/blank? %) %)))

        data
        (ex-data e)

        status
        (:status data)

        url
        (:url data)

        klass
        (-> e
            class
            .getName)

        from-data
        (cond (and status url) (str "HTTP " status " at " url)
              status (str "HTTP " status)
              url (str "request to " url " failed")
              :else nil)]

    (or direct cause from-data klass "HTTP request failed")))

(defn- http-error-data
  "ex-data of a failed HTTP call without `:body` and `:request`. The HTTP client puts
   the sent request, with its Authorization header, in `:request`."
  [ex-data-map]
  (dissoc ex-data-map :body :request))

(defn- truncate-error-body
  "Returns a short string suitable for `:body` / `:body-snippet` on
   `:svar.core/http-error` ex-data. Stringifies non-string bodies
   (`InputStream` callers should already have slurped). Returns nil for
   nil / blank input so `cond->` callers can skip the assoc cleanly.

   Truncates to `MAX_HTTP_ERROR_BODY_CHARS` and appends a `...<+N more>`
   suffix so downstream renderers (Vis chat error bubble) can show the
   first ~8 KB of an upstream provider error envelope verbatim - that
   first slice is where Anthropic's `error.message` (e.g. `Invalid
   signature in thinking block`) and `request_id` always live.

   Pre-fix Vis only saw `Exceptional status code: 400` because callers
   above us `(dissoc ex-data-map :body)`'d the only place this content
   lived. Surfacing the snippet from svar means every consumer (Vis
   loop logger, Vis chat renderer, third-party callers, tests) gets
   the same truthful payload without each one re-implementing the
   trove WARN-log scrape."
  [body]
  (cond (nil? body) nil
        (and (string? body) (str/blank? body)) nil
        (string? body)
        (let [n
              (count body)

              cap
              (long MAX_HTTP_ERROR_BODY_CHARS)]

          (if (<= n cap) body (str (subs body 0 cap) "...<+" (- n cap) " more chars>")))
        :else (recur (str body))))

(defn- canonical-thinking-block?
  "Recognizes preserved thinking in canonical content. `normalize-content`
   converts the JSON-keyed thinking blocks of persisted history first."
  [block]
  (and (map? block) (= "thinking" (:type block))))

(defn- fallback-block?
  "True for the `fallback` block that marks an Anthropic server-side fallback handoff."
  [block]
  (and (map? block) (= "fallback" (:type block))))

(defn- canonical-thinking->anthropic-block
  "Translates canonical thinking to Anthropic wire shape."
  [block]
  (let [thinking
        (:thinking block)

        thinking-signature
        (:thinking-signature block)

        redacted?
        (:redacted? block)]

    (cond redacted? (-> block
                        (dissoc :thinking :thinking-signature :redacted?)
                        (assoc :type "redacted_thinking"
                               :data thinking-signature))
          (and (string? thinking-signature) (not (str/blank? thinking-signature)))
          (-> block
              (dissoc :thinking-signature :redacted?)
              (assoc :thinking (or thinking "")
                     :signature thinking-signature))
          :else {:type "text" :text (or thinking "")})))

(defn- demote-interior-thinking-blocks
  "Anthropic's contract: in any assistant message, all `thinking` /
   `redacted_thinking` blocks must appear BEFORE any `text` /
   `tool_use` / `tool_result` block. Interior thinking blocks (after
   a non-thinking block) are only legal under the
   `interleaved-thinking-2025-05-14` beta and only when anchored by a
   `tool_use` - never after plain text.

   Claude Code's `claude-code-20250219` beta sometimes streams a
   trailing thinking block after a text block in a SINGLE response.
   Anthropic accepts that on output, but its signature validator
   rejects it on REPLAY with `messages.X.content.Y: Invalid signature
   in thinking block` 400 (Vis conversation 6f5f7dbb). Whatever
   Anthropic's reasoning, the contract on the documented wire is
   leading-thinking-only.

   Strategy: keep every leading thinking block (with its HMAC
   signature) verbatim; once we hit the first non-thinking canonical
   block, demote any further thinking block to a plain text block -
   the model still sees its own prior reasoning, just as visible text
   instead of a signed block. This is the same fallback
   `canonical-thinking->anthropic-block` already does for
   missing-signature thinking, applied here for a different reason.

   z.ai / OpenAI Responses are NOT routed through this fn - z.ai's
   contract requires the run stay contiguous and verbatim, never
   reordered or demoted (see `preserved-thinking-replay-messages` in
   Vis loop.clj). This is Anthropic-only."
  [blocks]
  (let [{:keys [out _]}
        (reduce (fn [{:keys [out seen-non-thinking?]} b]
                  (cond ;; The fallback model's own thinking leads its part
                        ;; of the content: keep it signed.
                    (fallback-block? b) {:out (conj out b) :seen-non-thinking? false}
                    (not (canonical-thinking-block? b)) {:out (conj out b) :seen-non-thinking? true}
                    seen-non-thinking?
                    ;; Interior thinking - demote to text. Drops the
                    ;; signature on purpose; Anthropic would reject it
                    ;; anyway and the visible text round-trips fine.
                    {:out (conj out {:type "text" :text (or (:thinking b) "")})
                     :seen-non-thinking? true}
                    :else {:out (conj out b) :seen-non-thinking? false}))
                {:out [] :seen-non-thinking? false}
                blocks)]
    out))

(defn- anthropic-message-content
  "Builds the wire content for one message under `:anthropic` api-style.
   Walks each canonical content block: `{:type \"thinking\"}` blocks go
   through `canonical-thinking->anthropic-block` (signature/redacted
   rendered natively), everything else passes through `anthropic-block`
   unchanged. Force the array form whenever a thinking block is present
   - the single-text-collapse path would drop the signed blocks.

   Before serialization, `demote-interior-thinking-blocks` rewrites
   any `thinking` block that appears AFTER a non-thinking block as a
   plain text block. See that fn's docstring for the full rationale
   (Anthropic 400 `Invalid signature in thinking block` on replay)."
  [{:keys [content]}]
  (let [blocks
        (-> content
            normalize-content
            demote-interior-thinking-blocks)

        has-thinking?
        (some canonical-thinking-block? blocks)

        wire
        (into []
              ;; Drop empty text blocks at the point of
              ;; production. The demote / missing-signature
              ;; fallbacks (`demote-interior-thinking-blocks`,
              ;; `canonical-thinking->anthropic-block` :else)
              ;; emit `{:type "text" :text ""}` when a thinking
              ;; block carried no text, and Anthropic 400s on ANY
              ;; empty text block (`messages: text content blocks
              ;; must be non-empty`) — replaying such an assistant
              ;; message rejected the whole next request (Vis
              ;; session ac065988). Non-text blocks (thinking,
              ;; image, tool_use) always pass through.
              (keep (fn [b]
                      (let [w (if (canonical-thinking-block? b)
                                (canonical-thinking->anthropic-block b)
                                (anthropic-block b))]
                        (when-not (and (text-block? w) (str/blank? (:text w))) w))))
              blocks)]

    (if (or has-thinking?
            (not= 1 (count wire))
            (not (text-block? (first wire)))
            (seq (dissoc (first wire) :type :text)))
      wire
      (-> wire
          first
          :text))))

;; ---------------------------------------------------------------------------
;; Native tool calling — canonical tool defs shaped per wire
;; ---------------------------------------------------------------------------
;;
;; Caller passes canonical tool defs `{:name :description :schema <json-schema>}` plus
;; a canonical tool-choice. They ride in `extra-body` under `:svar/tools` /
;; `:svar/tool-choice` (the universal passthrough that already reaches every
;; request-body builder), mirroring the `:svar/cache` marker convention. Each
;; builder strips the svar keys, shapes the tools for its wire, and assocs the
;; native `:tools` / `:tool_choice` body fields. Svar does not support strict
;; tool sampling, so any `strict` field is removed before wire shaping.

(def ^:private EMPTY_TOOL_SCHEMA {:type "object" :properties {}})

(defn- strip-schema-fields
  "Recursively remove `fields` (lower-cased key names) from a JSON-Schema value."
  [x fields]
  (cond (map? x) (reduce-kv (fn [m k v]
                              (if (contains? fields
                                             (str/lower-case (if (keyword? k) (name k) (str k))))
                                m
                                (assoc m k (strip-schema-fields v fields))))
                            (empty x)
                            x)
        (sequential? x) (mapv #(strip-schema-fields % fields) x)
        :else x))

(defn- tool-def->wire
  "Shape one canonical tool def `{:name :description :schema}` for `api-style`.

   Svar does not support provider strict-tool sampling. Any case-insensitive
   `strict` key in the canonical schema is removed, and a tool-level `:strict`
   option is ignored, so the field can never reach a provider wire."
  [api-style {:keys [name description schema]}]
  (let [schema (strip-schema-fields (or schema EMPTY_TOOL_SCHEMA) #{"strict"})]
    (case api-style
      :anthropic
      (cond-> {:name name :input_schema schema}
        description
        (assoc :description description))

      :openai-compatible-responses
      (cond-> {:type "function" :name name :parameters schema}
        description
        (assoc :description description))

      {:type "function"
       :function (cond-> {:name name :parameters schema}
                   description
                   (assoc :description description))})))

(defn- tools->wire [api-style tools] (mapv #(tool-def->wire api-style %) tools))

(def ^:private tool-schema-path-pattern
  "Provider path to the offending tool field, in either wire spelling: dotted
   (`tools.11.custom.input_schema` — LiteLLM/Bedrock) or bracketed
   (`tools[0].parameters` — the OpenAI/Codex `param` on a rejected schema)."
  #"(?i)tools(?:\.(\d+)|\[(\d+)\])(?:\.(?:custom|function))?\.(input_schema|parameters|strict|additionalProperties)")

(defn- droppable-tool-field "Return the provider-reported tool field." [field _text _tool] field)

(defn- enrich-tool-schema-rejection
  "Attach the canonical tool name to a provider schema error that only names
   the request-array index, e.g. `tools.11.custom.input_schema`."
  [^Exception e tools]
  (let [text (str (or (:body (ex-data e)) "") "\n" (or (ex-message e) ""))]
    (if-let [[path dotted bracketed field] (re-find tool-schema-path-pattern text)]
      (let [index (parse-long (or dotted bracketed))
            tool (when index (nth (vec tools) index nil))]

        (if tool
          (ex-info (ex-message e)
                   (assoc (ex-data e)
                     :tool-index index
                     :tool-name (str (:name tool))
                     :tool-schema-field (droppable-tool-field (str/lower-case field) text tool)
                     :tool-schema-path path)
                   e)
          e))
      e)))

(def ^:private gateway-injected-tool-fields
  "Tool fields the UPSTREAM model can reject on a wire tool.

   A gateway may graft them on: LiteLLM's Bedrock Converse path may hoist the
   schema root `additionalProperties` into `inputSchema.json`, then Bedrock
   validates that toolSpec against the native Anthropic tool shape. Svar itself
   never emits `strict`; `additionalProperties` remains advisory for tool
   calling and can be dropped and retried when upstream rejects it."
  #{"strict" "additionalproperties"})

(defn- sanitize-tools-for-gateway
  "Drop `gateway-injected-tool-fields` from every canonical tool def and its
   `:schema`, so a gateway has nothing to forward upstream. Returns nil when
   the tools carry none of those fields (nothing to heal by re-sending)."
  [tools]
  (when (seq tools)
    (let [sanitized (mapv (fn [tool]
                            (cond-> (strip-schema-fields (dissoc tool :schema)
                                                         gateway-injected-tool-fields)
                              (:schema tool)
                              (assoc :schema
                                (strip-schema-fields (:schema tool) gateway-injected-tool-fields))))
                          tools)]
      (when (not= (vec tools) sanitized) sanitized))))

(defonce ^:private gateway-tool-field-quirks
  ;; Models seen rejecting a gateway-injected tool field. Sanitising is a pure
  ;; subtraction, so remembering the model keeps later calls first-try clean.
  (atom #{}))

(defn- tool-quirk-key [opts] (str (:model opts)))

(defn- codex-tool-field-quirk?
  "True for the ChatGPT Codex adapter, whose accepted tool schema must not
   depend on a process-local repair learned by an earlier request. Both shapes
   occur here: routed opts carry `:provider-id`; public callers carry `:routing`."
  [opts]
  (or (= :openai-codex (:provider-id opts)) (= :openai-codex (get-in opts [:routing :provider]))))

(defn- apply-known-tool-quirk
  "Apply the deterministic Codex repair or one remembered by [[ask-code!]]."
  [opts]
  (if-let [tools (and (or (codex-tool-field-quirk? opts)
                          (contains? @gateway-tool-field-quirks (tool-quirk-key opts)))
                      (sanitize-tools-for-gateway (:tools opts)))]
    (assoc opts :tools tools)
    opts))

(defn- tool-choice->wire
  "Shape a canonical tool-choice for `api-style`.
   Canonical: :auto | :required | :none | {:name \"x\"} | \"x\" (force a tool)."
  [api-style choice]
  (let [named (cond (map? choice) (:name choice)
                    (string? choice) choice
                    :else nil)]
    (if (= api-style :anthropic)
      (cond named (cond-> {:type "tool" :name named})
            (= :required choice) {:type "any"}
            :else {:type "auto"}) ; :none has no clean anthropic shape pre-tool — auto is safe
      (cond named (if (= api-style :openai-compatible-responses)
                    {:type "function" :name named}
                    {:type "function" :function {:name named}})
            (= :required choice) "required"
            (= :none choice) "none"
            :else "auto"))))

(defn- extra-body-tools
  "Pull canonical tools/tool-choice out of `extra-body`.
   Returns `[tools tool-choice extra-body-without-svar-keys]`."
  [extra-body]
  [(:svar/tools extra-body) (:svar/tool-choice extra-body)
   (dissoc extra-body :svar/tools :svar/tool-choice)])

(def ^:private PROMPT_CACHE_CONTEXT_GENERATION
  "Bump when Svar changes provider prefix shaping in a way the material below cannot express."
  1)

(defn- sort-cache-values
  "Render canonical sort keys once, preserving their serialized ordering."
  [values]
  (->> values
       (mapv (fn [value]
               [(pr-str value) value]))
       (sort-by first)
       (mapv second)))

(defn- canonical-cache-value
  "Order-insensitive canonical data for deterministic cache-context hashing."
  [value]
  (cond (map? value) [:map
                      (->> value
                           (map (fn [[k v]]
                                  [(canonical-cache-value k) (canonical-cache-value v)]))
                           sort-cache-values)]
        (set? value) [:set
                      (->> value
                           (map canonical-cache-value)
                           sort-cache-values)]
        (sequential? value) [:seq (mapv canonical-cache-value value)]
        (keyword? value) [:keyword (namespace value) (name value)]
        (symbol? value) [:symbol (namespace value) (name value)]
        :else value))

(defn- canonical-cache-str
  "Serialize cache identity without inheriting a caller's printer limits."
  [value]
  (binding [*print-length*
            nil

            *print-level*
            nil

            *print-meta*
            false

            *print-dup*
            false

            *print-readably*
            true

            *print-namespace-maps*
            false]

    (pr-str (canonical-cache-value value))))

(defn- sha256-hex
  "Lowercase SHA-256 of one canonical string."
  [value]
  (let [bytes
        (.getBytes ^String value java.nio.charset.StandardCharsets/UTF_8)

        md
        (doto (java.security.MessageDigest/getInstance "SHA-256") (.update bytes))]

    (apply str (map #(format "%02x" (bit-and (long %) 0xff)) (vec (.digest md))))))

(defn- prompt-cache-namespace-headers
  "Normalizes only headers that can select an account-scoped provider cache."
  [headers]
  (->> headers
       (keep (fn [[header value]]
               (let [header-name (-> (if (keyword? header) (name header) (str header))
                                     str/lower-case)]
                 (when (re-find #"(?:account|organization|project)" header-name)
                   [header-name value]))))
       (sort-by pr-str)
       vec))

(defn- prompt-cache-context-for-opts
  "Opaque identity of the provider-owned fixed request prefix for resolved `opts`."
  [opts]
  (let [api-style
        (or (:api-style opts) :openai-compatible-chat)

        tools
        (when (seq (:tools opts)) (tools->wire api-style (:tools opts)))

        tool-choice
        (when (and (seq tools) (:tool-choice opts))
          (tool-choice->wire api-style (:tool-choice opts)))

        oauth-preamble
        (when (and (= api-style :anthropic) (anthropic-oauth-token? (:api-key opts)))
          [{:type "text" :text anthropic-oauth-identity}])

        fixed-components
        (cond-> []
          (seq tools)
          (conj [:tools tools])

          tool-choice
          (conj [:tool-choice tool-choice])

          oauth-preamble
          (conj [:system-preamble oauth-preamble]))

        fixed-str
        (canonical-cache-str fixed-components)

        material-str
        (canonical-cache-str
          {:adapter-generation PROMPT_CACHE_CONTEXT_GENERATION
           :provider-id (:provider-id opts)
           :model (str (:model opts))
           :api-style api-style
           :base-url (:base-url opts)
           :tokenizer (:tokenizer opts)
           :responses-path (:responses-path opts)
           ;; Credentials, account headers and explicit cache keys select a provider
           ;; cache namespace. Dynamic transport headers (for example Copilot's
           ;; X-Initiator and User-Agent) do not alter provider cache identity.
           ;; Namespace values enter only this digest and are never returned.
           ;; A stable `:cache-account` replaces a rotating OAuth token, so a renewed
           ;; token keeps the identity and another account still changes it.
           :cache-namespace
           (cond-> {:api-key (:api-key opts)
                    :account-headers (prompt-cache-namespace-headers (:llm-headers opts))
                    :cache-key (:cache-key opts)
                    :prompt-cache-key (get-in opts [:extra-body :prompt_cache_key])}
             (:cache-account opts)
             (-> (dissoc :api-key)
                 (assoc :cache-account (:cache-account opts))))
           :fixed-prefix fixed-components
           :prompt-cache-policy (:prompt-cache-policy opts)})]

    {:id (str "pcctx-v1-" (sha256-hex material-str))
     :fixed-prefix-weight (long (count fixed-str))}))

(defn- decode-tool-arguments
  "Tool-call arguments reach svar either already parsed (anthropic
   `tool_use.input`, gemini `functionCall.args` — a response body is read with
   `:key-fn identity`, so they arrive uninterned) or as a JSON string (OpenAI
   chat `function.arguments`, responses `function_call.arguments`). Both end up
   as the SAME string-keyed map, at every depth, so `:input` is uniform across
   every wire.

   There is no keyword→string repair pass here, deliberately: svar never
   interns a provider response at all, so a caller reads plain strings and
   nothing has to be un-done."
  [args]
  (cond (map? args) args
        (and (string? args) (not (str/blank? args))) (try (json/read-json args :key-fn identity)
                                                          (catch Exception _ {}))
        :else {}))

;; ── Replay hygiene (mirrors pi-ai transform-messages guards) ────────────────
;; Two defensive passes over the message array BEFORE a provider request body is
;; built, so a malformed history can't trigger a hard provider 400:
;;   1. Drop assistant turns the caller flagged :aborted / :error / :interrupted
;;      (via :stop-reason or :status). Their partial content — reasoning with no
;;      following item, a half-written tool call — is exactly what OpenAI rejects
;;      with "reasoning without following item".
;;   2. Strip thinking blocks produced by a DIFFERENT model than the one we're
;;      about to call. A thinking block's signature (Anthropic HMAC / OpenAI
;;      encrypted reasoning item) is model-bound; ONLY the producing model can
;;      validate it, so replaying another model's reasoning is a 400. `:model` is
;;      stamped onto each canonical assistant message at response time; turns
;;      with NO stamp are left untouched (we can't tell, so we don't guess).
;; This is the svar-side equivalent of pi-ai's `transformMessages` (skip
;; error/aborted turns + same-model thinking) — needed because vis cycles models
;; mid-session (C-x C-m), which replays one model's reasoning into another's call.

(def ^:private non-replayable-statuses
  #{:aborted :error :interrupted "aborted" "error" "interrupted"})

(defn- assistant-turn-replayable?
  "False when a caller-tagged assistant turn must not be replayed."
  [msg]
  (not (or (contains? non-replayable-statuses (:stop-reason msg))
           (contains? non-replayable-statuses (:status msg)))))

(defn- strip-foreign-thinking
  "Drop thinking blocks from an assistant `msg` whose stamped `:model` differs
   from `target-model`. No-op when the turn has no `:model` stamp, no content
   vector, or was produced by the same model."
  [msg target-model]
  (let [src (:model msg)]
    (if (and (= "assistant"
                (some-> (:role msg)
                        name))
             src
             target-model
             (not= src target-model)
             (sequential? (:content msg)))
      (update msg
              :content
              (fn [blocks]
                (vec (remove canonical-thinking-block? (normalize-content (vec blocks))))))
      msg)))

(defn- fallback-boundary-content
  "Apply Anthropic's replay rules for a server-side fallback to one assistant content
   vector. Before the final `fallback` block, drop thinking, `connector_text`, client
   `tool_use` and a server tool call without its result: the declining model made
   them. Keep the rest in its place.

   `keep-boundary?` is true only when the request carries `fallbacks`: the `fallback`
   block then stays where it appeared, because the API uses its position to validate
   the thinking around it. Without `fallbacks`, drop every `fallback` block and every
   thinking block of the message, because no boundary then explains a thinking block
   that the fallback model signed. Content without a `fallback` block is unchanged."
  [blocks keep-boundary?]
  (let [blocks
        (vec blocks)

        last-idx
        (last (keep-indexed #(when (fallback-block? %2) %1) blocks))]

    (if (nil? last-idx)
      blocks
      (let [result-ids
            (into #{}
                  (keep #(when (str/ends-with? (str (:type %)) "_tool_result") (:tool_use_id %)))
                  blocks)

            declined-only?
            (fn [b]
              (case (:type b)
                ("thinking" "redacted_thinking" "connector_text" "tool_use")
                true

                ("server_tool_use" "mcp_tool_use")
                (not (contains? result-ids (:id b)))

                false))]

        (into []
              (keep-indexed (fn [i b]
                              (when-not (or (and (< (long i) (long last-idx)) (declined-only? b))
                                            (and (not keep-boundary?)
                                                 (or (fallback-block? b)
                                                     (canonical-thinking-block? b))))
                                b)))
              blocks)))))

(defn- resolve-fallback-boundaries
  "Apply `fallback-boundary-content` to each assistant message that has a `fallback`
   block. Other messages stay as they are."
  [messages keep-boundary?]
  (mapv (fn [m]
          (if (and (= "assistant"
                      (some-> (:role m)
                              name))
                   (sequential? (:content m))
                   (some fallback-block? (:content m)))
            (update m
                    :content
                    #(fallback-boundary-content (normalize-content (vec %)) keep-boundary?))
            m))
        messages))

(defn- content-blocks-of-type
  "The values under `key` for every `type-str` block in `msg`'s content vector."
  [msg type-str key]
  (when (sequential? (:content msg)) (keep key (filter #(= type-str (:type %)) (:content msg)))))

(defn- result-turn?
  "A user message that already carries tool_result blocks (a results turn)."
  [m]
  (and (= "user"
          (some-> (:role m)
                  name))
       (seq (content-blocks-of-type m "tool_result" :type))))

(defn- normalize-id-part
  "Sanitize ONE id segment to [A-Za-z0-9_-], at most 64 chars, no trailing
   underscore. Over-long ids keep a 53-char prefix + a stable hash so distinct
   ids don't collide after truncation."
  [id]
  (when id
    (let [s (str/replace (str id) #"[^a-zA-Z0-9_-]" "_")]
      (if (<= (count s) 64)
        (let [s* (str/replace s #"_+$" "")]
          (if (str/blank? s*) (str id) s*))
        (let [h (-> (str id)
                    hash
                    (Integer/toUnsignedString 36)
                    (str "0000000000"))]
          (str (str/replace (subs s 0 53) #"_+$" "") "_" (subs h 0 10)))))))

(defn- normalize-tool-call-id
  "Make a tool-call id valid for the TARGET wire while keeping it stable.
   OpenAI Responses uses a COMPOSITE `call_id|item_id` (the `fc_…` item id pairs
   with the preceding reasoning item) — when `openai?`, preserve it, normalizing
   each half and keeping the `fc_` prefix. Every other wire (Anthropic / Gemini)
   wants ONE id matching `^[A-Za-z0-9_-]{1,64}$`, so collapse the whole thing.
   Mirrors pi-ai's `normalizeToolCallId` (`allowedToolCallProviders`)."
  [id openai?]
  (when id
    (let [s (str id)]
      (if (and openai? (str/includes? s "|"))
        (let [[c i] (str/split s #"\|" 2)
              ;; fc_ prefix FIRST, THEN clamp — clamping to 64 and prepending
              ;; "fc_" afterwards produced a 67-char id (HTTP 400 "maximum
              ;; length 64"). normalize-id-part keeps a 53-char prefix, so the
              ;; "fc_" survives the clamp.
              raw-i (str (or i ""))
              i* (normalize-id-part (if (str/starts-with? raw-i "fc_") raw-i (str "fc_" raw-i)))]

          (str (normalize-id-part c) "|" i*))
        (normalize-id-part s)))))

(defn- normalize-tool-ids
  "Rewrite every assistant tool_use id AND its matching user tool_result
   tool_use_id to the target-wire-valid form via ONE shared map, so each
   call↔result pair stays consistent. A provider/proxy (GitHub Copilot) that
   enforces a different id format than the one the call was minted in would
   otherwise reject or silently DROP the tool_result — the 'tool call sometimes
   has no result' symptom. No-op when no id needs changing. `openai?` preserves
   the Responses composite `call_id|item_id`. Mirrors pi-ai transformMessages."
  [messages openai? ids]
  (let [id-map (into {}
                     (keep (fn [id]
                             (let [n (normalize-tool-call-id id openai?)]
                               (when (and n (not= n id)) [id n]))))
                     ids)]
    (if (empty? id-map)
      (vec messages)
      (let [remap (fn [id]
                    (get id-map id id))
            fix (fn [b]
                  (cond (and (= "tool_use" (:type b)) (:id b)) (update b :id remap)
                        (and (= "tool_result" (:type b)) (:tool_use_id b))
                        (update b :tool_use_id remap)
                        :else b))]

        (mapv (fn [m]
                (if (sequential? (:content m)) (update m :content #(mapv fix %)) m))
              messages)))))

(defn- synthesize-orphan-tool-results
  "Ensure every assistant `tool_use` has a matching `tool_result` somewhere in the
   array. A tool call that FAILED or was interrupted before its result was
   recorded — typically after one or two transient retries — leaves a dangling
   tool_use, which the provider rejects (OpenAI: a function_call with no output;
   Anthropic: a tool_use with no tool_result), so the model's call comes back
   UNANSWERED. Inject a placeholder result for each orphan: merged into the
   results turn right after the assistant message when one exists (Anthropic
   wants all results for a turn in ONE following user message), else a fresh
   results turn. Mirrors pi-ai's `insertSyntheticToolResults`. Ids already
   resolved ANYWHERE are left alone, so healthy turns are untouched."
  [messages]
  (let [resolved
        (->> messages
             (mapcat #(when (= "user"
                               (some-> (:role %)
                                       name))
                        (content-blocks-of-type % "tool_result" :tool_use_id)))
             set)

        synth
        (fn [id]
          {:type "tool_result"
           :tool_use_id id
           ;; Flag it an ERROR (pi-ai parity) so the model treats
           ;; it as a failure, not an empty success. Anthropic
           ;; emits `is_error: true`; OpenAI has no structured
           ;; flag, so the text carries the signal there.
           :is_error true
           :content "No result: the tool call did not complete (failed or interrupted)."})]

    (loop [out
           []

           ms
           (vec messages)]

      (if-let [m (first ms)]
        (let [orphans (when (= "assistant"
                               (some-> (:role m)
                                       name))
                        (vec (remove resolved (content-blocks-of-type m "tool_use" :id))))]
          (if (seq orphans)
            (if (result-turn? (second ms))
              (recur (conj out m (update (second ms) :content #(into (vec %) (map synth) orphans)))
                     (subvec ms 2))
              (recur (conj out m {:role "user" :content (mapv synth orphans)}) (subvec ms 1)))
            (recur (conj out m) (subvec ms 1))))
        out))))

(defn- sanitize-replayed-messages
  "Defensive pre-request hygiene (see comment above). Skips non-replayable
   assistant turns, strips cross-model thinking, normalizes tool-call ids for the
   target wire (`openai?` preserves the Responses composite `call_id|item_id`),
   and synthesizes a placeholder result for any orphaned tool call
   (failed/interrupted before its result was recorded). Idempotent and safe on
   any message array; `target-model` is the model the request is being built for.
   `keep-fallback-boundary?` is true only for an Anthropic request that carries
   `fallbacks` (see `fallback-boundary-content`)."
  ([messages target-model] (sanitize-replayed-messages messages target-model false))
  ([messages target-model openai?] (sanitize-replayed-messages messages target-model openai? false))
  ([messages target-model openai? keep-fallback-boundary?]
   (let [replayed
         (-> (into []
                   (comp (filter (fn [m]
                                   (or (not= "assistant"
                                             (some-> (:role m)
                                                     name))
                                       (assistant-turn-replayable? m))))
                         (map #(strip-foreign-thinking % target-model)))
                   messages)
             (resolve-fallback-boundaries keep-fallback-boundary?))

         tool-ids
         (into #{}
               (comp (filter #(= "assistant"
                                 (some-> (:role %)
                                         name)))
                     (mapcat (fn [{:keys [content]}]
                               (when (sequential? content) content)))
                     (filter #(= "tool_use" (:type %)))
                     (map :id))
               replayed)]

     (if (seq tool-ids)
       (-> replayed
           (normalize-tool-ids openai? tool-ids)
           synthesize-orphan-tool-results)
       replayed))))

(defn- stamp-assistant-model
  "Tag a completion result's canonical `:assistant-message` with the `model` that
   produced it, so when the caller round-trips this message into the NEXT request
   `sanitize-replayed-messages` can tell whether a different model is now being
   called and drop the (model-bound) reasoning. No-op when there is no
   `:assistant-message`. Idempotent."
  [result model]
  (cond-> result
    (and (map? result) (:assistant-message result) (some? model))
    (update :assistant-message assoc :model model)))

(defn- anthropic-message-parts
  [messages check-markers?]
  (loop [remaining
         (seq messages)

         system
         (transient [])

         other
         (transient [])

         check?
         check-markers?]

    (if-let [message (first remaining)]
      (let [role (some-> (:role message)
                         name)
            content (:content message)
            check? (and check? (not (content-has-marker? content)))]

        (if (= "system" role)
          (recur (next remaining) (reduce conj! system (normalize-content content)) other check?)
          (recur (next remaining) system (conj! other message) check?)))
      [(persistent! system) (persistent! other) check?])))

(defn- build-anthropic-request-body
  "Builds request body in Anthropic Messages API format.

   Top-level `:system` is emitted as a STRING when no system block
   carries a cache marker, and as an ARRAY of text blocks (with
   per-block `cache_control`) otherwise - Anthropic accepts both.

   `:svar/cache true` markers on user/assistant content blocks are
   translated to `cache_control: {type: \"ephemeral\"}` per block.
   Anthropic enforces a hard cap of 4 cache breakpoints per call.

   Assistant messages whose `:content` contains canonical
   `{:type \"thinking\"}` blocks emit them as native Anthropic
   `thinking` / `redacted_thinking` wire blocks (see
   `canonical-thinking->anthropic-block`). Echoing them back is how
   Anthropic's extended thinking is continued across calls - the model
   sees its own prior reasoning (signature-verified server-side) before
   the next user turn instead of re-thinking from scratch.

   `:max_tokens` is always present (Anthropic requirement) and
   `clamp-anthropic-thinking-max-tokens` ensures visible output has
   room above `:thinking.budget_tokens` when extended thinking is on."
  ([messages model extra-body] (build-anthropic-request-body messages model extra-body nil))
  ([messages model extra-body {:keys [anthropic-oauth?]}]
   ;; S2 fix: accept both `:role :system` (keyword) and `:role "system"`
   ;; (string). Anthropic only accepts string role names; we normalise
   ;; here so callers can pass either.
   (let [messages
         (sanitize-replayed-messages messages model false (contains? extra-body :fallbacks))

         [tools tool-choice extra-body]
         (extra-body-tools extra-body)

         [system-blocks non-system-messages mark-identity?]
         (anthropic-message-parts messages anthropic-oauth?)

         ;; The injected identity block is ~14 tokens - far under Anthropic's
         ;; minimum cacheable prefix - so a `cache_control` on it can never
         ;; cache anything by itself. It only costs: Anthropic caps a request at
         ;; FOUR cache_control blocks (400 "A maximum of 4 blocks with
         ;; cache_control may be provided") and reads them in the order tools ->
         ;; system -> messages, refusing a `ttl: "1h"` block placed after a
         ;; 5-minute one (400 "must not come after a ttl='5m' cache_control
         ;; block"). Marking this block therefore burned one of the caller's
         ;; four breakpoints AND pinned the whole request to the 5-minute tier.
         ;; Any breakpoint the caller (or `auto-cache-last-system-block`) placed
         ;; sits LATER in the prefix and already covers this block, so we only
         ;; mark it when nothing else is marked.
         sys-blocks
         (if anthropic-oauth?
           (into [(cond-> {:type "text" :text anthropic-oauth-identity}
                    mark-identity?
                    (assoc :svar/cache true))]
                 system-blocks)
           system-blocks)

         any-cache?
         (some :svar/cache sys-blocks)

         system-wire
         (cond (empty? sys-blocks) nil
               any-cache? (mapv anthropic-block sys-blocks)
               :else (str/join "\n" (map :text sys-blocks)))

         non-system
         (mapv (fn [{:keys [role] :as msg}]
                 {:role (some-> role
                                name)
                  :content (anthropic-message-content msg)})
               non-system-messages)

         max-tokens
         (or (:max_tokens extra-body) 4096)

         ;; Drop OpenAI-only fields. Keep Anthropic's auto and standard_only.
         anthropic-extra
         (cond-> (dissoc extra-body :stream_options :prompt_cache_key :text)
           (contains? #{"priority" "ultrafast"} (:service_tier extra-body))
           (dissoc :service_tier))

         body
         (cond-> {:model model :messages non-system :max_tokens max-tokens}
           system-wire
           (assoc :system system-wire)

           (seq tools)
           (assoc :tools (tools->wire :anthropic tools))

           (and (seq tools) tool-choice)
           (assoc :tool_choice (tool-choice->wire :anthropic tool-choice))

           (seq anthropic-extra)
           (merge anthropic-extra))]

     ;; Re-assert system after merge so extra-body can't clobber it,
     ;; then apply the thinking-aware max_tokens clamp.
     (-> (cond-> body
           system-wire
           (assoc :system system-wire))
         clamp-anthropic-thinking-max-tokens))))

(def ^:private ^:const ANTHROPIC_COUNT_TOKENS_TIMEOUT_MS
  "Pre-flight count is a fast metadata call; cap it tight so a slow
   count_tokens never delays the real request. On timeout we fall back to
   the offline estimate."
  10000)

(defn- anthropic-count-tokens
  "Anthropic-native pre-flight token count: POST `{base-url}/messages/count_tokens`.

   When the resolved provider is the DIRECT Anthropic API (`:api-style
   :anthropic`), svar asks Anthropic itself how many input tokens a
   request will consume instead of approximating with the offline tiktoken
   estimate. Reuses the SAME message→Anthropic-body conversion as the real
   call, so the count reflects exactly what gets sent — system blocks,
   `:svar/cache` markers, echoed prior thinking blocks, tools. The endpoint
   is FREE and rate-limited separately from message creation.

   Returns `input_tokens` (long) on HTTP 200, or nil on any non-200 /
   timeout / parse failure so the caller falls back to the offline
   estimate. NEVER throws: an accurate-count outage must not break the
   actual LLM call.

   Proxied Claude (OpenRouter / LiteLLM, `:openai-compatible-chat`) does
   NOT expose this endpoint, so the caller gates this on `:anthropic`
   api-style."
  [messages model {:keys [api-key base-url provider-id llm-headers]}]
  (try
    (let [body
          (-> (build-anthropic-request-body messages
                                            model
                                            nil
                                            ;; Carry the SAME Claude Code identity (the "You are
                                            ;; Claude Code" system block) the real message call
                                            ;; sends on the OAuth path, so this preflight is
                                            ;; indistinguishable from a first-party request. pi
                                            ;; makes no count_tokens preflight at all; if we're
                                            ;; going to send one on an OAuth token, it must not
                                            ;; look like a bare third-party probe.
                                            {:anthropic-oauth? (anthropic-oauth-token? api-key)})
              ;; count_tokens takes the message-creation inputs minus
              ;; generation params. Drop max_tokens/stream so the
              ;; endpoint doesn't choke on fields it doesn't model.
              (dissoc :max_tokens :stream :stream_options))

          headers
          (cond-> (make-llm-headers :anthropic api-key provider-id)
            (seq llm-headers)
            (merge llm-headers))

          url
          (str (str/replace base-url #"/+$" "") "/messages/count_tokens")

          {:keys [parsed status]}
          (http-post! url body headers ANTHROPIC_COUNT_TOKENS_TIMEOUT_MS)]

      (when (= 200 (long (or status 0)))
        (some-> (get parsed "input_tokens")
                long)))
    (catch Exception e
      (trove/log! {:level :debug
                   :id ::anthropic-count-tokens-failed
                   :data {:model model :error (ex-message e)}
                   :msg "count_tokens unavailable; offline estimate fallback"})
      nil)))

(defn- anthropic-exact-count-fn
  "Returns a 0-arg thunk that fetches the exact Anthropic `count_tokens`
   value for `messages`/`model`, or nil for non-Anthropic api-styles (which
   have no such endpoint). The router's `check-context-limit` decides
   WHETHER to call the thunk (near the limit only) — this just supplies the
   transport. nil ⇒ pure offline estimate."
  [messages model {:keys [api-style api-key base-url provider-id llm-headers]}]
  (when (= api-style :anthropic)
    (fn []
      (anthropic-count-tokens
        messages
        model
        {:api-key api-key :base-url base-url :provider-id provider-id :llm-headers llm-headers}))))

(defn- anthropic-wire->canonical-block
  "Preserve Anthropic fields while normalizing the canonical block keys."
  [block]
  (let [canonical (into {}
                        (map (fn [[k v]]
                               [(keyword k) v]))
                        block)]
    (case (:type canonical)
      "text"
      (update canonical :text #(or % ""))

      "thinking"
      (-> canonical
          (dissoc :signature)
          (assoc :thinking (or (:thinking canonical) "")
                 :thinking-signature (or (:signature canonical) "")
                 :redacted? false))

      "redacted_thinking"
      (-> canonical
          (dissoc :data)
          (assoc :type "thinking"
                 :thinking ""
                 :thinking-signature (or (:data canonical) "")
                 :redacted? true))

      ("tool_use" "server_tool_use")
      (-> canonical
          (dissoc :partial_json)
          (assoc :input (let [partial (:partial_json canonical)]
                          (decode-tool-arguments (if (and (string? partial)
                                                          (not (str/blank? partial)))
                                                   partial
                                                   (:input canonical))))))

      canonical)))

(defn- anthropic-canonical-assistant-message
  "Builds the canonical `:assistant-message` for an Anthropic response.
   The result is a normal svar message map - callers append it to
   `:messages` on the next call. nil when the response had no content
   blocks worth round-tripping."
  [content-blocks]
  (when (seq content-blocks)
    (let [canonical (mapv anthropic-wire->canonical-block content-blocks)]
      {:role "assistant" :content canonical})))

(defn- with-anthropic-reasoning-estimate
  "Anthropic reports thinking tokens in `output_tokens_details.thinking_tokens`;
   Anthropic-compatible endpoints can omit that field. Then `output_tokens` holds
   the thinking, the text and the tool input together. When the reply has a
   thinking block and no reported count, put the output tokens minus the estimated
   tokens of the visible text and tool input in `[:output-tokens-details :reasoning]`,
   with `:estimated? true`. The thinking text itself cannot be counted: the
   summarized display shows only a summary and the omitted display shows nothing."
  [api-usage assistant-message]
  (let [blocks
        (:content assistant-message)

        output
        (:output-tokens api-usage)]

    (if (and output
             (nil? (get-in api-usage [:raw "output_tokens_details" "thinking_tokens"]))
             (some #(= "thinking" (:type %)) blocks))
      (let [visible (transduce
                      (map (fn [{:keys [type text name input]}]
                             (case type
                               "text"
                               (router/count-tokens "claude" (or text ""))

                               "tool_use"
                               (router/count-tokens
                                 "claude"
                                 (str name (if (string? input) input (json/write-json-str input))))

                               0)))
                      +
                      0
                      blocks)]
        (assoc api-usage
          :output-tokens-details {:reasoning (max 0 (- (long output) (long visible)))
                                  :estimated? true}))
      api-usage)))

(defn- extract-anthropic-response-data
  "Extracts content, reasoning, usage, and the canonical assistant
   message from an Anthropic Messages API response envelope.
   Normalizes usage keys to OpenAI names so downstream token counting
   works unchanged, and preserves the raw envelope under :http-response
   for error-site attachment (see `extract-response-data` docstring).

   `:assistant-message` carries the response's full content as svar's
   provider-agnostic canonical message: text blocks plus any `thinking`
   blocks (with HMAC signature under `:thinking-signature`) and any
   `redacted_thinking` blocks (encrypted data under
   `:thinking-signature`, `:redacted? true`). Caller appends this map
   to `:messages` on the next call to keep Claude's extended thinking
   session active."
  [envelope]
  (let [response
        (:parsed envelope)

        content-blocks
        (get response "content")

        text-parts
        (->> content-blocks
             (filter #(= "text" (get % "type")))
             (map #(get % "text")))

        thinking-parts
        (->> content-blocks
             (filter #(= "thinking" (get % "type")))
             (map #(get % "thinking")))

        usage
        (get response "usage")

        visible
        (when (seq text-parts) (str/join "\n" text-parts))

        ;; Native tool calls: `tool_use` blocks become canonical
        ;; `{:id :name :input}` — the anthropic wire delivers input as a parsed
        ;; map whose keys are left exactly as the wire sent them, so it still
        ;; goes through `decode-tool-arguments` for the JSON-string wires.
        tool-calls
        (->> content-blocks
             (filter #(= "tool_use" (get % "type")))
             (mapv (fn [b]
                     {:id (get b "id")
                      :name (get b "name")
                      :input (decode-tool-arguments (get b "input"))})))

        canonical-msg
        (or (anthropic-canonical-assistant-message content-blocks)
            (when (= "pause_turn" (get response "stop_reason")) {:role "assistant" :content []}))]

    (cond-> {:content visible
             :reasoning (when (seq thinking-parts) (str/trimr (str/join "\n" thinking-parts)))
             ;; Phase A canonical usage shape — :input-tokens always
             ;; TOTAL (anthropic-additive raw values are summed here).
             :api-usage (with-anthropic-reasoning-estimate (usage/anthropic-canonical usage)
                                                           canonical-msg)
             :stream-finalization {:finish-reason (get response "stop_reason")
                                   :stop-details (get response "stop_details")}
             :http-response envelope}
      (seq tool-calls)
      (assoc :tool-calls tool-calls)

      canonical-msg
      (assoc :assistant-message canonical-msg))))

(defn- make-anthropic-stream-delta-fn
  "Builds a stateful one-arg delta-fn closure for Anthropic SSE streams.
   Per-event return shape (the SSE aggregator expects this uniformly):
   `{:content-delta s? :reasoning-delta s? :api-usage m? :terminal? b?}`.
   Additionally accumulates partial wire blocks across
   `content_block_start` ... `content_block_delta` ... `content_block_stop`.
   Each closed block is converted to svar's canonical form
   (`anthropic-wire->canonical-block`) and flushed to the aggregator
   via `:provider-state {:provider :anthropic :blocks [<canonical>]}`.
   The aggregator concatenates blocks in arrival order - the same order
   Anthropic requires them re-sent in to keep the extended-thinking
   session valid.

   Why a closure: a flat per-event extractor cannot pair a
   `signature_delta` with the `thinking_delta` chunks that preceded it
   under the same block index, and Anthropic's `signature` field is
   required verbatim on replay - dropping it invalidates the next
   request server-side."
  []
  (let [pending (atom {})] ;; index -> partial wire block map
    (fn [chunk]
      (case (get chunk "type")
        "content_block_start"
        (let [idx (get chunk "index")
              block (get chunk "content_block")]

          (swap! pending assoc idx (or block {}))
          (cond-> {:content-delta nil :reasoning-delta nil :api-usage nil}
            (= "tool_use" (get block "type"))
            (assoc :tool-call-preview {:id (get block "id") :name (get block "name")})))

        "content_block_delta"
        (let [idx (get chunk "index")
              delta (get chunk "delta")]

          (case (get delta "type")
            "text_delta"
            (do (swap! pending update-in [idx "text"] (fnil str "") (get delta "text"))
                {:content-delta (get delta "text") :reasoning-delta nil :api-usage nil})

            "citations_delta"
            (do (swap! pending update-in [idx "citations"] (fnil conj []) (get delta "citation"))
                {:content-delta nil :reasoning-delta nil :api-usage nil})

            "thinking_delta"
            (do (swap! pending update-in [idx "thinking"] (fnil str "") (get delta "thinking"))
                {:content-delta nil :reasoning-delta (get delta "thinking") :api-usage nil})

            "signature_delta"
            (do (swap! pending update-in [idx "signature"] (fnil str "") (get delta "signature"))
                {:content-delta nil :reasoning-delta nil :api-usage nil})

            ;; Anthropic emits input_json_delta for tool_use blocks (the
            ;; tool arguments, e.g. run_python's `{"code": …}`, arrive as a
            ;; piecewise JSON string). Accumulate under :partial_json for the
            ;; canonical block, AND surface the raw fragment as
            ;; `:tool-args-delta` so the streaming loop can show the
            ;; tool call's arguments being written live (the model's actual
            ;; work, not just its reasoning).
            "input_json_delta"
            (do (swap! pending update-in
                  [idx "partial_json"]
                  (fnil str "")
                  (get delta "partial_json"))
                {:content-delta nil
                 :reasoning-delta nil
                 :api-usage nil
                 :tool-args-delta (get delta "partial_json")})

            {:content-delta nil :reasoning-delta nil :api-usage nil}))

        "content_block_stop"
        (let [idx (get chunk "index")
              wire-block (get @pending idx)]

          (swap! pending dissoc idx)
          (if (seq wire-block)
            ;; Convert wire → canonical and flush. Text blocks are
            ;; included so the aggregator can rebuild a faithful
            ;; canonical assistant message preserving block order;
            ;; thinking/redacted_thinking carry their signatures
            ;; verbatim for round-trip.
            {:content-delta nil
             :reasoning-delta nil
             :api-usage nil
             :provider-state {:provider :anthropic
                              :blocks [(anthropic-wire->canonical-block wire-block)]}}
            {:content-delta nil :reasoning-delta nil :api-usage nil}))

        "message_delta"
        {:content-delta nil
         :reasoning-delta nil
         :api-usage (usage/anthropic-canonical (get chunk "usage"))
         :provider-state {:provider :anthropic
                          :stop-reason (get-in chunk ["delta" "stop_reason"])
                          :fallback? (boolean (some #(or (get % "fallback_message")
                                                         (= "fallback_message" (get % "type")))
                                                    (get-in chunk ["usage" "iterations"])))}}

        "message_start"
        {:content-delta nil
         :reasoning-delta nil
         :api-usage (usage/anthropic-canonical (get-in chunk ["message" "usage"]))
         :provider-state {:provider :anthropic
                          :id (get-in chunk ["message" "id"])
                          :model (get-in chunk ["message" "model"])}}

        "message_stop"
        {:content-delta nil :reasoning-delta nil :api-usage nil :terminal? true}

        {:content-delta nil :reasoning-delta nil :api-usage nil}))))

(def ^:private retry-decision
  "See `failure/low-level-retry-decision`: the canonical low-level HTTP retry policy."
  failure/low-level-retry-decision)

(defn- log-retry-declined!
  "Records WHY a provider failure was NOT retried.

   `failure/low-level-retry-decision` computes that verdict and `with-retry` used
   to drop it: the retry branch logged `::http-retry` while both refusal branches
   rethrew in silence, so the logs showed every retry and never a refusal. The
   decisive case is `:output-already-streamed` — svar cannot rewind bytes the
   caller has already rendered, so a stream that dies mid-answer is terminal by
   policy, not by transport."
  [{:keys [attempt declined classification error]}]
  (trove/log! {:level :warn
               :id ::retry-declined
               :data (log-data {:attempt attempt
                                :declined declined
                                :category (:category classification)
                                :status (:status classification)
                                :reached-model? (:reached-model? classification)
                                :request-id (failure/request-id error)
                                :error (ex-message error)})
               :msg "not retrying provider failure"}))

(defn- with-retry
  "Executes a function with exponential backoff retry for canonical transient failures.

   Provider/gateway evidence and the retry verdict live in
   `failure/low-level-retry-decision`, and the WAIT in
   `failure/retry-sleep-plan`; this function only runs the attempt, sleeps,
   logs, and ANNOUNCES the supplied decision.

   `:on-retry` makes the wait observable. A provider overload (Anthropic 529 /
   OpenAI `server_is_overloaded`) is healed HERE, inside one `ask!` call, so
   without this callback the caller sees a frozen bubble for the whole ladder
   and the only trace is a `:warn` line in a log file. The emitted map is the
   router's own `:llm.routing/provider-retry` shape, so every surface that
   already paints a provider retry paints this one too.

   `:budget-ms` is the time this ladder may spend (default
   `failure/RETRY_PHASE_BUDGET_MS`), measured on `failure/monotonic-ms`, so host
   sleep during a wait does not spend it (vis#476). Attempts alone are not a budget: a 429
   carrying `Retry-After: 60` costs a minute per attempt, and a cooldown the
   phase cannot outlast is the router's problem, not another guaranteed 429."
  ([f] (with-retry f {}))
  ([f
    {:keys [max-retries initial-delay-ms max-delay-ms multiplier budget-ms
            router-handles-transients? on-retry provider-id model]
     :or {max-retries failure/RETRY_MAX_ATTEMPTS
          initial-delay-ms failure/RETRY_INITIAL_DELAY_MS
          max-delay-ms failure/RETRY_MAX_DELAY_MS
          multiplier failure/RETRY_MULTIPLIER}}]
   (let [started-ms (long (failure/monotonic-ms))]
     (loop [attempt 1
            delay-ms initial-delay-ms]

       (let [result (try {:success (f)}
                         (catch Exception e
                           (let [{:keys [retry? reason classification no-retry-reason]}
                                 (retry-decision e
                                                 {:router-handles-transients?
                                                  router-handles-transients?})]
                             (if (and retry? (< attempt (long max-retries)))
                               {:retry true
                                :error e
                                :reason reason
                                :classification classification
                                :status (:status classification)}
                               {:error e
                                :classification classification
                                :declined (if retry? :max-retries-exhausted no-retry-reason)}))))]
         (cond (:success result) (:success result)
               (:retry result)
               (let [err (:error result)
                     plan (failure/retry-sleep-plan
                            err
                            {:fallback-ms (failure/backoff-ms delay-ms max-delay-ms)
                             :elapsed-ms (- (long (failure/monotonic-ms)) started-ms)
                             :budget-ms budget-ms})]

                 ;; No plan: the phase is spent, or the server declared a cooldown
                 ;; longer than this phase may spend. Waking before the window the
                 ;; provider named only buys another refusal, so hand the request
                 ;; to the router's fallback instead of burning the ladder here.
                 (if (nil? plan)
                   (do (log-retry-declined! {:attempt attempt
                                             :declined :retry-budget-exhausted
                                             :classification (:classification result)
                                             :error err})
                       (throw err))
                   (let [sleep-ms (long (:delay-ms plan))
                         retry-after-ms (:retry-after-ms plan)]

                     (trove/log! {:level :warn
                                  :id ::http-retry
                                  :data (log-data {:attempt attempt
                                                   :reason (:reason result)
                                                   :delay-ms sleep-ms
                                                   :retry-after-ms retry-after-ms
                                                   :status (:status result)
                                                   :request-id (failure/request-id err)
                                                   :error (ex-message err)})
                                  :msg "retrying transient HTTP failure"})
                     (when on-retry
                       (on-retry
                         (cond-> {:event/type :llm.routing/provider-retry
                                  :reason (or (:reason result) :http-status)
                                  :attempt attempt
                                  :max-retries (long max-retries)
                                  :delay-ms sleep-ms
                                  :error (ex-message err)}
                           (some? retry-after-ms)
                           (assoc :retry-after-ms (long retry-after-ms))

                           (some? (:status result))
                           (assoc :status (:status result))

                           (some? provider-id)
                           (assoc :provider
                             (name provider-id) :from-provider
                             (name provider-id))

                           (some? model)
                           (assoc :model
                             (str model) :from-model
                             (str model)))))
                     (Thread/sleep sleep-ms)
                     (recur (inc attempt)
                            (min (* (double delay-ms) (double multiplier))
                                 (double max-delay-ms))))))
               :else (let [err (:error result)]
                       ;; Delegation is not a refusal: the router immediately owns
                       ;; this failure and emits the one canonical retry event.
                       ;; Nor is the caller's own stop a provider failure.
                       (when-not (or (= :router-owned-transient (:declined result))
                                     (= :svar.core/stream-cancelled (:type (ex-data err))))
                         (log-retry-declined! {:attempt attempt
                                               :declined (:declined result)
                                               :classification (:classification result)
                                               :error err}))
                       (throw err))))))))

(def ^:private content-block-types #{"text" "output_text"})

(def ^:private reasoning-block-types
  #{"thinking" "reasoning" "reasoning_text" "reasoning_summary" "reasoning_summary_text"
    "summary_text"})

(defn- content-part-text
  [part]
  (cond
    ;; Keep strings VERBATIM, including whitespace-only ones. Dropping blank
    ;; parts glues/loses source: a content array like
    ;; ["def f():" "\n    " "return 1"] must round-trip its newline + indent,
    ;; not collapse to "def f():return 1". Callers that need a presence check
    ;; still guard with `str/blank?` on the joined result.
    (string? part) part
    (map? part) (let [type (get part "type")]
                  (cond (content-block-types type) (some-> (or (get part "text") (get part "delta"))
                                                           content-part-text)
                        (= "message" type) (some-> (get part "content")
                                                   content-part-text)
                        (nil? type) (some-> (get part "text")
                                            content-part-text)
                        :else nil))
    (sequential? part) (let [s (->> part
                                    (keep content-part-text)
                                    (str/join ""))]
                         (when-not (str/blank? s) s))
    :else nil))

(def ^:private reasoning-summary-settings
  "The `summary` SETTINGS a Responses request may ask for. A response echoes the
   request's reasoning config back, so seeing one of these as a summary means
   configuration, never text the model wrote."
  #{"auto" "concise" "detailed" "none"})

(defn- reasoning-config-echo?
  "True for the reasoning CONFIG a Responses envelope echoes back -
   `{\"effort\" \"high\" \"summary\" \"detailed\"}`. Reasoning TEXT rides
   `output` reasoning items; reading the echo as text renders the literal
   setting (`detailed`) as the model's thinking."
  [part]
  (and (map? part)
       (nil? (get part "type"))
       (or (contains? part "effort")
           (contains? part "generate_summary")
           (contains? reasoning-summary-settings (get part "summary")))))

(defn- reasoning-part-text
  [part]
  (cond (string? part) (when-not (str/blank? part) part)
        (reasoning-config-echo? part) nil
        (map? part) (let [type (get part "type")]
                      (cond (reasoning-block-types type) (or (some-> (get part "thinking")
                                                                     reasoning-part-text)
                                                             (some-> (get part "summary")
                                                                     reasoning-part-text)
                                                             (some-> (get part "content")
                                                                     reasoning-part-text)
                                                             (some-> (or (get part "text")
                                                                         (get part "delta"))
                                                                     reasoning-part-text))
                            (= "message" type) (some-> (get part "content")
                                                       reasoning-part-text)
                            (nil? type) (or (some-> (get part "thinking")
                                                    reasoning-part-text)
                                            (some-> (get part "summary")
                                                    reasoning-part-text)
                                            (some-> (or (get part "text") (get part "delta"))
                                                    reasoning-part-text))
                            :else nil))
        (sequential? part) (let [s (->> part
                                        (keep reasoning-part-text)
                                        (remove str/blank?)
                                        (str/join "\n\n"))]
                             (when-not (str/blank? s) s))
        :else nil))

(defn- nonblank-str [s] (when-not (str/blank? (or s "")) s))

(defn- streaming-reasoning-delta-text
  "Streaming reasoning delta. Keep exact strings, incl whitespace-only
   tokens; dropping them glues reasoning words (`pass2`, `passesI`)."
  [part]
  (if (string? part) part (reasoning-part-text part)))

(defn- content-blocks-text
  [blocks]
  ;; Concatenate the text parts of ONE assistant message VERBATIM. These are
  ;; provider-side chunks of a single message body, not separate lines - the
  ;; model's own newlines already live inside the parts. Joining with "\n"
  ;; corrupted multi-part bodies (notably lenient code mode), splitting every
  ;; part onto its own line, e.g. `foo = bar(baz)` -> `foo\n=\nbar(baz)`.
  (let [s (->> blocks
               (keep content-part-text)
               (str/join ""))]
    (when-not (str/blank? s) s)))

(defn- reasoning-blocks-text
  [blocks]
  (let [s (->> blocks
               (filter #(reasoning-block-types (get % "type")))
               (keep reasoning-part-text)
               (str/join "\n"))]
    (when-not (str/blank? s) (str/trimr s))))

(defn- response-output-text
  [response]
  (->> (get response "output")
       (keep (fn [item]
               (case (get item "type")
                 "message"
                 (content-blocks-text (get item "content"))

                 "output_text"
                 (content-part-text item)

                 nil)))
       (remove str/blank?)
       (str/join "\n")))

(defn- response-output-reasoning
  [response]
  (->> (get response "output")
       (keep (fn [item]
               (case (get item "type")
                 "reasoning"
                 (or (some-> (get item "content")
                             reasoning-part-text)
                     (some-> (get item "summary")
                             reasoning-part-text)
                     (reasoning-part-text item))

                 "message"
                 (reasoning-blocks-text (get item "content"))

                 nil)))
       (remove str/blank?)
       (str/join "\n\n")))

(defn- reasoning-item-state
  [item]
  (when (= "reasoning" (get item "type"))
    (cond-> {:type "reasoning" :raw-item item}
      (get item "id")
      (assoc :id (get item "id"))

      (get item "status")
      (assoc :status (get item "status"))

      (seq (get item "summary"))
      (assoc :summary (get item "summary"))

      (not (str/blank? (or (reasoning-part-text (get item "summary")) "")))
      (assoc :summary-text (reasoning-part-text (get item "summary")))

      (get item "content")
      (assoc :content (get item "content"))

      (not (str/blank? (or (reasoning-part-text (get item "content")) "")))
      (assoc :content-text (reasoning-part-text (get item "content")))

      (get item "encrypted_content")
      (assoc :encrypted-content (get item "encrypted_content")))))

(defn- merge-provider-state
  "Provider-aware aggregator. The streaming pipeline merges every
   `:provider-state` event coming out of `delta-fn` into a single
   running map; the merge strategy depends on which provider populated
   it. OpenAI Responses appends completed output items in arrival order; Anthropic
   appends finished content blocks to `:blocks` (one block per
   `content_block_stop` event); plain providers fall back to a flat
   merge."
  [a b]
  (cond (nil? a) b
        (nil? b) a
        :else (let [provider (or (:provider b) (:provider a))]
                (case provider
                  :openai-responses
                  ;; Every completed output item arrives exactly once on
                  ;; `output_item.done`, in output order: append, never reconcile.
                  (let [items (vec (concat (:reasoning-items a) (:reasoning-items b)))
                        tcs (vec (concat (:tool-calls a) (:tool-calls b)))]

                    (cond-> (merge a b)
                      (seq items)
                      (assoc :reasoning-items items)

                      (seq tcs)
                      (assoc :tool-calls tcs)))

                  :anthropic
                  (let [blocks (vec (concat (or (:blocks a) []) (or (:blocks b) [])))]
                    (cond-> (merge a b)
                      (seq blocks)
                      (assoc :blocks blocks)))

                  ;; OpenAI chat-completions streams native tool calls as
                  ;; `delta.tool_calls[]` fragments across many chunks (id/name on the
                  ;; first, arguments string in pieces, paired by :index). Accumulate the
                  ;; raw fragments; the finalizer assembles them into canonical calls.
                  :openai-chat
                  (let [frags (vec (concat (:tool-call-fragments a) (:tool-call-fragments b)))]
                    (cond-> (merge a b)
                      (seq frags)
                      (assoc :tool-call-fragments frags)))

                  (merge a b)))))

(defn- reasoning-item-provider-state
  [item]
  (when-let [state (reasoning-item-state item)]
    {:provider :openai-responses :reasoning-items [state]}))

(declare response-output-tool-calls)

(defn- openai-responses-state
  "Builds the OpenAI Responses preserved-thinking state from the
   response's `:output` array. The result is exposed under
   `:provider-state` for diagnostic / fallback uses; the canonical
   replay path lifts each reasoning item into a `{:type \"thinking\"}`
   block on `:assistant-message` so callers don't have to touch this
   shape directly. Also carries the `function_call` items as `:tool-calls`.
   Only the non-streaming path builds it: a stream delivers every item once
   on `response.output_item.done` and ignores the terminal snapshot."
  [response]
  (let [items
        (vec (keep reasoning-item-state (get response "output")))

        tool-calls
        (response-output-tool-calls response)]

    (when (or (seq items) (seq tool-calls))
      (cond-> {:provider :openai-responses}
        (seq items)
        (assoc :reasoning-items items)

        (seq tool-calls)
        (assoc :tool-calls tool-calls)))))

(defn- normalize-openai-usage
  "Phase A: alias of `usage/openai-canonical`. Kept as a private name
   so the dozens of `:api-usage (normalize-openai-usage ...)` call
   sites can stay one-liners. Every entry point now emits the canonical
   `{:input-tokens TOTAL :input-tokens-details {:regular :cache-write
   :cache-read} ...}` shape."
  [usage]
  (usage/openai-canonical usage))

;; =============================================================================
;; LLM API
;; =============================================================================

;; =============================================================================
;; OpenAI Responses ↔ canonical converters
;;
;; Symmetric pair with the Anthropic converters above; pi-style
;; canonical thinking blocks are the single caller-facing shape, the
;; wire form is API-specific. Reasoning items live as standalone
;; `:input` entries on the wire (NOT inline content) so the message
;; expansion below lifts thinking blocks out of `:content` and
;; positions them right before their parent assistant message.
;; =============================================================================

(defn- responses-reasoning-item->canonical-thinking-block
  "Lifts one OpenAI Responses reasoning item (svar's deduped form, as
   produced by `reasoning-item-state`) into svar's canonical thinking
   block. The full raw item is JSON-encoded under `:thinking-signature`
   so a round-trip can re-emit the exact wire shape - including ids,
   encrypted_content, raw summary parts - byte-for-byte."
  [{:keys [summary-text content-text raw-item] :as item}]
  {:type "thinking"
   :thinking (or summary-text content-text "")
   :thinking-signature (json/write-json-str (or raw-item item))
   :redacted? false})

(defn- normalize-responses-reasoning-id
  "Normalize reasoning item id for Responses replay. nil means non-replayable."
  [id]
  (when id
    (let [id* (normalize-id-part id)]
      ;; Non-rs_ id => reject. Do not invent prefix; encrypted payload may be
      ;; id-bound. Copilot has minted such ids, then rejected replay.
      (when (str/starts-with? id* "rs_") id*))))

(defn- canonical-thinking-block->responses-reasoning-item
  "Decodes a canonical thinking block's `:thinking-signature` back into
   the OpenAI Responses wire-shape map the API expects in `:input`.
   Falls back to a synthesized minimal item if the signature is not
   parseable JSON - keeps round-trips robust without leaking thinking
   content the model would refuse on replay.

   The decoded item's `:id` is normalized to the wire contract
   (`rs_` prefix, `^[A-Za-z0-9_-]{1,64}$`) via
   `normalize-responses-reasoning-id`. Every `:input` item id must satisfy
   the Responses contract: the backend (notably GitHub Copilot / Codex)
   rejects longer or non-`rs_` reasoning ids with HTTP 400 even though it
   sometimes mints them. Invalid explicit ids make the item non-replayable.
   Tool-call ids are already clamped in `normalize-tool-ids`; this covers
   the only other id-bearing input item, the reasoning item.

   This is the REQUEST side, not a response parse: the signature is a string
   svar itself wrote, and the decoded item joins the keyword-keyed `:input`
   vector that `json/write-json-str` re-encodes. Hence `:key-fn keyword` here
   - a provider RESPONSE is never interned (see `http-post!`/`http-get!`)."
  [{:keys [thinking thinking-signature]}]
  (let [item (or (when (and (string? thinking-signature) (not (str/blank? thinking-signature)))
                   (try (json/read-json thinking-signature :key-fn keyword)
                        (catch Exception _ nil)))
                 (when (and (string? thinking) (not (str/blank? thinking)))
                   {:type "reasoning" :summary [{:type "summary_text" :text thinking}]}))]
    (when item
      (if-let [id (:id item)]
        (when-let [id* (normalize-responses-reasoning-id id)]
          (assoc item :id id*))
        item))))

(defn- responses-extract-assistant-message
  "Builds the canonical `:assistant-message` for an OpenAI Responses
   call from a deduped reasoning-items vec plus the visible text. Used
   from both the streaming aggregator and any non-streaming Responses
   extract path so both surfaces produce the same canonical shape."
  [reasoning-items visible-text]
  (let [thinking-blocks
        (mapv responses-reasoning-item->canonical-thinking-block (or reasoning-items []))

        text-blocks
        (when (and (string? visible-text) (not (str/blank? visible-text)))
          [{:type "text" :text visible-text}])

        content
        (vec (concat thinking-blocks text-blocks))]

    (when (seq content) {:role "assistant" :content content})))

(defn- openai-chat-canonical-assistant-message
  "Builds the canonical `:assistant-message` for an OpenAI-compatible
   chat response. When the response carried `reasoning_content`
   (z.ai GLM Preserved Thinking, OpenRouter, etc.) it is captured as a
   canonical thinking block; the same text doubles as the
   `:thinking-signature` because z.ai's preservation contract is
   verbatim text echo with no separate HMAC. Caller appends the
   resulting message to `:messages` on the next call so the wire
   serializer can re-emit `reasoning_content` faithfully.

   Returns nil when there is no usable assistant content - callers
   then skip the replay step."
  [{:keys [content reasoning-content]}]
  (let [text?
        (and (string? content) (not (str/blank? content)))

        rc?
        (and (string? reasoning-content) (not (str/blank? reasoning-content)))]

    (when (or text? rc?)
      (let [thinking-block
            (when rc?
              {:type "thinking"
               :thinking reasoning-content
               :thinking-signature reasoning-content
               :redacted? false})

            text-block
            (when text? {:type "text" :text content})]

        {:role "assistant" :content (vec (keep identity [thinking-block text-block]))}))))

(defn- openai-chat-tool-calls
  "Canonical tool calls from an OpenAI chat-completions `message.tool_calls`."
  [message]
  (->> (get message "tool_calls")
       (keep (fn [tc]
               (let [f (get tc "function")]
                 (when (get f "name")
                   {:id (get tc "id")
                    :name (get f "name")
                    :input (decode-tool-arguments (get f "arguments"))}))))
       vec))

(defn- responses-tool-call-id
  "Canonical id for a Responses `function_call`: the COMPOSITE `call_id|item_id`
   when both are present. The `call_id` pairs the function_call with its
   function_call_output; the `id` (an `fc_…` item id) is what OpenAI pairs with
   the preceding reasoning item — dropping it breaks reasoning-model replay. On
   re-emit `responses-message-input-entries` splits this back into the two wire
   fields. Mirrors pi-ai (`${item.call_id}|${item.id}`)."
  [item]
  (let [c
        (get item "call_id")

        i
        (get item "id")]

    (if (and c i) (str c "|" i) (or c i))))

(defn- response-output-tool-calls
  "Canonical tool calls from an OpenAI Responses `:output` `function_call` items."
  [response]
  (->> (get response "output")
       (keep (fn [item]
               (when (= "function_call" (get item "type"))
                 {:id (responses-tool-call-id item)
                  :name (get item "name")
                  :input (decode-tool-arguments (get item "arguments"))})))
       vec))

(defn- function-call-item->tool-call
  "Canonical tool call from one OpenAI Responses `function_call` output item
   (as delivered complete on `response.output_item.done`)."
  [item]
  (when (= "function_call" (get item "type"))
    {:id (responses-tool-call-id item)
     :name (get item "name")
     :input (decode-tool-arguments (get item "arguments"))}))

(defn- assemble-chat-tool-call-fragments
  "Reassemble streamed OpenAI chat `delta.tool_calls[]` fragments into canonical
   tool calls. Fragments are paired by `:index`; `:id`/`:name` arrive on the
   first fragment, `:arguments` as a string concatenated across fragments.
   A blank `:id`/`:name` on a later fragment (Alibaba compatible-mode sends
   `\"\"`) never overwrites the first one."
  [fragments]
  (->> fragments
       (reduce (fn [acc fragment]
                 (let [id
                       (not-empty (get fragment "id"))

                       f
                       (get fragment "function")

                       tool-name
                       (not-empty (get f "name"))

                       idx
                       (or (get fragment "index") 0)]

                   (cond-> acc
                     id
                     (assoc-in [idx :id] id)

                     tool-name
                     (assoc-in [idx :name] tool-name)

                     true
                     (update-in [idx :arguments] (fnil str "") (or (get f "arguments") "")))))
               (sorted-map))
       (mapv (fn [[_ {:keys [id name arguments]}]]
               {:id id :name name :input (decode-tool-arguments arguments)}))))

(defn- with-tool-use-blocks
  "Append canonical `tool_use` content blocks (built from `tool-calls`) onto a
   canonical assistant message so the calls round-trip into the next request.
   Creates the message when `canonical-msg` is nil (tool-call-only reply)."
  [canonical-msg tool-calls]
  (if (seq tool-calls)
    (update (or canonical-msg {:role "assistant" :content []})
            :content
            (fnil into [])
            (mapv (fn [c]
                    {:type "tool_use" :id (:id c) :name (:name c) :input (:input c)})
                  tool-calls))
    canonical-msg))

(defn- extract-response-data
  "Extracts content, reasoning, and usage data from an OpenAI-compatible
   response envelope. Accepts the map returned by `http-post!`:
     {:parsed <parsed-body> :raw-body <string> :url <str> :status <int>}

   Handles standard chat-completions envelopes, block-array content,
   and Responses-style `:output` fallbacks some gateways only surface on
   the terminal payload.

   Returns: {:content :reasoning :provider-state :assistant-message
             :api-usage :http-response},
   where :http-response is the ORIGINAL envelope preserved so a downstream
   error site (e.g. the empty-content throw in `ask!*`) can attach the
   full raw response to its ex-data for triage. Callers that only want the
   content/reasoning can just destructure the three leaf keys.

   `:assistant-message` is populated when the response carried a
   server-issued preserved-reasoning channel (e.g. z.ai GLM
   `reasoning_content`, OpenAI Responses reasoning items). Append it
   to `:messages` on the next call to keep the thinking session
   active."
  [envelope]
  (let [response
        (:parsed envelope)

        message
        (get-in response ["choices" 0 "message"])

        raw-content
        (get message "content")

        message-reasoning-content
        (get message "reasoning_content")

        ;; A Responses envelope echoes the REQUEST's reasoning config under
        ;; `reasoning` ({"effort" "high" "summary" "detailed"}); its reasoning
        ;; TEXT rides `output` reasoning items alone, the same split openai/codex
        ;; parses. Reading the echo made the literal setting the model's thinking.
        responses-envelope?
        (or (contains? response "output") (= "response" (get response "object")))

        raw-reasoning
        (or message-reasoning-content
            (get message "reasoning")
            (get message "reasoning_text")
            (get message "reasoning_summary")
            (when-not responses-envelope? (get response "reasoning"))
            (get response "reasoning_text")
            (get response "reasoning_summary"))

        block-content
        (when (sequential? raw-content) (content-blocks-text raw-content))

        block-reasoning
        (when (sequential? raw-content) (reasoning-blocks-text raw-content))

        fallback-content
        (response-output-text response)

        fallback-reasoning
        (response-output-reasoning response)

        provider-state
        (openai-responses-state response)

        content
        (cond (string? raw-content) raw-content
              (not (str/blank? (or block-content ""))) block-content
              (not (str/blank? (or fallback-content ""))) fallback-content
              :else nil)

        reasoning
        (or (reasoning-part-text raw-reasoning)
            block-reasoning
            (when-not (str/blank? fallback-reasoning) fallback-reasoning))

        ;; Two extract paths share this fn: chat-completions (z.ai
        ;; GLM, OpenRouter, plain OpenAI Chat - use
        ;; `openai-chat-canonical-assistant-message`) and OpenAI
        ;; Responses (rich `:output` array with reasoning items - use
        ;; `responses-extract-assistant-message`). Provider-state
        ;; presence picks the Responses path so we don't double-build
        ;; on chat-completions where it stays nil.
        ;; Native tool calls: chat puts them on `message.tool_calls`, Responses
        ;; emits `function_call` items in `:output`. Either is empty on the
        ;; other wire, so the concat is safe.
        tool-calls
        (vec (concat (openai-chat-tool-calls message) (response-output-tool-calls response)))

        canonical-msg
        (or (when provider-state
              (responses-extract-assistant-message (:reasoning-items provider-state) content))
            (openai-chat-canonical-assistant-message {:content content
                                                      :reasoning-content
                                                      (when (string? message-reasoning-content)
                                                        message-reasoning-content)}))

        ;; tool_use blocks must ride the canonical assistant message so they
        ;; replay into the next request (chat → message.tool_calls;
        ;; responses → function_call input items).
        canonical-msg
        (with-tool-use-blocks canonical-msg tool-calls)]

    (cond-> {:content content
             :reasoning reasoning
             :provider-state provider-state
             :api-usage (normalize-openai-usage (get response "usage"))
             :http-response envelope}
      (seq tool-calls)
      (assoc :tool-calls tool-calls)

      canonical-msg
      (assoc :assistant-message canonical-msg))))

(defn- responses-text-content
  [content]
  (cond (string? content) content
        (sequential? content) (->> content
                                   (keep (fn [block]
                                           (cond (string? block) block
                                                 (= "text" (:type block)) (:text block)
                                                 (= "input_text" (:type block)) (:text block)
                                                 (= "output_text" (:type block)) (:text block)
                                                 :else nil)))
                                   (str/join "\n"))
        :else (str content)))

(defn- gpt-5-6-or-later?
  "True for OpenAI GPT model names whose explicit prompt-cache breakpoint
   contract is at least GPT-5.6. Provider-qualified names are accepted."
  [model]
  (when-let [[_ major minor] (re-find #"(?i)(?:^|/)gpt-(\d+)\.(\d+)(?:$|[-.])" (str model))]
    (not (neg? (compare [(parse-long major) (parse-long minor)] [5 6])))))

(defn- gpt-6-2-or-later?
  "True for OpenAI GPT model names from GPT-6.2 on, whose Responses API appends top-level
   `instructions` after the input. Provider-qualified names are accepted."
  [model]
  (when-let [[_ major minor] (re-find #"(?i)(?:^|/)gpt-(\d+)(?:\.(\d+))?(?:$|[-.])" (str model))]
    (not (neg? (compare [(parse-long major)
                         (or (some-> minor
                                     parse-long)
                             0)]
                        [6 2])))))

(defn- responses-explicit-cache-endpoint?
  "True when a Responses endpoint accepts explicit `prompt_cache_breakpoint`
   markers. The ChatGPT Codex backend does NOT: it answers HTTP 400
   `prompt_cache_breakpoint is not supported on this model`, and the Codex client
   itself never sends the field - there `prompt_cache_key` plus the implicit
   prefix IS the whole cache contract. Public `api.openai.com` keeps the markers."
  [provider-id base-url]
  (not (or (= :openai-codex provider-id) (str/includes? (str base-url) "chatgpt.com/backend-api"))))

(defn- responses-explicit-cache?
  "THE gate for explicit `prompt_cache_breakpoint` markers on a Responses call:
   an endpoint that takes the field at all, and a host that has not already
   refused it. The stateless funnel and a session's delta input both decide
   through this, so the two never disagree about one turn's wire shape."
  [provider-id base-url]
  (and (responses-explicit-cache-endpoint? provider-id base-url)
       (not (failure/explicit-cache-refused-host? base-url))))

(def ^:private OPENAI_EXPLICIT_CACHE_BREAKPOINT {:mode "explicit"})

(defn- responses-cacheable-input-block?
  "True when `block` can carry a Responses `prompt_cache_breakpoint`."
  [role block]
  (and (not= role "assistant")
       (contains? #{"text" "input_text" "image_url" "input_image" "tool_result"} (:type block))))

(defn- tag-last-responses-cacheable-block
  "Tag the last cacheable input block in one canonical message."
  [{:keys [role content] :as message}]
  (let [blocks
        (vec (normalize-content content))

        idx
        (last (keep-indexed (fn [i block]
                              (when (responses-cacheable-input-block? role block) i))
                            blocks))]

    (if (some? idx) (assoc message :content (update blocks idx assoc :svar/cache true)) message)))

(defn- add-rolling-responses-cache-breakpoint
  "Mark the input boundary immediately before the latest input boundary.

   GPT-5.6 writes an implicit cache entry at the latest user/tool message but,
   on a later request with appended context, does not fall back to that older
   unmarked prefix. Re-marking the previous boundary makes the prior entry
   eligible for an exact read while the new implicit boundary writes the
   growing conversation for the following request."
  [messages]
  (let [eligible
        (keep-indexed
          (fn [i {:keys [role content]}]
            (when (some #(responses-cacheable-input-block? role %) (normalize-content content)) i))
          messages)

        previous
        (some-> eligible
                butlast
                last)]

    (cond-> messages
      (some? previous)
      (update previous tag-last-responses-cacheable-block))))

(defn- responses-wire-cache-breakpoint
  [explicit-cache? block]
  (when (and explicit-cache? (:svar/cache block)) OPENAI_EXPLICIT_CACHE_BREAKPOINT))

(defn- responses-content-blocks
  [role content explicit-cache?]
  (let [text-type (if (= role "assistant") "output_text" "input_text")]
    (cond (string? content) [{:type text-type :text content}]
          (sequential? content)
          (->> content
               (keep (fn [block]
                       (cond (string? block) {:type text-type :text block}
                             (contains? #{"text" "input_text" "output_text"} (:type block))
                             (cond-> {:type text-type :text (:text block)}
                               (and (= text-type "input_text")
                                    (responses-wire-cache-breakpoint explicit-cache? block))
                               (assoc :prompt_cache_breakpoint OPENAI_EXPLICIT_CACHE_BREAKPOINT))
                             (= "image_url" (:type block))
                             (when-let [url (get-in block [:image_url :url])]
                               (cond-> {:type "input_image" :image_url url}
                                 (responses-wire-cache-breakpoint explicit-cache? block)
                                 (assoc :prompt_cache_breakpoint OPENAI_EXPLICIT_CACHE_BREAKPOINT)))
                             :else nil)))
               vec)
          :else [{:type text-type :text (str content)}])))

(defn- normalize-text-verbosity
  [v]
  (let [raw
        (cond (keyword? v) (name v)
              (string? v) v
              :else nil)

        s
        (some-> raw
                str/trim
                str/lower-case)]

    (case s
      ("low" "medium" "high")
      s

      nil)))

(defn- response-format->text-format
  [response-format]
  (when response-format
    (case (:type response-format)
      "json_object"
      {:type "json_object"}

      "json_schema"
      {:type "json_schema"
       :name (:name response-format)
       :schema (:schema response-format)
       :strict (:strict response-format)}

      nil)))

(defn- tool-result-text
  "Normalize a canonical `tool_result` block's `:content` to a string for the
   OpenAI wires (chat `role:tool` content / responses `function_call_output`)."
  [content]
  (if (string? content) content (responses-text-content content)))

(defn- responses-message-input-entries
  "Expands one canonical message into the OpenAI Responses `:input` entries it
   generates:
     - assistant thinking blocks → standalone `reasoning` items (before msg)
     - assistant `tool_use` blocks → `function_call` items
     - user `tool_result` blocks → `function_call_output` items
     - remaining text/image blocks → the message entry
   System messages are filtered out upstream; user/assistant/developer only."
  ([message] (responses-message-input-entries message false))
  ([{:keys [role content]} explicit-cache?]
   (let [normalized
         (normalize-content content)

         assistant?
         (= role "assistant")

         tool-use?
         #(= "tool_use" (:type %))

         tool-result?
         #(= "tool_result" (:type %))

         thinking-blocks
         (when assistant? (filterv canonical-thinking-block? normalized))

         tool-use-blocks
         (filterv tool-use? normalized)

         tool-result-blocks
         (filterv tool-result? normalized)

         rest-blocks
         (filterv #(not (or (canonical-thinking-block? %) (tool-use? %) (tool-result? %)))
           normalized)

         reasoning-items
         (when assistant?
           (vec (keep canonical-thinking-block->responses-reasoning-item thinking-blocks)))

         ;; The canonical id is the COMPOSITE `call_id|item_id` (see
         ;; `responses-tool-call-id`). Split it back into the two wire fields:
         ;; the function_call carries BOTH `id` (the `fc_…` item id OpenAI pairs
         ;; with the reasoning item) and `call_id`; the function_call_output and
         ;; the reasoning↔call pairing both key on `call_id`.
         fn-call-items
         (mapv (fn [b]
                 (let [[call-id item-id] (str/split (str (:id b)) #"\|" 2)]
                   (cond-> {:type "function_call"
                            :call_id call-id
                            :name (:name b)
                            :arguments (json/write-json-str (or (:input b) {}))}
                     ;; every :input item id must be <=64 chars
                     ;; (Responses/Copilot reject longer, HTTP 400)
                     (not (str/blank? item-id))
                     (assoc :id (normalize-id-part item-id)))))
               tool-use-blocks)

         fn-output-items
         (mapv (fn [b]
                 (let [text (tool-result-text (:content b))]
                   {:type "function_call_output"
                    :call_id (first (str/split (str (:tool_use_id b)) #"\|" 2))
                    :output (if (responses-wire-cache-breakpoint explicit-cache? b)
                              [{:type "input_text"
                                :text text
                                :prompt_cache_breakpoint OPENAI_EXPLICIT_CACHE_BREAKPOINT}]
                              text)}))
               tool-result-blocks)

         ;; `:type "message"` is REQUIRED on a Responses input message item.
         ;; The public OpenAI `/v1/responses` API defaults a typeless item to
         ;; "message", but the ChatGPT Codex backend
         ;; (`chatgpt.com/backend-api/codex/responses`) validates strictly and
         ;; rejects a typeless item with HTTP 400 `{"detail":"Unsupported
         ;; content type"}`. function_call / function_call_output / reasoning
         ;; items already carry their `:type`; the message entry must too.
         message-entry
         (when (seq rest-blocks)
           {:type "message"
            :role (case role
                    ("assistant" "developer")
                    role

                    "user")
            :content (responses-content-blocks role rest-blocks explicit-cache?)})]

     (vec (concat reasoning-items
                  (when message-entry [message-entry])
                  fn-call-items
                  fn-output-items)))))

;; ── Stateless replay (server-minted item ids) ──────────────────────────────
;; The OpenAI Responses wire lets the CLIENT replay items the SERVER minted:
;; a `reasoning` item's `rs_…` id + `encrypted_content`, and a `function_call`
;; item's `fc_…` id. Public OpenAI resolves those ids anywhere. A gateway that
;; load-balances across several backends does NOT: LiteLLM in front of two
;; Azure OpenAI resources answers the replay with HTTP 400 "The requested item
;; was created under a different Azure OpenAI resource", and every retry lands
;; on another replica and fails identically (Blockether/vis#59).
;;
;; The fix is to stop sending what that endpoint cannot resolve. `call_id` is
;; CLIENT-visible pairing and always stays; only the server-owned ids and the
;; encrypted reasoning payload go. Turn it on per provider with
;; `:stateless-items? true` (vis: `is_stateless: true`), or let the first such
;; 400 mark the host and self-heal on the spot.

;; The host registry and the retry verdict live in `failure` — this namespace
;; only reshapes the payload (`strip-server-item-ids`).

(defn- strip-server-item-ids
  "Drop every SERVER-minted id from a Responses `:input` vector: the `id` of a
   `reasoning` item (plus its `encrypted_content`, which is resource-bound too)
   and the `id` — never the `call_id` — of a `function_call` item. A reasoning
   item left with no summary and no content carries nothing the model can use,
   so it is dropped rather than sent empty."
  [input]
  (into []
        (keep (fn [item]
                (if (= "reasoning" (:type item))
                  (let [item* (dissoc item :id :encrypted_content)]
                    (when (or (seq (:summary item*)) (seq (:content item*))) item*))
                  (dissoc item :id))))
        input))

(defn- responses-build-options
  [base-url {:keys [provider-id stateless-items?]}]
  {:stateless-items? (boolean (or stateless-items? (failure/stateless-items-host? base-url)))
   :explicit-cache? (responses-explicit-cache? provider-id base-url)})

(defn- responses-message-roles
  "Keep the first system message for Responses `instructions` and turn each later system
   message into a `developer` input message in place, as Codex sends only its base
   instructions. The ChatGPT backend reuses no prompt cache when `instructions` differ, so
   a system block that names one session must not join them. From GPT-6.2 the API appends
   `instructions` after the input, where no cached prefix can reach them, so every system
   message becomes a `developer` input message and the first one leads the input."
  [messages model]
  (let [i (when-not (gpt-6-2-or-later? model)
            (first (keep-indexed #(when (= "system" (:role %2)) %1) messages)))]
    (into []
          (map-indexed (fn [j m]
                         (cond-> m
                           (and (not= i j) (= "system" (:role m)))
                           (assoc :role "developer"))))
          messages)))

(defn- build-openai-responses-request-body
  ([messages model extra-body] (build-openai-responses-request-body messages model extra-body nil))
  ([messages model extra-body {:keys [stateless-items? explicit-cache?] :or {explicit-cache? true}}]
   (let [messages
         (responses-message-roles (sanitize-replayed-messages messages model true) model)

         ;; A breakpoint is a property of the ENDPOINT as much as of the model,
         ;; so the caller can switch the markers off for a backend that refuses
         ;; the field even though the model name is GPT-5.6 or later.
         explicit-cache?
         (and explicit-cache? (gpt-5-6-or-later? model))

         messages
         (cond-> messages
           explicit-cache?
           add-rolling-responses-cache-breakpoint)

         [tools tool-choice extra-body]
         (extra-body-tools extra-body)

         system-text
         (some->> messages
                  (some #(when (= "system" (:role %)) %))
                  :content
                  responses-text-content)

         ;; Canonical thinking blocks live inline on assistant messages.
         ;; Each one is hoisted out as a `reasoning` input entry placed
         ;; right before its parent message - the OpenAI Responses API
         ;; pairs reasoning items with the assistant turn that produced
         ;; them by ordering, not by id, so positional faithfulness here
         ;; is what keeps the thinking session valid.
         input
         (cond-> (->> messages
                      (remove #(= "system" (:role %)))
                      (mapcat #(responses-message-input-entries % explicit-cache?))
                      vec)
           stateless-items?
           strip-server-item-ids)

         effort
         (:reasoning_effort extra-body)

         text-format
         (or (get-in extra-body [:text :format])
             (response-format->text-format (:response_format extra-body)))

         text-verbosity
         (or (normalize-text-verbosity (:verbosity extra-body))
             (normalize-text-verbosity (get-in extra-body [:text :verbosity])))

         max-output-tokens
         (or (:max_output_tokens extra-body) (:max_tokens extra-body))

         base-extra
         (dissoc extra-body
           :reasoning_effort
           :response_format
           :verbosity
           :provider-state
           :max_tokens
           :max_output_tokens)

         reasoning
         (cond-> (:reasoning base-extra)
           effort
           (assoc :effort effort))

         base-extra*
         (dissoc base-extra :reasoning)

         text
         (cond-> (or (:text base-extra) {})
           text-verbosity
           (assoc :verbosity text-verbosity)

           text-format
           (assoc :format text-format))]

     (cond-> {:model model :input input}
       (not (str/blank? system-text))
       (assoc :instructions system-text)

       max-output-tokens
       (assoc :max_output_tokens max-output-tokens)

       (seq reasoning)
       (assoc :reasoning reasoning)

       (seq text)
       (assoc :text text)

       (seq tools)
       (assoc :tools (tools->wire :openai-compatible-responses tools))

       (and (seq tools) tool-choice)
       (assoc :tool_choice (tool-choice->wire :openai-compatible-responses tool-choice))

       (seq (dissoc base-extra* :text))
       (merge (dissoc base-extra* :text))))))

(defn- responses-accounting
  "Count the same prepared Responses projection as transport. Other wires retain
   their existing local estimate/provider-counter policy."
  [messages model {:keys [api-style base-url extra-body] :as opts}]
  (when (= :openai-compatible-responses api-style)
    (router/responses-request-accounting model
                                         (build-openai-responses-request-body
                                           messages
                                           model
                                           extra-body
                                           (responses-build-options base-url opts))
                                         (select-keys opts [:tokenizer]))))

;; ---------------------------------------------------------------------------
;; Google Gemini wire — generateContent / streamGenerateContent
;; ---------------------------------------------------------------------------
;;
;; Native Gemini (NOT the OpenAI-compat shim): messages → `contents`
;; (role user|model, `parts`), system → `systemInstruction`, tools →
;; `tools[].functionDeclarations`, a tool call → a `functionCall` part, a tool
;; result → a `functionResponse` part. Gemini pairs a response to its call by
;; NAME (there is no call-id on the wire), so the round-trip resolves each
;; canonical `tool_result`'s function name from the preceding `tool_use` by id.

(defn- gemini-tool-decls
  [tools]
  [{:functionDeclarations (mapv (fn [{:keys [name description schema]}]
                                  (cond-> {:name name :parameters (or schema EMPTY_TOOL_SCHEMA)}
                                    description
                                    (assoc :description description)))
                                tools)}])

(defn- gemini-tool-config
  [tool-choice]
  (let [named (cond (map? tool-choice) (:name tool-choice)
                    (string? tool-choice) tool-choice
                    :else nil)]
    {:functionCallingConfig (cond named {:mode "ANY" :allowedFunctionNames [named]}
                                  (= :required tool-choice) {:mode "ANY"}
                                  (= :none tool-choice) {:mode "NONE"}
                                  :else {:mode "AUTO"})}))

(defn- gemini-part-text
  "Text of one CANONICAL (request-side) part: svar-authored, keyword-keyed."
  [part]
  (cond (string? part) part
        (string? (:text part)) (:text part)
        :else nil))

(defn- gemini-wire-part-text
  "Text of one Gemini RESPONSE part. A response is model-authored JSON, so its
   keys stay the strings the wire delivered - svar never interns them."
  [part]
  (cond (string? part) part
        (string? (get part "text")) (get part "text")
        :else nil))

(def ^:private GEMINI_SKIP_SIGNATURE
  "Gemini's documented `thoughtSignature` for a function call that has no
   signature of its own, for example history from another model."
  "skip_thought_signature_validator")

(defn- non-blank-string [s] (when (and (string? s) (not (str/blank? s))) s))

(defn- canonical-block->gemini-part
  "One non-thinking canonical block → one Gemini part, or nil."
  [b id->name]
  (case (:type b)
    "text"
    (when-not (str/blank? (:text b)) {:text (:text b)})

    ;; The wire `id` pairs a call to its response; Claude on Cloud Code requires it.
    "tool_use"
    {:functionCall (cond-> {:name (:name b) :args (or (:input b) {})}
                     (:id b)
                     (assoc :id (:id b)))}

    ;; Gemini's functionResponse `:response` is a STRUCTURED error
    ;; channel: newer models (Gemini 3) require `{:output v}` for
    ;; success and `{:error v}` for failures, and REJECT the legacy
    ;; `{:result v}` shape. Key on the canonical `:is_error` flag.
    "tool_result"
    {:functionResponse (cond-> {:name (or (id->name (:tool_use_id b)) (:tool_use_id b))
                                :response (if (:is_error b)
                                            {:error (tool-result-text (:content b))}
                                            {:output (tool-result-text (:content b))})}
                         (:tool_use_id b)
                         (assoc :id (:tool_use_id b)))}

    (when (:text b) {:text (:text b)})))

(defn- with-gemini-call-signature
  "Gemini 3 rejects a model turn whose first functionCall has no
   thoughtSignature. That call gets the documented skip value when it kept none."
  [parts]
  (let [idx (first (keep-indexed (fn [i p]
                                   (when (:functionCall p) i))
                                 parts))]
    (if (and idx (not (get-in parts [idx :thoughtSignature])))
      (assoc-in parts [idx :thoughtSignature] GEMINI_SKIP_SIGNATURE)
      parts)))

(defn- canonical->gemini-parts
  "One canonical content vec → Gemini `parts`. `id->name` resolves a
   tool_result's function name from the tool_use it answers.

   Gemini signatures live in canonical thinking blocks (see
   `gemini-part->canonical-blocks`): signed thought text replays as a
   `thought` part, and a signed block with blank thinking puts its
   `thoughtSignature` on the next part. Unsigned thinking is not replayed."
  [blocks id->name]
  (let [{:keys [parts pending]}
        (reduce (fn [{:keys [parts pending] :as acc} b]
                  (if (= "thinking" (:type b))
                    (let [sig (non-blank-string (:thinking-signature b))]
                      (cond (nil? sig) acc
                            (str/blank? (:thinking b)) (assoc acc :pending sig)
                            :else (update
                                    acc
                                    :parts
                                    conj
                                    {:text (:thinking b) :thought true :thoughtSignature sig})))
                    (if-let [part (canonical-block->gemini-part b id->name)]
                      {:parts (conj parts
                                    (cond-> part
                                      pending
                                      (assoc :thoughtSignature pending)))
                       :pending nil}
                      acc)))
                {:parts [] :pending nil}
                blocks)]
    (cond-> parts
      pending
      (conj {:text "" :thoughtSignature pending}))))

(defn- gemini-contents
  "Canonical messages → `[system-instruction contents]`. System messages fold
   into `systemInstruction`; assistant→\"model\", everything else→\"user\"."
  [messages]
  (let [sys
        (->> messages
             (filter #(= "system"
                         (some-> (:role %)
                                 name)))
             (mapcat #(normalize-content (:content %)))
             (keep gemini-part-text)
             (remove str/blank?)
             (str/join "\n\n"))

        id->name
        (into {}
              (for [m
                    messages

                    b
                    (normalize-content (:content m))

                    :when (= "tool_use" (:type b))]

                [(:id b) (:name b)]))

        contents
        (->> messages
             (remove #(= "system"
                         (some-> (:role %)
                                 name)))
             (keep (fn [{:keys [role content]}]
                     (let [model?
                           (= "assistant"
                              (some-> role
                                      name))

                           parts
                           (cond-> (canonical->gemini-parts (normalize-content content) id->name)
                             model?
                             with-gemini-call-signature)]

                       (when (seq parts) {:role (if model? "model" "user") :parts parts}))))
             vec)]

    [(when-not (str/blank? sys) {:parts [{:text sys}]}) contents]))

(defn- build-gemini-request-body
  [messages _model extra-body]
  (let [[tools tool-choice extra-body]
        (extra-body-tools extra-body)

        [sys-instr contents]
        (gemini-contents messages)

        max-out
        (or (:max_output_tokens extra-body) (:max_tokens extra-body))

        gen-config
        (cond-> {}
          max-out
          (assoc :maxOutputTokens max-out)

          (:temperature extra-body)
          (assoc :temperature (:temperature extra-body))

          (:thinkingConfig extra-body)
          (assoc :thinkingConfig (:thinkingConfig extra-body)))

        base-extra
        (dissoc extra-body
          :max_tokens
          :max_output_tokens
          :temperature
          :thinkingConfig
          :reasoning_effort
          :reasoning
          :response_format
          :stream_options
          :prompt_cache_key)]

    (cond-> {:contents contents}
      sys-instr
      (assoc :systemInstruction sys-instr)

      (seq tools)
      (assoc :tools (gemini-tool-decls tools))

      (and (seq tools) tool-choice)
      (assoc :toolConfig (gemini-tool-config tool-choice))

      (seq gen-config)
      (assoc :generationConfig gen-config)

      (seq base-extra)
      (merge base-extra))))

(defn- gemini-candidate-parts [response] (get-in response ["candidates" 0 "content" "parts"]))

(defn- gemini-tool-call
  "Canonical tool call from the Gemini `functionCall` part at `idx`. The wire
   `id` when present (Claude on Cloud Code sends one), else a unique name+index id."
  [idx part]
  (when-let [fc (get part "functionCall")]
    {:id (or (non-blank-string (get fc "id")) (str "gemini-" (get fc "name") "-" idx))
     :name (get fc "name")
     :input (decode-tool-arguments (get fc "args"))}))

(defn- gemini-tool-calls [parts] (vec (keep-indexed gemini-tool-call parts)))

(defn- gemini-visible-text
  [parts]
  (->> parts
       (remove #(get % "functionCall"))
       (remove #(get % "thought"))
       (keep gemini-wire-part-text)
       (remove str/blank?)
       (str/join "")))

(defn- gemini-part->canonical-blocks
  "Canonical blocks for the Gemini response part at `idx`, in wire order.
   Gemini requires each `thoughtSignature` back on the same part, so a
   signature is kept in a canonical thinking block: on a thought part it signs
   that thinking; on another part it is a blank-thinking block placed just
   before the block of that part. Cross-model replay then drops every Gemini
   signature with the rest of the foreign thinking."
  [idx part]
  (let [sig
        (non-blank-string (get part "thoughtSignature"))

        text
        (gemini-wire-part-text part)

        signature-block
        {:type "thinking" :thinking "" :thinking-signature sig}

        block
        (cond (get part "functionCall") (let [{:keys [id name input]} (gemini-tool-call idx part)]
                                          {:type "tool_use" :id id :name name :input input})
              (str/blank? text) nil
              :else {:type "text" :text text})]

    (cond (get part "thought") (when (or sig (not (str/blank? text)))
                                 [(cond-> {:type "thinking" :thinking (or text "")}
                                    sig
                                    (assoc :thinking-signature sig))])
          sig (cond-> [signature-block]
                block
                (conj block))
          block [block]
          :else nil)))

(defn- gemini-canonical-assistant-message
  [parts]
  (let [content (into [] (comp (map-indexed gemini-part->canonical-blocks) cat) parts)]
    (when (seq content) {:role "assistant" :content content})))

(defn- extract-gemini-response-data
  [envelope]
  (let [response
        (:parsed envelope)

        parts
        (gemini-candidate-parts response)

        text
        (gemini-visible-text parts)

        thoughts
        (->> parts
             (filter #(get % "thought"))
             (keep gemini-wire-part-text)
             (remove str/blank?)
             (str/join "\n"))

        tool-calls
        (gemini-tool-calls parts)

        canonical-msg
        (gemini-canonical-assistant-message parts)]

    (cond-> {:content (when-not (str/blank? text) text)
             :reasoning (when-not (str/blank? thoughts) thoughts)
             :api-usage (usage/gemini-canonical (get response "usageMetadata"))
             :http-response envelope}
      (seq tool-calls)
      (assoc :tool-calls tool-calls)

      canonical-msg
      (assoc :assistant-message canonical-msg))))

(defn- openai-chat-split-thinking
  "Splits a normalized canonical content vec into `[thinking-blocks
   non-thinking-blocks]`. OpenAI-style chat completions (z.ai included)
   carry preserved reasoning under a per-message `reasoning_content`
   string, not as inline content blocks - so we hoist the canonical
   thinking blocks out of the wire content and emit their text under
   the dedicated field instead."
  [blocks]
  [(filterv canonical-thinking-block? blocks)
   (filterv (complement canonical-thinking-block?) blocks)])

(defn- openai-chat-reasoning-content
  "Concatenates the reasoning text of every canonical thinking block on
   the message, in order, into the single string that z.ai / OpenRouter
   expect under `reasoning_content`.

   The `:thinking-signature` slot is used ONLY when it equals the
   visible `:thinking` — that identity is z.ai's own capture shape
   (exact-text echo contract, both fields get the same provider-issued
   text). For FOREIGN-born blocks the signature is an opaque payload
   that must never ride a chat wire as text: Anthropic's HMAC base64
   (leaked as visible 'reasoning' when a mid-session provider fallback
   re-routed Anthropic blocks to GLM — the blob then echoes back as
   reasoning_content and renders in the client as thinking), OpenAI
   Responses' JSON reasoning item, and Anthropic redacted-thinking's
   ENCRYPTED data (never to be sent to a third-party provider at all).
   Those replay their visible `:thinking` text instead; redacted blocks
   are dropped."
  [thinking-blocks]
  (let [parts (->> thinking-blocks
                   (map (fn [{:keys [thinking-signature thinking redacted?]}]
                          (cond redacted? nil
                                (and (string? thinking-signature) (= thinking-signature thinking))
                                thinking-signature
                                :else thinking)))
                   (remove str/blank?))]
    (when (seq parts) (str/join "\n" parts))))

(defn- echo-reasoning-disabled?
  "Read once at request-build time. When `SVAR_DISABLE_REASONING_ECHO`
   env is set to a truthy value (\"1\", \"true\", \"yes\"), svar drops the
   client-side `reasoning_content` echo entirely — prior assistant
   thinking is stripped from the wire body, and nothing is hoisted into
   the `reasoning_content` field.

   Intended for **debugging only**. Empirical A/B sweep on Z.ai
   coding plan / GLM-5.1 (vis E2E-C, n=3 per condition):
     :all (default)  6.67 iter mean, 5,624 thinking chars mean
     :none           7.00 iter mean, 6,622 thinking chars mean
   = no measurable speed-up from disabling echo (within variance), and
   ~15% MORE thinking compute per run because the model re-derives
   context every turn instead of carrying it forward. Keep `:all` on
   in production; flip the flag only when you need to bisect a model
   regression that you suspect involves stale carryover.

   Earlier experiments also tried a `SVAR_REASONING_ECHO_LAST_N=K`
   partial-echo knob (\"keep only last N thinking turns\"). It made
   things WORSE — a chopped reasoning chain confused the model more
   than either full echo or no echo (E2E-C / GLM-5.1: last-1 = 14
   iter, last-2 = 10 iter, last-3 = 8 iter, full = 6-8 iter). The
   knob was removed; do not reintroduce."
  []
  (boolean (when-let [v (System/getenv "SVAR_DISABLE_REASONING_ECHO")]
             (contains? #{"1" "true" "yes" "on"} (str/lower-case v)))))

(defn- build-request-body
  "Builds the request body for an OpenAI-compatible chat completion API.

   Multi-block content (`{:type \"text\" :text ...}` arrays, image blocks)
   passes through unchanged. svar-internal markers like `:svar/cache`
   are stripped - OpenAI implicit caching benefits from a stable prefix
   without any client signal.

   Canonical `{:type \"thinking\"}` blocks on assistant messages are
   hoisted out of `:content` and re-emitted under the dedicated
   `:reasoning_content` field so providers that speak the
   preserved-thinking convention (z.ai GLM, OpenRouter) keep the
   model's thinking session active across calls.

   ESCAPE HATCH: setting `SVAR_DISABLE_REASONING_ECHO=1` skips the
   thinking-block hoisting entirely — prior reasoning is dropped from
   the wire, useful when comparing weaker reasoning models with vs
   without preserved thinking (a glm-5.1 turn carrying 5K tokens of its
   own stale rumination drifts; the same turn without echo stays
   focused).

   Params:
   `messages` - Vector. Chat messages.
   `model` - String. Model name.
   `extra-body` - Map, optional. Additional params to merge into the request body
                  (e.g. {:reasoning_effort \"medium\"} for reasoning-capable providers)."
  ([messages model] (build-request-body messages model nil))
  ([messages model extra-body]
   ;; Issue #152: the chat/completions wire carries ONE id per call and caps it
   ;; at 64 chars — preserving the Responses composite `call_id|item_id` is
   ;; correct only on /v1/responses, so collapse it for this dialect.
   (let [messages
         (sanitize-replayed-messages messages model false)

         [tools tool-choice extra-body]
         (extra-body-tools extra-body)

         echo-off?
         (echo-reasoning-disabled?)

         tool-use?
         #(= "tool_use" (:type %))

         tool-result?
         #(= "tool_result" (:type %))

         ;; One canonical message can expand to MULTIPLE wire messages: a user
         ;; message carrying `tool_result` blocks emits a `{:role "tool"}`
         ;; message per result (and is dropped entirely when it held nothing
         ;; else). Assistant `tool_use` blocks hoist to message-level
         ;; `:tool_calls`, mirroring the `reasoning_content` hoist.
         processed
         (vec
           (mapcat
             (fn [{:keys [role content] :as m}]
               (let [normalized
                     (normalize-content content)

                     assistant?
                     (= role "assistant")

                     [thinking-blocks non-thinking]
                     (if assistant? (openai-chat-split-thinking normalized) [nil normalized])

                     tool-use-blocks
                     (filterv tool-use? non-thinking)

                     tool-result-blocks
                     (filterv tool-result? non-thinking)

                     rest-blocks
                     (filterv #(not (or (tool-use? %) (tool-result? %))) non-thinking)

                     reasoning-content
                     (when (and (not echo-off?) (seq thinking-blocks))
                       (openai-chat-reasoning-content thinking-blocks))

                     tool-calls
                     (when (seq tool-use-blocks)
                       (mapv (fn [b]
                               {:id (normalize-tool-call-id (:id b) false)
                                :type "function"
                                :function {:name (:name b)
                                           :arguments (json/write-json-str (or (:input b) {}))}})
                             tool-use-blocks))

                     base
                     (-> m
                         (dissoc :content :model)
                         (assoc :content (openai-content rest-blocks))
                         (cond->
                           (= role "system")
                           (assoc :role "system")))

                     base
                     (cond-> base
                       reasoning-content
                       (assoc :reasoning_content reasoning-content)

                       (seq tool-calls)
                       (assoc :tool_calls tool-calls))

                     ;; Keep the base message unless it's a pure
                     ;; tool_result carrier (no text, no tool_calls,
                     ;; no reasoning) — an empty user message is a
                     ;; 400 on every OpenAI-compatible endpoint.
                     keep-base?
                     (or (seq rest-blocks) (seq tool-calls) reasoning-content)

                     tool-msgs
                     (mapv (fn [b]
                             {:role "tool"
                              :tool_call_id (normalize-tool-call-id (:tool_use_id b) false)
                              :content (tool-result-text (:content b))})
                           tool-result-blocks)]

                 (vec (concat (when keep-base? [base]) tool-msgs))))
             messages))]

     (cond-> {:model model :messages processed}
       (seq tools)
       (assoc :tools (tools->wire :openai-compatible-chat tools))

       (and (seq tools) tool-choice)
       (assoc :tool_choice (tool-choice->wire :openai-compatible-chat tool-choice))

       (seq extra-body)
       (merge extra-body)))))

(defn- sanitize-messages-for-logging
  "Removes base64 image data from messages for safe logging.

   Replaces large base64 strings with placeholder to avoid huge log entries.

   Params:
   `messages` - Vector. Chat messages.

   Returns:
   Vector. Messages with base64 data replaced by placeholder."
  [messages]
  (mapv (fn [msg]
          (if (vector? (:content msg))
            ;; Multimodal content - filter out image data
            (update msg
                    :content
                    (fn [content-blocks]
                      (mapv (fn [block]
                              (if (= "image_url" (:type block))
                                ;; Replace base64 data with placeholder
                                (let [url (get-in block [:image_url :url] "")]
                                  (if (str/starts-with? url "data:")
                                    (assoc-in block
                                      [:image_url :url]
                                      (str (first (str/split url #",")) ",<BASE64_DATA_TRUNCATED>"))
                                    block))
                                block))
                            content-blocks)))
            ;; Text-only content - pass through
            msg))
        messages))

(def ^:private API_KEY_ERROR_PATTERNS
  "Known error patterns that indicate API key configuration issues."
  [{:pattern #"(?i)no.connected.db"
    :message "API key is invalid or not configured. Check your API key."}
   {:pattern #"(?i)invalid.api.key" :message "API key is invalid. Check your API key."}
   {:pattern #"(?i)authentication|unauthorized|api.key"
    :message "API authentication failed. Check your API key."}])

(defn- detect-api-key-error
  "Checks if an error response indicates an API key configuration issue."
  [response-body]
  (when response-body
    (some (fn [{:keys [pattern message]}]
            (when (re-find pattern response-body) message))
          API_KEY_ERROR_PATTERNS)))

(declare enrich-responses-reasoning-event
         extract-stream-delta
         http-post-stream!
         semantic-restart-safe?
         stream-semantic-event?
         stream-silent-progress?)

(defn responses-url
  "Builds an OpenAI Responses-style endpoint URL.

   `responses-path` defaults to `/responses`. Handles callers that pass a
   root base URL OR a chat-completions URL that needs path translation."
  ([base-url] (responses-url base-url "/responses"))
  ([base-url responses-path]
   (let [base
         (or (some-> base-url
                     str
                     str/trim
                     not-empty)
             "")

         path
         (str (when-not (str/starts-with? responses-path "/") "/") responses-path)

         normalized
         (-> base
             (str/replace #"/+$" "")
             (str/replace #"/chat/completions$" ""))

         parent
         (when-let [[_ p] (re-matches #"(.+)/[^/]+" path)]
           p)]

     (cond (str/blank? normalized) path
           (str/ends-with? normalized path) normalized
           (and parent (not= parent "/") (str/ends-with? normalized parent))
           (str normalized (subs path (count parent)))
           :else (str normalized path)))))

(def ^:dynamic *stream-semantic-timeout-ms* router/DEFAULT_SEMANTIC_TIMEOUT_MS)

(def ^:dynamic *stream-first-byte-timeout-ms*
  "Ceiling (ms) on the wait for the FIRST byte of a streaming response body.
   Public callers configure it with `:first-byte-timeout-ms`; nil/0 disables it."
  router/DEFAULT_FIRST_BYTE_TIMEOUT_MS)

(defn- validated-first-byte-timeout-ms
  [value]
  (when-not (or (nil? value) (and (number? value) (not (neg? (double value)))))
    (throw (ex-info
             ":first-byte-timeout-ms must be nil or a non-negative number"
             {:type :svar/invalid-network-timeout :key :first-byte-timeout-ms :value value})))
  value)

(def ^:dynamic *cancel-fn*
  "Optional no-arg predicate for caller-driven cancellation. When bound to
   a fn that returns truthy, an in-flight streaming call aborts ASAP. SSE uses
   one shared watchdog to close a parked body stream or interrupt its pre-header
   future. Responses WebSocket operations check the same predicate while waiting
   for handshake/send futures, reconnect backoff, and every 50ms of a quiet frame
   wait. Both transports surface `:svar.core/stream-cancelled`. nil = no
   cancellation hook (default — zero polling/watchdog overhead)."
  nil)

(def ^:private ^:const watchdog-tick-ms 50)

(defn- caller-cancel-requested?
  "Read a captured cancellation predicate defensively."
  [cancel-fn]
  (boolean (and cancel-fn (try (cancel-fn) (catch Throwable _ false)))))

(def ^:private stream-finalization-error-types
  "Typed stream outcomes that must reach the caller VERBATIM. Re-wrapping one as
   a generic `:svar.core/http-error` destroys the only evidence the router has:
   a TTFT abort then looked like an untyped failure whose message says \"timeout\"
   but not \"timed out\", so `failure/transient-error?` refused fallback and a
   request that never reached the model became a terminal turn failure."
  #{:svar.core/stream-incomplete :svar.core/stream-truncated :svar.core/stream-ttft-timeout
    :svar.core/stream-idle-timeout :svar.core/stream-semantic-timeout :svar.core/stream-cancelled
    :svar.core/stream-failed :svar.llm/max-tokens-exceeded :svar.tokens/context-overflow})

(defn- stream-finalization-error?
  [e]
  (contains? stream-finalization-error-types (:type (ex-data e))))

(def ^:dynamic *responses-session-transport*
  "When bound, intercepts one OpenAI Codex Responses call with an explicit
   session transport. Ordinary routed calls remain on HTTP/SSE."
  nil)

(def ^:dynamic *anthropic-session-transport*
  "When bound, send Anthropic requests through a sequential thread session."
  nil)

(defn- session-chat-completion!
  [api-style body headers send!]
  (if (and (= :anthropic api-style) *anthropic-session-transport*)
    (*anthropic-session-transport* body headers send!)
    (send! body headers)))

(defn- responses-websocket-url
  [base-url responses-path]
  (let [http-url (responses-url base-url responses-path)]
    (cond (str/starts-with? http-url "https://") (str "wss://" (subs http-url 8))
          (str/starts-with? http-url "http://") (str "ws://" (subs http-url 7))
          :else http-url)))

(defn- await-websocket-future!
  "Awaits one WebSocket future, polling the caller hook when bound, and cancels
   the future whenever waiting ends exceptionally. `.get` wraps an operation
   failure in ExecutionException, so its cause is rethrown for reconnect
   classification. `check!`, when given, runs before every 50ms slice of the
   wait and ends it by throwing."
  ([future timeout-ms] (await-websocket-future! future timeout-ms nil))
  ([^CompletableFuture future timeout-ms check!]
   (let [cancel-fn *cancel-fn*]
     (try (loop [remaining (long timeout-ms)]
            (when (caller-cancel-requested? cancel-fn)
              (throw (ex-info
                       "Responses WebSocket operation cancelled by caller."
                       {:type :svar.core/stream-cancelled :stream? true :transport :websocket})))
            (when check! (check!))
            (let [slice (if (or cancel-fn check!)
                          (max 1 (min (long remaining) (long watchdog-tick-ms)))
                          (long remaining))
                  outcome (try {:value (.get future slice TimeUnit/MILLISECONDS)}
                               (catch TimeoutException e {:timeout e}))]

              (if (contains? outcome :value)
                (:value outcome)
                (if (> (long remaining) slice)
                  (recur (- (long remaining) slice))
                  (throw (:timeout outcome))))))
          (catch InterruptedException e
            (.cancel future true)
            (.interrupt (Thread/currentThread))
            (throw e))
          (catch java.util.concurrent.ExecutionException e
            (.cancel future true)
            (throw (or (ex-cause e) e)))
          (catch Throwable e (.cancel future true) (throw e))))))

(defn- abort-websocket! [^WebSocket socket] (try (.abort socket) (catch Throwable _ nil)))

(defn- close-websocket!
  ([socket] (close-websocket! socket 1000))
  ([^WebSocket socket timeout-ms]
   (try (await-websocket-future! (.sendClose socket WebSocket/NORMAL_CLOSURE "session closed")
                                 timeout-ms)
        (catch Throwable _ (abort-websocket! socket)))))

(def ^:private ^:const SESSION_WEBSOCKET_HANDSHAKE_TIMEOUT_MS
  "Upper bound on one Responses WebSocket handshake. The request timeout is the
   wrong budget here: TCP + TLS + upgrade completes in well under a second on a
   healthy path and in a couple of seconds on a poor one, so a handshake still
   pending after 5s is a wedged shared HttpClient (one interrupted exchange can
   stall its selector for every later `buildAsync`), and every turn waiting the
   full request timeout on it is a stall, not a slow provider."
  5000)

(defn- websocket-handshake-timeout-error
  "Types a handshake that never completed as `:svar.session/transport-unavailable`
   with `:handshake-timeout? true`, after retiring the shared HttpClient that
   owned it - the selector that wedged this handshake wedges the next one too,
   so the reconnect ladder must start on a fresh client."
  [holder url timeout-ms ^Throwable cause]
  (when (compare-and-set! shared-http-client* holder nil)
    (trove/log! {:level :warn
                 :id ::websocket-handshake-timeout
                 :data {:url url :timeout-ms timeout-ms}
                 :msg "Responses WebSocket handshake timed out; retiring the shared HttpClient"}))
  (ex-info (str "Responses WebSocket handshake timed out after " timeout-ms "ms.")
           {:type :svar.session/transport-unavailable
            :handshake-timeout? true
            :cause-class (.getName (class cause))
            :url url}
           cause))

(defn- websocket-peer-close-error
  "Types a peer close frame as `:svar.session/transport-closed`, with its status
   and reason, so a 1009 reaches the size fallback wherever the frame is seen."
  ([close message] (websocket-peer-close-error close message nil))
  ([close message cause]
   (ex-info
     message
     (cond-> {:type :svar.session/transport-closed :close close :close-status (:status close)}
       (not (str/blank? (:reason close)))
       (assoc :close-reason (:reason close)))
     cause)))

(defn- throw-pending-peer-close!
  "Throws the peer close frame that waits in `inbox`, if any. The JDK reads while
   a write is pending, and the server can reject an oversized request after its
   first frame header and stop reading: the close is then the real outcome of the
   send, not the stalled write or the IOException that follows it."
  [^LinkedBlockingQueue inbox cause]
  (when-some [close (some #(when (and (map? %) (:svar.websocket/closed %)) %) inbox)]
    (throw (websocket-peer-close-error close
                                       "Responses WebSocket closed while the request was sent."
                                       cause))))

(defn open-responses-websocket!
  "Opens one Responses WebSocket and returns the small transport map used by
   explicit sessions: `:send!`, `:receive!` (a frame, or nil when none arrived
   within its wait), an idempotent `:close!` that sends a close frame, and an
   `:abort!` that drops the connection at once. This is public only as a
   deterministic transport seam for tests."
  [{:keys [base-url responses-path api-key headers timeout-ms websocket-handshake-timeout-ms]
    :or {responses-path "/responses"
         timeout-ms router/DEFAULT_TIMEOUT_MS
         websocket-handshake-timeout-ms SESSION_WEBSOCKET_HANDSHAKE_TIMEOUT_MS}}]
  (let [url
        (responses-websocket-url base-url responses-path)

        operation-timeout-ms
        (long (or timeout-ms Long/MAX_VALUE))

        handshake-timeout-ms
        (min operation-timeout-ms (long websocket-handshake-timeout-ms))

        inbox
        (LinkedBlockingQueue.)

        fragments
        (StringBuilder.)

        listener
        (reify
          WebSocket$Listener
            (onOpen [_ socket] (.request ^WebSocket socket 1))
            (onText [_ socket data last?]
              (.append fragments ^CharSequence data)
              (when last? (.put inbox (str fragments)) (.setLength fragments 0))
              (.request ^WebSocket socket 1)
              (CompletableFuture/completedFuture nil))
            (onError [_ _ error] (.put inbox error))
            (onClose [_ _ status reason]
              (.put inbox {:svar.websocket/closed true :status status :reason reason})
              (CompletableFuture/completedFuture nil)))

        holder
        (current-http-client)

        client
        ^HttpClient (:client holder)

        builder
        (.newWebSocketBuilder client)

        all-headers
        (merge {"Authorization" (str "Bearer " api-key)
                "OpenAI-Beta" "responses_websockets=2026-02-06"}
               headers)

        _
        (doseq [[k v]
                all-headers

                :when (some? v)]

          (.header builder (name k) (str v)))

        handshake
        (.buildAsync builder (URI/create url) listener)

        socket
        (try (await-websocket-future! handshake handshake-timeout-ms)
             (catch TimeoutException e
               (throw (websocket-handshake-timeout-error holder url handshake-timeout-ms e))))

        closed?
        (atom false)]

    {:send! (fn [payload]
              (try (await-websocket-future! (.sendText ^WebSocket socket ^CharSequence payload true)
                                            operation-timeout-ms
                                            #(throw-pending-peer-close! inbox nil))
                   (catch java.io.IOException e (throw-pending-peer-close! inbox e) (throw e))))
     ;; nil = nothing arrived within `wait-ms`. The reader polls in 50 ms slices
     ;; so Stop can interrupt a quiet socket, and this used to THROW a
     ;; TimeoutException per empty slice: twenty-odd stack-trace fills a second
     ;; per open stream, for the ordinary state of a socket between tokens - the
     ;; single largest allocation site in a profile of the host gateway. The
     ;; reader owns the deadline and throws ONCE, when the whole wait is spent.
     :receive! (fn [wait-ms]
                 (.poll inbox (long wait-ms) TimeUnit/MILLISECONDS))
     :close! (fn []
               (when (compare-and-set! closed? false true) (close-websocket! socket)))
     :abort! (fn []
               (when (compare-and-set! closed? false true) (abort-websocket! socket)))
     :url url
     :opened-ns (System/nanoTime)}))

(def ^:private ^:const SESSION_WEBSOCKET_MAX_RETRIES
  "Stream failures ONE turn may answer by reconnecting and replaying before the
   session gives its WebSocket up for good - Codex's `stream_max_retries`
   default. Beyond it a socket is not having a bad moment, it is unusable."
  5)

(def ^:private ^:const SESSION_WEBSOCKET_RETRY_DELAY_MS
  "Un-jittered wait before the first reconnect; each further attempt doubles it."
  250)

(def ^:private ^:const SESSION_WARMUP_FIRST_TOKEN_TIMEOUT_MS
  "Silence ONE turn tolerates between continuing a prewarmed response and the
   first model event before it abandons the prewarm and replays the full request
   on a fresh socket. Healthy continuations answer within 4-10s; the general
   `:semantic-timeout-ms` is sized for a model mid-answer, not for a cursor the
   server silently dropped. Measured (vis session 3e6d4d85, 2026-09-07): the
   warmup completed in 1.1s, its continuation never sent a frame, and the
   caller's 120s watchdog was the first thing to notice."
  30000)

(def ^:private ^:const SESSION_WEBSOCKET_MAX_RETRY_DELAY_MS
  "Ceiling for a reconnect wait: a transport hiccup is not a rate limit."
  4000)

(def ^:private ^:const SESSION_WEBSOCKET_MAX_AGE_MS
  "Age at which an idle Codex socket is retired before the provider's hard
   60-minute connection limit. The next turn opens a socket and replays canonical
   history under the unchanged prompt-cache key."
  3300000)

(def ^:private SESSION_TRANSPORT_COUNTER_DEFAULTS
  {:websocket-opens 0
   :prewarm-requests 0
   :initial-requests 0
   :delta-requests 0
   :full-replay-requests 0
   :reconnects 0
   :cursor-resets 0
   :history-resets 0
   :model-resets 0
   :http-fallbacks 0
   :oversized-http-requests 0
   :rotations 0
   :handshake-timeouts 0})

(defn- bump-session-counter!
  [transport-state counter]
  (swap! transport-state update-in [:transport-counters counter] (fnil inc 0)))

(defn- record-session-websocket-request!
  "Classifies every attempted Responses request by the wire shape Svar selected.
   Warmups stand alone. An inference with a cursor is incremental; a cursorless
   inference is initial only before any prior inference attempt, otherwise replay."
  [transport-state warmup? cursor]
  (swap! transport-state (fn [state]
                           (let [counters
                                 (merge SESSION_TRANSPORT_COUNTER_DEFAULTS
                                        (:transport-counters state))

                                 initial-requests
                                 (long (:initial-requests counters))

                                 delta-requests
                                 (long (:delta-requests counters))

                                 replay-requests
                                 (long (:full-replay-requests counters))

                                 inference-requests
                                 (+ initial-requests delta-requests replay-requests)

                                 counter
                                 (cond warmup? :prewarm-requests
                                       cursor :delta-requests
                                       (zero? inference-requests) :initial-requests
                                       :else :full-replay-requests)]

                             (-> state
                                 (assoc :last-request-transport :websocket)
                                 (update-in [:transport-counters counter] (fnil inc 0)))))))

(defn- session-transport-status
  "Public, provider-state-free transport view for one explicit session."
  [transport-state closed?]
  (let [{:keys [socket socket-opened-ns http-only? last-request-transport transport-counters]}
        @transport-state

        connection-age-ms
        (when (and socket socket-opened-ns)
          (max 0 (quot (- (System/nanoTime) (long socket-opened-ns)) 1000000)))]

    {:mode (cond closed? :closed
                 http-only? :http
                 socket :websocket
                 :else :pending)
     :connection-age-ms connection-age-ms
     :last-request-transport last-request-transport
     :counters (merge SESSION_TRANSPORT_COUNTER_DEFAULTS transport-counters)}))

(def ^:private ^:const SESSION_CURSOR_RESET_ALLOWANCE
  "Times ONE turn may rewind a rejected `previous_response_id` and replay its full
   canonical history. A server that forgot a cursor is answering about the CHAIN,
   not about the socket, so the rewind gets its own one-shot allowance: a turn
   that already spent its reconnect budget can still rewind, and rewinding never
   spends that budget in return."
  1)

(defn- websocket-handshake-status
  "HTTP status behind a refused WebSocket handshake, or nil. The JDK carries the
   refusing response on its own `WebSocketHandshakeException`; a transport seam
   that refuses in its own way may carry `:status` in ex-data instead."
  [^Throwable e]
  (when e
    (or (when (instance? WebSocketHandshakeException e)
          (.statusCode ^HttpResponse (.getResponse ^WebSocketHandshakeException e)))
        (:status (ex-data e))
        (recur (ex-cause e)))))

(defn- close-session-socket!
  "Drops the socket AND the response chain that lives on it, so the next turn
   starts a fresh chain with the full canonical history. `mode` is `:abort` on
   every failure path - Codex parity: after a terminal stream error a graceful
   close handshake can stall on a connection that is already gone, and the socket
   is being replaced anyway - and `:graceful` only when the caller closes the
   session itself."
  [transport-state mode]
  (when-let [socket (:socket @transport-state)]
    (try ((if (= :abort mode) (:abort! socket) (:close! socket))) (catch Throwable _ nil)))
  (swap! transport-state dissoc :socket :socket-opened-ns :cursor :stable :warmup-input))

(defn- rotate-aged-session-socket!
  "Gracefully retires an idle socket at a turn boundary before Codex does. The
   response cursor belongs to that physical connection and is dropped; provider
   turn state and the request's prompt-cache identity deliberately survive."
  [transport-state opts]
  (let [{:keys [socket socket-opened-ns]}
        @transport-state

        max-age-ms
        (max 0 (long (or (:websocket-max-age-ms opts) SESSION_WEBSOCKET_MAX_AGE_MS)))]

    (when (and socket
               socket-opened-ns
               (>= (- (System/nanoTime) (long socket-opened-ns)) (* max-age-ms 1000000)))
      (close-session-socket! transport-state :graceful)
      (bump-session-counter! transport-state :rotations)
      true)))

(defn- disable-session-websockets!
  "Gives the WebSocket up for the REST of this session and drops the socket, so
   every later turn goes straight to HTTP/SSE. Codex parity: a transport that
   just spent its retry budget, or an endpoint that answered 426 Upgrade
   Required, answers the next turn no better - and a session that re-tried the
   handshake per turn would pay a doomed round trip for every one of them."
  [transport-state]
  (close-session-socket! transport-state :abort)
  (swap! transport-state assoc :http-only? true))

(defn- websocket-interrupt-error!
  "Turns a raw `InterruptedException` from a socket wait into the session's
   typed outcome. The host cancels a turn by interrupting its worker, so a
   caller cancellation (the bound `*cancel-fn*` fires) becomes
   `:svar.core/stream-cancelled` with the flag cleared - the deliberate branch
   then aborts the socket exactly once. Any other interrupt is not ours: the
   socket is dropped, the flag restored and the exception rethrown untouched."
  [transport-state ^InterruptedException e]
  (if (caller-cancel-requested? *cancel-fn*)
    (do (Thread/interrupted)
        (ex-info "Responses WebSocket operation cancelled by caller."
                 {:type :svar.core/stream-cancelled
                  :stream? true
                  :transport :websocket
                  :url (:url (:socket @transport-state))}
                 e))
    (do (close-session-socket! transport-state :abort)
        (.interrupt (Thread/currentThread))
        (throw e))))

(defn- session-socket!
  "The session's live socket, opening one when it has none.

   A socket that cannot be OPENED is infrastructure, not a model verdict, so
   every open failure is typed `:svar.session/transport-unavailable` and joins
   the turn's reconnect ladder; when the ladder is spent the session leaves the
   WebSocket for good. Only the JDK's `IOException` (its handshake refusal) used
   to degrade: a bad URI, a changed client shape or a provider answering a plain
   error object ended the turn instead, even though the stateless path would have
   answered it. The refusing HTTP status travels along as `:status`, so a 426
   Upgrade Required is recognized as 'this endpoint has no WebSocket'. A caller
   cancellation is never masked - it is the caller asking to stop."
  [transport-state connect-opts]
  (or (:socket @transport-state)
      (let [socket (try
                     (open-responses-websocket! connect-opts)
                     (catch InterruptedException e (throw e))
                     (catch Throwable e
                       (if (or (contains? failure/DELIBERATE_STREAM_ABORT_TYPES (:type (ex-data e)))
                               (= :svar.session/transport-unavailable (:type (ex-data e))))
                         (throw e)
                         (let [status (websocket-handshake-status e)]
                           (throw (ex-info (str "Responses WebSocket unavailable: " (ex-message e))
                                           (cond-> {:type :svar.session/transport-unavailable
                                                    :cause-class (.getName (class e))}
                                             status
                                             (assoc :status status))
                                           e))))))]
        (swap! transport-state (fn [state]
                                 (-> state
                                     (assoc :socket socket
                                            :socket-opened-ns (long (or (:opened-ns socket)
                                                                        (System/nanoTime))))
                                     (update-in [:transport-counters :websocket-opens]
                                                (fnil inc 0)))))
        socket)))

(def ^:private stream-failed-code->status
  "Best-effort HTTP-status equivalent for a streamed failure's provider error
   CODE (OpenAI `response.failed`) or error TYPE (Anthropic mid-stream `error`
   event), so the router's transient-status classification (429/5xx) applies to
   streamed failures exactly as it does to pre-stream HTTP errors."
  {"rate_limit_exceeded" 429  ; OpenAI / Responses
   "rate_limit_error" 429     ; Anthropic (also Copilot-Claude on /v1/messages)
   "server_error" 500
   "internal_error" 500
   "api_error" 500            ; Anthropic transient server error
   "overloaded" 529
   "server_is_overloaded" 529 ; OpenAI Codex/ChatGPT backend mid-stream overload (opencode parseStreamError → retryable)
   "overloaded_error" 529})

(def ^:private context-overflow-codes
  #{"context_length_exceeded" "context_window_exceeded" "prompt_too_long" "input_too_long"})

(defn- context-overflow-failure?
  [code message]
  (let [code
        (some-> code
                str/lower-case)

        message
        (some-> message
                str/lower-case)]

    (or (contains? context-overflow-codes code)
        (boolean (some #(str/includes? (or message "") %)
                       ["context length exceeded" "context window exceeded" "maximum context length"
                        "prompt is too long" "input is too long" "too many tokens"])))))

(defn- websocket-event-status
  "HTTP status for a Responses WebSocket failure event: the one the server wrapped
   into the event, response, or error when it sent one (Codex reads both `status`
   and `status_code`), else the status its error CODE stands for.

   Candidates are scanned for the first NUMERIC one: `response.status` on a failed
   Responses event is the word `failed`, and stopping there discarded the numeric
   status the nested error was carrying."
  [event response error code]
  (let [numeric
        (fn [raw]
          (cond (number? raw) (long raw)
                (string? raw) (parse-long raw)
                :else nil))

        explicit
        (some numeric
              [(get event "status") (get event "status_code") (get response "status")
               (get response "status_code") (get error "status") (get error "status_code")])]

    (or explicit
        (get stream-failed-code->status
             (some-> code
                     str/lower-case)))))

(defn- websocket-event-error
  "Types an `error` / `response.failed` event from the Responses WebSocket exactly
   as the SSE path types a mid-stream failure - carrying the `:status` that makes
   the router's transient classification (429/5xx) fire. Responses nests its
   provider verdict at `response.error`; bare websocket errors put it at `error`.
   `:code` stays: the session's own recovery (rejected cursor, connection limit)
   classifies on it."
  [event]
  (let [response
        (get event "response")

        error
        (or (get event "error") (get response "error") event)

        code
        (some-> (or (get error "code") (get error "type") (get event "code"))
                str)

        message
        (or (get error "message") (get event "message") "Responses WebSocket request failed.")

        status
        (websocket-event-status event response error code)

        overflow?
        (context-overflow-failure? code message)]

    (ex-info message
             (cond-> {:type (if overflow? :svar.tokens/context-overflow :svar.session/server-error)
                      :source :provider
                      :stream? true
                      :code code
                      :provider-error-code code
                      :provider-message message
                      :event event}
               overflow?
               (assoc :status 400)

               (and (not overflow?) status)
               (assoc :status status)))))

(defn- previous-response-missing?
  "True when the provider refused THIS request because it no longer remembers the
   response we continued from.

   The verdict arrives two ways: a machine `code`, and PROSE - whose real ChatGPT
   form is `Previous response with id 'resp_...' not found.`, spelled with spaces
   rather than the underscored field name. Matching only the underscored spelling
   left the rewind below unreachable, so a recoverable 400 ended the turn."
  [e]
  (let [data
        (ex-data e)

        code
        (some-> (:code data)
                str
                str/lower-case)

        message
        (or (some-> (ex-message e)
                    str/lower-case)
            "")]

    (or (contains? #{"previous_response_not_found" "previous_response_id_not_found"} code)
        (and (or (str/includes? message "previous_response")
                 (str/includes? message "previous response"))
             (str/includes? message "not found")))))

(defn- merge-response-output
  [response output-items]
  (let [terminal-items
        (vec (or (get response "output") []))

        item-key
        (fn [item]
          (or (get item "id") (get item "call_id") (pr-str item)))

        seen
        (set (map item-key terminal-items))]

    (assoc response
      "output" (into terminal-items (remove #(contains? seen (item-key %))) output-items))))

(defn- normalize-codex-limit-id
  [limit-id]
  (some-> limit-id
          str
          str/trim
          not-empty
          (str/replace "_" "-")
          str/lower-case))

(defn- codex-rate-limit-snapshot
  "Normalizes Codex's informational `codex.rate_limits` event. Missing sections
   stay absent: a snapshot may update windows, credits, or both."
  [event]
  (when (= "codex.rate_limits" (get event "type"))
    (let [window
          (fn [value]
            (when (map? value)
              (cond-> {:used-percent (get value "used_percent")}
                (some? (get value "window_minutes"))
                (assoc :window-minutes (get value "window_minutes"))

                (some? (get value "reset_at"))
                (assoc :resets-at (get value "reset_at")))))

          limits
          (get event "rate_limits")

          credits
          (get event "credits")]

      (cond-> {:limit-id (or (normalize-codex-limit-id (or (get event "metered_limit_name")
                                                           (get event "limit_name")))
                             "codex")}
        (some? (get event "plan_type"))
        (assoc :plan-type (get event "plan_type"))

        (map? (get limits "primary"))
        (assoc :primary (window (get limits "primary")))

        (map? (get limits "secondary"))
        (assoc :secondary (window (get limits "secondary")))

        (map? credits)
        (assoc :credits
          (cond-> {:has-credits (boolean (get credits "has_credits"))
                   :unlimited (boolean (get credits "unlimited"))}
            (some? (get credits "balance"))
            (assoc :balance (get credits "balance"))))))))

(def ^:private STREAM_PROFILE_INFO_GAP_MS
  "Widest model silence after which a finished stream logs its progress profile at
   `:info`, not `:debug`. A silence that came close to a deadline is the evidence
   that a stall diagnosis needs, and callers usually log only from `:info`."
  60000)

(defn- stream-profile-log-level
  "Log level for the progress profile of a finished stream."
  [{:keys [max-gap-ms]}]
  (if (>= (long (or max-gap-ms 0)) (long STREAM_PROFILE_INFO_GAP_MS)) :info :debug))

(def ^:private QUIET_EVENT_TYPE_LIMIT
  "Most distinct liveness event types one progress profile names. Later types
   count under `:other`, so a provider cannot grow the profile without bound."
  16)

(defn- stream-progress-monitor
  "Model-progress accounting shared by BOTH stream transports.

   Transport liveness is not progress: only the caller's `semantic?` verdict
   moves `:last-semantic-ns`, the deadline the semantic watchdogs read, so a
   connection that stays alive while the model emits nothing is still caught.
   Each reader used to grow this accounting by hand and the WebSocket one simply
   never got it - keep it here so a third transport cannot repeat that.

   `:content-acc`/`:reasoning-acc`/`:tool-args-acc` are the live accumulators:
   the phase a silence fell in is READ off them, never guessed. `:started-ns` is
   the monotonic instant the request left, defaulting to now.

   Returns:
     `:last-semantic-ns` - atom (monotonic ns) a watchdog polls.
     `:observe!`         - (fn [semantic?] / [semantic? event-type]) accounts one
                           parsed event.
     `:stalled-ms`       - (fn []) ms since the last semantic event.
     `:phase`            - (fn []) :tool-args | :text | :reasoning | :pre-first-token.
     `:profile`          - (fn []) {:ttft-ms :max-gap-ms :max-gap-phase
                           :semantic-events :quiet-events :last-semantic-type
                           :quiet-since-semantic}, counting the silence still
                           OPEN at the call: the gap that FIRES a watchdog never
                           gets a closing event, so a profile built from closed
                           gaps alone can never see it. `:last-semantic-type` is
                           the event that last moved the deadline.
                           `:quiet-since-semantic` counts the liveness frames
                           after it by type: they tell a silent connection from
                           one that only sends keepalives."
  [{:keys [^StringBuilder content-acc ^StringBuilder reasoning-acc ^StringBuilder tool-args-acc
           started-ns]}]
  (let [start-ns
        (long (or started-ns (System/nanoTime)))

        first-semantic-ns
        (atom nil)

        last-semantic-ns
        (atom start-ns)

        max-gap-ns
        (atom 0)

        max-gap-phase
        (atom :pre-first-token)

        semantic-events
        (atom 0)

        quiet-events
        (atom 0)

        last-semantic-type
        (atom nil)

        quiet-since-semantic
        (atom {})

        phase
        (fn []
          (cond (pos? (.length tool-args-acc)) :tool-args
                (pos? (.length content-acc)) :text
                (pos? (.length reasoning-acc)) :reasoning
                :else :pre-first-token))

        count-quiet-type
        (fn [counts event-type]
          (let [k (if (or (contains? counts event-type)
                          (< (count counts) (long QUIET_EVENT_TYPE_LIMIT)))
                    event-type
                    :other)]
            (update counts k (fnil inc 0))))

        observe!
        (fn [semantic? event-type]
          (if semantic?
            (let [now-ns
                  (System/nanoTime)

                  gap-ns
                  (- now-ns (long @last-semantic-ns))]

              (when (nil? @first-semantic-ns) (reset! first-semantic-ns now-ns))
              (when (> gap-ns (long @max-gap-ns))
                (reset! max-gap-ns gap-ns)
                (reset! max-gap-phase (phase)))
              (swap! semantic-events inc)
              (reset! last-semantic-type event-type)
              (reset! quiet-since-semantic {})
              (reset! last-semantic-ns now-ns))
            (do (swap! quiet-events inc)
                (swap! quiet-since-semantic count-quiet-type event-type))))]

    {:last-semantic-ns last-semantic-ns
     :first-semantic-seen? (fn []
                             (some? @first-semantic-ns))
     :phase phase
     :stalled-ms (fn []
                   (quot (- (System/nanoTime) (long @last-semantic-ns)) 1000000))
     :observe! (fn ([semantic?] (observe! semantic? nil)) ([semantic? event-type] (observe!
                                                                                    semantic?
                                                                                    event-type)))
     :profile (fn []
                (let [first-ns
                      @first-semantic-ns

                      ;; Measured (vis session 907a20a8, 2026-08-25): a websocket
                      ;; stream died after 240 000 ms of silence and reported
                      ;; `:max-gap-ms 6175` - the last HEALTHY pause, because the
                      ;; silence that killed it was still open and no event ever
                      ;; closed it. The one measurement the deadline constant needs
                      ;; was the one this profile could not take.
                      open-gap-ns
                      (- (System/nanoTime) (long @last-semantic-ns))

                      open-widest?
                      (> open-gap-ns (long @max-gap-ns))]

                  {:ttft-ms (when first-ns (quot (- (long first-ns) start-ns) 1000000))
                   :max-gap-ms (quot (long (if open-widest? open-gap-ns @max-gap-ns)) 1000000)
                   :max-gap-phase (if open-widest? (phase) @max-gap-phase)
                   :semantic-events @semantic-events
                   :quiet-events @quiet-events
                   :last-semantic-type @last-semantic-type
                   :quiet-since-semantic @quiet-since-semantic}))}))

(def ^:private CODEX_TURN_STATE_HEADER "x-codex-turn-state")

(defn- scalar-header-value
  [value]
  (cond (string? value) value
        (sequential? value) (some-> (first value)
                                    str)
        (nil? value) nil
        :else (str value)))

(defn- header-value-ci
  "Read one HTTP-style header without depending on provider casing or value shape."
  [headers header-name]
  (when (map? headers)
    (let [target (str/lower-case header-name)]
      (some (fn [[k value]]
              (when (= target (str/lower-case (if (keyword? k) (name k) (str k))))
                (some-> value
                        scalar-header-value
                        not-empty)))
            headers))))

(defn- codex-turn-state-from-event
  "Extract the opaque Codex sticky-routing token from a metadata event."
  [event]
  (or (header-value-ci (get event "headers") CODEX_TURN_STATE_HEADER)
      (header-value-ci (get-in event ["response" "headers"]) CODEX_TURN_STATE_HEADER)
      (some-> (or (get event "turn_state") (get event "turn-state"))
              scalar-header-value
              not-empty)))

(defn- remember-codex-turn-state!
  "Store the first token minted for a logical turn; later metadata cannot replace it."
  [transport-state value]
  (when-not (str/blank? value)
    (swap! transport-state (fn [state]
                             (if (:turn-state state) state (assoc state :turn-state value))))))

(defn- receive-websocket-response!
  "Reads ONE Responses turn off a session socket.

   Runs the SAME event pipeline as the SSE reader - reasoning-boundary
   enrichment, delta extraction, then `stream-progress-monitor` accounting - so
   neither transport can quietly miss a protocol fix or a watchdog the other one
   already carries.

   Frames that only prove the connection alive (`response.in_progress`,
   `codex.rate_limits`) never postpone `:semantic-timeout-ms`: a socket that
   keeps talking while the model emits nothing raises
   `:svar.core/stream-semantic-timeout` carrying `:safe-to-restart?`, exactly
   like a keepalive-only SSE body. Deciding what happens next is the router's."
  [socket
   {:keys [timeout-ms semantic-timeout-ms first-token-timeout-ms on-chunk on-rate-limits
           on-turn-state url]}]
  (let [cancel-fn
        *cancel-fn*

        cancel!
        (fn []
          (throw
            (ex-info
              "Responses WebSocket cancelled by caller."
              {:type :svar.core/stream-cancelled :stream? true :transport :websocket :url url})))

        content
        (StringBuilder.)

        reasoning
        (StringBuilder.)

        tool-args
        (StringBuilder.)

        ;; The summary-part boundaries a Codex reasoning stream only IMPLIES.
        ;; Carry them exactly like the SSE reader does, or two bold headlines
        ;; stream glued (`**A****B**`) and the terminal join REWRITES the
        ;; cumulative - which every append-only consumer slices garbage from.
        current-reasoning-item
        (atom nil)

        ;; Only read by the restart-safety verdict: a preview means a tool call
        ;; is already on its way to the caller, so a replay could duplicate it.
        tool-call-preview-acc
        (atom nil)

        progress
        (stream-progress-monitor
          {:content-acc content :reasoning-acc reasoning :tool-args-acc tool-args})

        semantic-ms
        (when (and (number? semantic-timeout-ms) (pos? (long semantic-timeout-ms)))
          (long semantic-timeout-ms))

        ;; A tighter deadline that lives only until the first semantic event: the
        ;; caller passes it when this request continues a prewarmed response, so
        ;; a server that never starts generating is a dropped cursor, not a model
        ;; mid-thought. Once the model speaks, `semantic-ms` alone governs.
        first-token-ms
        (when (and (number? first-token-timeout-ms) (pos? (long first-token-timeout-ms)))
          (long first-token-timeout-ms))

        first-token-window?
        (fn []
          (boolean (and first-token-ms (not ((:first-semantic-seen? progress))))))

        active-semantic-ms
        (fn []
          (if (first-token-window?)
            (if semantic-ms (min (long semantic-ms) (long first-token-ms)) first-token-ms)
            semantic-ms))

        stalled?
        (fn []
          (let [limit (active-semantic-ms)]
            (boolean (and limit (>= (long ((:stalled-ms progress))) (long limit))))))

        semantic-timeout!
        (fn []
          (let [profile
                ((:profile progress))

                limit
                (active-semantic-ms)

                first-token?
                (first-token-window?)]

            (trove/log! {:level :warn
                         :id ::stream-semantic-timeout
                         :data (log-data (assoc profile
                                           :url url
                                           :transport :websocket
                                           :semantic-timeout-ms limit
                                           :first-token-timeout? first-token?
                                           :phase ((:phase progress))))
                         :msg "stream semantic timeout, closing"})
            (throw
              (ex-info (str "Stream semantic timeout ("
                            limit
                            "ms without model/progress event"
                            (when first-token? " before the first one")
                            ").")
                       {:type :svar.core/stream-semantic-timeout
                        :stream? true
                        :transport :websocket
                        :url url
                        :semantic-timeout-ms limit
                        :first-token-timeout? first-token?
                        :progress profile
                        :phase ((:phase progress))
                        :content-acc-len (.length content)
                        :reasoning-acc-len (.length reasoning)
                        :tool-args-acc-len (.length tool-args)
                        :safe-to-restart?
                        (semantic-restart-safe? content tool-args @tool-call-preview-acc)
                        :partial-content (when (pos? (.length content)) (str content))
                        :reasoning (when (pos? (.length reasoning)) (str reasoning))}))))

        ;; No frame at all for the whole idle window. The retry ladder reconnects
        ;; next, without its own record, so name the silence here like the SSE idle
        ;; watchdog does: the profile tells a dead socket from a quiet model.
        idle-timeout!
        (fn [wait-ms cause]
          (trove/log! {:level :warn
                       :id ::stream-idle-timeout
                       :data (log-data (assoc ((:profile progress))
                                         :url url
                                         :transport :websocket
                                         :idle-timeout-ms timeout-ms
                                         :fired-timeout-ms wait-ms
                                         :phase ((:phase progress))
                                         :content-acc-len (.length content)
                                         :reasoning-acc-len (.length reasoning)
                                         :tool-args-acc-len (.length tool-args)))
                       :msg "stream idle, closing"})
          (throw (or cause
                     (TimeoutException.
                       (str "Responses WebSocket timed out after " wait-ms "ms.")))))

        receive-frame!
        (fn []
          ;; A cancellation predicate is caller state, not a socket event. Poll the
          ;; queue in the same 50ms cadence as the SSE watchdog so Stop can abort a
          ;; completely quiet WebSocket instead of waiting for its idle deadline.
          (when (caller-cancel-requested? cancel-fn) (cancel!))
          (let [limit
                (active-semantic-ms)

                wait
                (if limit
                  (max 1 (min (long timeout-ms) (- (long limit) (long ((:stalled-ms progress))))))
                  (long timeout-ms))]

            (loop [remaining wait]
              (let [slice (if cancel-fn
                            (max 1 (min (long remaining) (long watchdog-tick-ms)))
                            (long remaining))
                    ;; A live socket answers an empty slice with nil; a test seam may
                    ;; still throw the TimeoutException the transport once did.
                    outcome (try (if-some [frame ((:receive! socket) slice)]
                                   {:frame frame}
                                   {:timeout nil})
                                 (catch TimeoutException e {:timeout e}))]

                (when (caller-cancel-requested? cancel-fn) (cancel!))
                (if (contains? outcome :frame)
                  (:frame outcome)
                  (cond (stalled?) (semantic-timeout!)
                        (> (long remaining) slice) (recur (- (long remaining) slice))
                        :else (idle-timeout! wait (:timeout outcome))))))))]

    (loop [output-items
           []

           accumulated-provider-state
           nil

           accumulated-api-usage
           nil

           latest-rate-limits
           nil]

      (let [raw (receive-frame!)]
        (cond
          (instance? Throwable raw) (throw raw)
          (:svar.websocket/closed raw)
          (let [error (websocket-peer-close-error
                        raw
                        "Responses WebSocket closed before a terminal response.")]
            (trove/log! {:level :warn
                         :id ::websocket-closed-before-terminal
                         :data (log-data (merge {:url url :transport :websocket}
                                                (select-keys (ex-data error)
                                                             [:close-status :close-reason])))
                         :msg "Responses WebSocket closed before terminal response"})
            (throw error))
          :else
          (let [event (enrich-responses-reasoning-event current-reasoning-item (json/read-json raw))
                event-type (get event "type")
                rate-limits (codex-rate-limit-snapshot event)
                turn-state (codex-turn-state-from-event event)]

            (when (contains? #{"error" "response.failed"} event-type)
              (throw (websocket-event-error event)))
            (when (and rate-limits on-rate-limits) (on-rate-limits rate-limits))
            (when (and turn-state on-turn-state) (on-turn-state turn-state))
            (let [{:keys [content-delta reasoning-delta content-fallback reasoning-fallback
                          tool-args-delta tool-call-preview]
                   :as delta}
                  (extract-stream-delta event)
                  content-piece (or content-delta (when (zero? (.length content)) content-fallback))
                  reasoning-piece (or reasoning-delta
                                      (when (zero? (.length reasoning)) reasoning-fallback))
                  next-provider-state (merge-provider-state accumulated-provider-state
                                                            (:provider-state delta))
                  next-api-usage (or (:api-usage delta) accumulated-api-usage)
                  next-rate-limits (or rate-limits latest-rate-limits)
                  item (when (= "response.output_item.done" event-type) (get event "item"))]

              ((:observe! progress)
                (stream-semantic-event? event delta content-piece reasoning-piece)
                event-type)
              (when content-piece (.append content ^String content-piece))
              (when reasoning-piece (.append reasoning ^String reasoning-piece))
              (when tool-args-delta (.append tool-args ^String tool-args-delta))
              (when tool-call-preview (swap! tool-call-preview-acc merge tool-call-preview))
              ;; Forward every event that moved the semantic deadline, the same
              ;; pieces the SSE reader forwards. A progress event without text
              ;; arrives as `:thinking-alive?`, so the caller's stall clock and
              ;; this watchdog measure the same silence.
              (let [silent-progress?
                    (stream-silent-progress? event delta content-piece reasoning-piece)]
                (when (and on-chunk
                           (or content-piece
                               reasoning-piece
                               tool-args-delta
                               tool-call-preview
                               silent-progress?))
                  (on-chunk (cond-> {:content (str content)
                                     :reasoning (nonblank-str (str reasoning))
                                     :tool-input (nonblank-str (str tool-args))
                                     :tool-call-preview tool-call-preview
                                     :provider-state next-provider-state
                                     :api-usage next-api-usage
                                     :done? false}
                              silent-progress?
                              (assoc :thinking-alive? true)))))
              (when (stalled?) (semantic-timeout!))
              (if (contains? #{"response.completed" "response.incomplete"} event-type)
                (let [profile ((:profile progress))]
                  (trove/log! {:level (stream-profile-log-level profile)
                               :id ::stream-progress
                               :data (log-data (assoc profile
                                                 :url url
                                                 :transport :websocket
                                                 :outcome :complete))
                               :msg "stream progress profile"})
                  (-> (extract-response-data {:parsed (merge-response-output (get event "response")
                                                                             (cond-> output-items
                                                                               item
                                                                               (conj item)))
                                              :raw-body raw
                                              :url url
                                              :status 200
                                              :streaming? true
                                              :transport :websocket})
                      (update :stream-finalization assoc :progress profile)
                      (cond->
                        next-rate-limits
                        (assoc :rate-limits next-rate-limits))))
                (recur (cond-> output-items
                         item
                         (conj item))
                       next-provider-state
                       next-api-usage
                       next-rate-limits)))))))))

(defn- session-request-body
  [body input previous-response-id turn-state]
  (cond-> (-> body
              (dissoc :previous_response_id :max_tokens :max_output_tokens)
              (assoc :type "response.create"
                     :stream true
                     :input input))
    previous-response-id
    (assoc :previous_response_id previous-response-id)

    turn-state
    (update :client_metadata
            (fn [metadata]
              (assoc (or metadata {}) CODEX_TURN_STATE_HEADER turn-state)))))

(defn- stable-session-request
  [request-body]
  (dissoc request-body :input :stream :previous_response_id))

(defn- session-request-payload-bytes
  "UTF-8 wire size of a cursorless full request, before the optional warmup flag.
   A few warmup bytes cannot make a guarded request unsafe because the limit is a
   deliberately conservative boundary, not the server's exact frame ceiling."
  [request-body turn-state]
  (let [^String payload
        (json/write-json-str
          (session-request-body request-body (:input request-body) nil turn-state))

        ^bytes bytes
        (.getBytes payload "UTF-8")]

    (alength bytes)))

(defn- websocket-close-details
  "Non-sensitive close-code metadata carried by a transport exception or cause."
  [error]
  (loop [current error]
    (when current
      (let [data (ex-data current)
            close (:close data)
            status (or (:close-status data) (:status close))
            reason (or (:close-reason data) (:reason close))]

        (if (or status reason)
          (cond-> {}
            status
            (assoc :close-status status)

            (not (str/blank? reason))
            (assoc :close-reason reason))
          (recur (ex-cause current)))))))

(defn- websocket-message-too-large?
  [error]
  (= 1009 (:close-status (websocket-close-details error))))

(defn- websocket-transport-error?
  [error]
  (or (instance? java.io.IOException error)
      (instance? TimeoutException error)
      (instance? java.util.concurrent.ExecutionException error)
      (instance? java.util.concurrent.CompletionException error)
      (= :svar.session/transport-closed (:type (ex-data error)))
      (= :svar.session/transport-unavailable (:type (ex-data error)))
      (some-> (ex-cause error)
              websocket-transport-error?)))

(defn- websocket-retryable-error?
  "True for a failure a RECONNECT can answer: the connection itself, or the
   server refusing one more socket from this client. A model verdict never lands
   here - that belongs to the caller and to the router's own retry ladder."
  [error]
  (or (= "websocket_connection_limit_reached" (:code (ex-data error)))
      (websocket-transport-error? error)))

(defn- websocket-handshake-timeout?
  "True when the socket could not be opened because its handshake never
   completed within `SESSION_WEBSOCKET_HANDSHAKE_TIMEOUT_MS`."
  [error]
  (boolean (:handshake-timeout? (ex-data error))))

(defn- warmup-continuation-stalled?
  "True when the first-token deadline of a prewarmed continuation fired: a
   semantic timeout raised before ANY model event, never one that cut a model
   mid-answer. Nothing was streamed, so a full replay cannot duplicate output."
  [error]
  (let [data (ex-data error)]
    (and (= :svar.core/stream-semantic-timeout (:type data)) (true? (:first-token-timeout? data)))))

(defn- websocket-upgrade-refused?
  "True when the handshake was refused with 426 Upgrade Required: this endpoint
   serves no WebSocket at all, so every later handshake of this session would be
   refused the same way. Codex switches such a session to HTTP immediately
   instead of retrying the upgrade."
  [error]
  (let [data (ex-data error)]
    (and (= :svar.session/transport-unavailable (:type data)) (= 426 (:status data)))))

(defn- session-retry-sleep!
  "Waits before reconnect `attempt` (1-based) with the full-jitter shape the HTTP
   ladder uses. `:websocket-retry-delay-ms` 0 turns the wait off. A caller cancel
   interrupts the backoff in at most one 50ms slice."
  [attempt opts]
  (let [base
        (long (or (:websocket-retry-delay-ms opts) SESSION_WEBSOCKET_RETRY_DELAY_MS))

        delay-ms
        (if (pos? base)
          (long (failure/backoff-ms (* base (bit-shift-left 1 (dec (long attempt))))
                                    SESSION_WEBSOCKET_MAX_RETRY_DELAY_MS))
          0)

        cancel-fn
        *cancel-fn*]

    (loop [remaining delay-ms]
      (when (caller-cancel-requested? cancel-fn)
        (throw (ex-info "Responses WebSocket reconnect cancelled by caller."
                        {:type :svar.core/stream-cancelled
                         :stream? true
                         :transport :websocket
                         :phase :reconnect-backoff})))
      (when (pos? remaining)
        (let [slice (if cancel-fn (min remaining (long watchdog-tick-ms)) remaining)]
          (Thread/sleep slice)
          (recur (- remaining slice)))))))

(defn- responses-websocket-session-completion!
  "Runs ONE turn on the session's socket, with Codex's stream-retry ladder.

   An interrupted turn reconnects and replays the canonical history, up to
   `:websocket-max-retries` times with a jittered wait between attempts. Only
   when that budget is spent - or when the endpoint refused the upgrade outright
   - does the session give the WebSocket up (`disable-session-websockets!`), so
   the caller degrades to HTTP/SSE ONCE for the rest of the session instead of
   paying a doomed handshake on every turn. Like Codex, EVERY terminal stream
   error aborts that physical socket before either a replay or a later turn can
   use it; the logical session, canonical history, and prompt-cache key survive."
  [transport-state request-body delta-input opts]
  (rotate-aged-session-socket! transport-state opts)
  (let [stable
        (stable-session-request request-body)

        prior
        @transport-state

        full-input
        (:input request-body)

        warmup-continuation?
        (and (not (:session-reset? opts))
             (:cursor prior)
             (= stable (:stable prior))
             (= full-input (:warmup-input prior)))

        continue?
        (and (not (:session-reset? opts))
             (:cursor prior)
             (= stable (:stable prior))
             (nil? (:warmup-input prior)))

        connect-opts
        (select-keys opts
                     [:base-url :responses-path :api-key :headers :timeout-ms
                      :websocket-handshake-timeout-ms])

        max-retries
        (long (or (:websocket-max-retries opts) SESSION_WEBSOCKET_MAX_RETRIES))

        prewarm?
        (and (not= false (:websocket-prewarm? opts)) (not (:prewarmed? prior)) (not continue?))

        ;; The caller gets the restart as a stream event, which a caller may not
        ;; log. Keep a record here too: without it, a turn that reconnected left no
        ;; Svar line in the caller's log.
        restart!
        (let [notify! (or (:session-restart! opts)
                          (fn [_]
                            nil))]
          (fn [event]
            (trove/log! {:level :warn
                         :id ::websocket-session-restart
                         :data (log-data (assoc event :transport :websocket))
                         :msg "Responses WebSocket turn restarts on a new socket"})
            (notify! event)))

        rate-limits!
        (fn [snapshot]
          (swap! transport-state assoc :rate-limits snapshot)
          (when-let [notify! (:session-on-rate-limits opts)]
            (notify! {:event/type :llm.session/rate-limits
                      :rate-limits snapshot
                      :content ""
                      :done? false})))

        perform!
        (fn [socket input cursor warmup? continuation?]
          (let [turn-state
                (:turn-state @transport-state)

                payload
                (json/write-json-str
                  (cond-> (session-request-body request-body input cursor turn-state)
                    warmup?
                    (assoc :generate false)))]

            (record-session-websocket-request! transport-state warmup? cursor)
            ((:send! socket) payload)
            (receive-websocket-response!
              socket
              {:timeout-ms (or (:idle-timeout-ms opts) (:timeout-ms opts) Long/MAX_VALUE)
               :semantic-timeout-ms (:semantic-timeout-ms opts)
               :first-token-timeout-ms (when continuation?
                                         (long (or (:websocket-warmup-first-token-timeout-ms opts)
                                                   SESSION_WARMUP_FIRST_TOKEN_TIMEOUT_MS)))
               :on-chunk (when-not warmup? (:on-chunk opts))
               :on-rate-limits rate-limits!
               :on-turn-state (when-not warmup? #(remember-codex-turn-state! transport-state %))
               :url (:url socket)})))]

    (loop [input
           (cond warmup-continuation? []
                 continue? delta-input
                 :else full-input)

           cursor
           (when (or warmup-continuation? continue?) (:cursor prior))

           retries
           0

           warmup?
           prewarm?

           cursor-resets
           0

           ;; True while the attempt continues a prewarmed response with an
           ;; empty delta - the one request that gets a first-token deadline.
           continuation?
           warmup-continuation?]

      (let [outcome (try {:result (perform! (session-socket! transport-state connect-opts)
                                            input
                                            cursor
                                            warmup?
                                            continuation?)}
                         (catch InterruptedException e
                           {:error (websocket-interrupt-error! transport-state e)})
                         (catch Throwable e {:error e}))]
        (if-let [result (:result outcome)]
          (let [response-id (get-in result [:http-response :parsed "id"])]
            (if warmup?
              (do (swap! transport-state assoc
                    :prewarmed? true
                    :stable stable
                    :cursor response-id
                    :warmup-input full-input)
                  ;; The warmup already supplied the full first request. The inference
                  ;; continues that response with an empty input delta.
                  (recur (if response-id [] full-input)
                         response-id
                         retries
                         false
                         cursor-resets
                         (some? response-id)))
              (do (swap! transport-state #(-> %
                                              (assoc :stable stable
                                                     :cursor response-id)
                                              (dissoc :warmup-input)))
                  (cond-> result
                    (:rate-limits @transport-state)
                    (assoc :rate-limits (:rate-limits @transport-state))))))
          (let [error (:error outcome)
                attempt (inc (long retries))
                budget? (<= attempt max-retries)
                cursor-budget? (< (long cursor-resets) (long SESSION_CURSOR_RESET_ALLOWANCE))]

            (cond (websocket-upgrade-refused? error)
                  (do (disable-session-websockets! transport-state) (throw error))
                  ;; The prewarmed response never started generating. Nothing was
                  ;; streamed, so the replay is free of duplicates; the warmup is
                  ;; spent and the full request goes out on a fresh socket, the way
                  ;; a warmup that errored does (vis session 3e6d4d85, 2026-09-07:
                  ;; without this only the caller's 120s watchdog ended the turn).
                  (and continuation? (warmup-continuation-stalled? error))
                  (do
                    (close-session-socket! transport-state :abort)
                    (swap! transport-state assoc :prewarmed? true)
                    (restart!
                      {:reason :warmup-stalled :attempt 1 :max-retries 1 :error (ex-message error)})
                    (recur full-input nil retries false cursor-resets false))
                  ;; A caller cancellation or watchdog abort is deliberate, never
                  ;; a reconnect/fallback signal. Drop the physical stream exactly
                  ;; once and preserve the typed outcome for the router/caller.
                  (contains? failure/DELIBERATE_STREAM_ABORT_TYPES (:type (ex-data error)))
                  (do (close-session-socket! transport-state :abort) (throw error))
                  ;; RFC 6455 status 1009 is a verdict on this exact frame. Replaying
                  ;; the same cursorless JSON on five fresh sockets cannot change it;
                  ;; the outer session transport seeds the chain over HTTP instead.
                  (websocket-message-too-large? error)
                  (do (close-session-socket! transport-state :abort) (throw error))
                  ;; Codex treats every terminal stream error as poisoning the physical
                  ;; stream. A forgotten cursor is recoverable because canonical history
                  ;; is ours, but its full replay starts on a NEW socket; reusing the
                  ;; rejected stream is what made ChatGPT reject the replay again.
                  (and cursor (previous-response-missing? error) cursor-budget?)
                  (do (close-session-socket! transport-state :abort)
                      (bump-session-counter! transport-state :cursor-resets)
                      (restart! {:reason :cursor-rejected
                                 :attempt (inc (long cursor-resets))
                                 :max-retries SESSION_CURSOR_RESET_ALLOWANCE
                                 :error (ex-message error)})
                      (recur full-input nil retries false (inc (long cursor-resets)) false))
                  ;; A handshake that never completes is a wedged shared client, not a
                  ;; slow provider. The client was already retired; the FIRST timeout in
                  ;; a session earns one reconnect on the fresh client, a second one
                  ;; proves the WebSocket path is dead here and the session stays on
                  ;; HTTP instead of burning the whole ladder at 20s per rung.
                  (websocket-handshake-timeout? error)
                  (do (bump-session-counter! transport-state :handshake-timeouts)
                      (close-session-socket! transport-state :abort)
                      (if (and budget?
                               (= 1
                                  (get-in @transport-state
                                          [:transport-counters :handshake-timeouts])))
                        (do (bump-session-counter! transport-state :reconnects)
                            (restart! {:reason :reconnect
                                       :attempt attempt
                                       :max-retries max-retries
                                       :error (ex-message error)})
                            (recur full-input nil attempt false cursor-resets false))
                        (do (disable-session-websockets! transport-state) (throw error))))
                  (and (websocket-retryable-error? error) budget?)
                  (do (bump-session-counter! transport-state :reconnects)
                      (close-session-socket! transport-state :abort)
                      (session-retry-sleep! attempt opts)
                      (restart! (merge {:reason :reconnect
                                        :attempt attempt
                                        :max-retries max-retries
                                        :error (ex-message error)}
                                       (websocket-close-details error)))
                      (recur full-input nil attempt false cursor-resets false))
                  (websocket-retryable-error? error)
                  (do (disable-session-websockets! transport-state) (throw error))
                  warmup?
                  ;; Prewarm is an optimization, never a prerequisite for inference.
                  ;; Its terminal error still invalidates the physical stream; mark the
                  ;; optimization spent, reopen, and send the real full request.
                  (do (close-session-socket! transport-state :abort)
                      (swap! transport-state assoc :prewarmed? true)
                      (recur full-input nil retries false cursor-resets false))
                  :else
                  ;; The router may retry a provider verdict (429/5xx), or the next user
                  ;; may switch models after a terminal 4xx. Neither may inherit the
                  ;; stream that emitted the terminal frame.
                  (do (close-session-socket! transport-state :abort) (throw error)))))))))

(defn- responses-session-completion!
  "One turn of an explicit session. Small cursorless requests and every delta use
   WebSocket. A canonical replay larger than the JDK client's safe uncompressed
   frame budget uses HTTP for that turn, but the session stays WebSocket-eligible:
   once folding or history replacement makes the replay smaller, it starts a new
   socket chain there.

   A turn that STARTS OVER says so on the caller's own streaming callback - one
   `{:event/type :llm.session/stream-restarted :restarted? true :content \"\"}`
   map carrying the reason and the ladder position, the way Codex reports
   `Reconnecting... n/N`. Every attempt streams its own cumulative text from
   zero, so without that signal a consumer appending deltas would keep the text
   of an attempt the transport threw away."
  [transport-state request-body delta-input opts http-fallback!]
  (let [progress
        (:session-progress opts)

        notify!
        (:session-on-restart opts)

        on-chunk
        (:on-chunk opts)

        stable
        (stable-session-request request-body)

        prior
        @transport-state

        full-request?
        (or (:session-reset? opts) (nil? (:cursor prior)) (not= stable (:stable prior)))

        ;; Live JDK probes above 262144 bytes reached provider request validation.
        ;; Lack of permessage-deflate is not evidence of a payload ceiling: only
        ;; an explicit limit or a server 1009 close justifies size-based HTTP routing.
        configured-max-full-request-bytes
        (when-some [ceiling (:websocket-max-full-request-bytes opts)]
          (max 0 (long ceiling)))

        learned-max-full-request-bytes
        (:websocket-full-request-ceiling prior)

        max-full-request-bytes
        (cond (and configured-max-full-request-bytes (number? learned-max-full-request-bytes))
              (min (long configured-max-full-request-bytes) (long learned-max-full-request-bytes))
              (number? learned-max-full-request-bytes) (long learned-max-full-request-bytes)
              :else configured-max-full-request-bytes)

        canonical-request-bytes
        (delay (session-request-payload-bytes request-body (:turn-state prior)))

        oversized-full-request?
        (boolean (and full-request?
                      max-full-request-bytes
                      (> (long @canonical-request-bytes) (long max-full-request-bytes))))

        restart!
        (fn restart! ([] (restart! nil)) ([event] (let [restarted? (and progress
                                                                        (compare-and-set! progress
                                                                                          true
                                                                                          false))]
                                                    (when (and notify! (or event restarted?))
                                                      (notify! (merge {:event/type
                                                                       :llm.session/stream-restarted
                                                                       :restarted? true
                                                                       :content ""
                                                                       :reasoning nil
                                                                       :tool-input nil
                                                                       :done? false}
                                                                      event))))))

        run-http!
        (fn [oversized-data]
          (when oversized-data
            ;; The old provider cursor describes a different canonical chain. HTTP is
            ;; intentionally one-turn, but no later delta may continue that old socket.
            (close-session-socket! transport-state :abort)
            (bump-session-counter! transport-state :oversized-http-requests)
            (trove/log! {:level :info
                         :id ::session-oversized-http
                         :data (log-data (merge {:transport :http} oversized-data))
                         :msg "oversized Responses session request sent over HTTP"}))
          (swap! transport-state assoc :last-request-transport :http)
          (let [turn-state
                (:turn-state @transport-state)

                result
                (http-fallback! (cond-> {}
                                  turn-state
                                  (assoc CODEX_TURN_STATE_HEADER turn-state)))]

            (when-let [value (header-value-ci (get-in result [:http-response :headers])
                                              CODEX_TURN_STATE_HEADER)]
              (remember-codex-turn-state! transport-state value))
            result))

        opts
        (cond-> (assoc opts :session-restart! restart!)
          (and on-chunk progress)
          (assoc :on-chunk
            (fn [chunk]
              (reset! progress true)
              (on-chunk chunk))))]

    ;; The router may re-enter this turn after its own ladder slept; a stream it
    ;; already fed the caller starts over here too.
    (restart!)
    (cond (:http-only? @transport-state) (run-http! nil)
          oversized-full-request? (run-http! {:reason :oversized-full-request
                                              :request-bytes @canonical-request-bytes
                                              :max-request-bytes max-full-request-bytes})
          :else
          (try
            (responses-websocket-session-completion! transport-state request-body delta-input opts)
            (catch Throwable error
              (cond
                (websocket-message-too-large? error)
                (let [close-data
                      (websocket-close-details error)

                      learned-ceiling
                      (max 0 (dec (long @canonical-request-bytes)))]

                  (close-session-socket! transport-state :abort)
                  (swap! transport-state update
                    :websocket-full-request-ceiling
                    (fn [current]
                      (if (number? current) (min (long current) learned-ceiling) learned-ceiling)))
                  (restart! (merge {:reason :oversized-http :error (ex-message error)} close-data))
                  (run-http! (merge {:reason :message-too-large
                                     :request-bytes @canonical-request-bytes
                                     :max-request-bytes learned-ceiling}
                                    close-data)))
                (websocket-retryable-error? error)
                (do (close-session-socket! transport-state :abort)
                    (bump-session-counter! transport-state :http-fallbacks)
                    (restart! (merge {:reason :http-fallback :error (ex-message error)}
                                     (websocket-close-details error)))
                    (run-http! nil))
                :else (throw error)))))))

(defn- codex-responses-path?
  "True for the ChatGPT Codex Responses endpoint. It owns output formatting and
   rejects the output-budget control, so svar strips that control there."
  [responses-path]
  (= "/codex/responses" responses-path))

(defn openai-responses-completion
  "Low-level OpenAI Responses transport.

   Caller owns request-body construction. svar handles URL resolution,
   HTTP POST, SSE accumulation, response extraction, reasoning fallback,
   and normalized return shape.

   Params:
   `request-body` - Map. Responses API request body.
   `opts` - Map:
     - :api-key         - Bearer token.
     - :base-url        - Provider base URL.
     - :responses-path  - Endpoint path, default `/responses`.
     - :headers         - Extra headers merged over the default auth headers.
     - :timeout-ms          - Whole-request timeout.
     - :ttft-timeout-ms     - Pre-headers timeout.
     - :first-byte-timeout-ms - Post-headers wait for the first stream byte.
     - :idle-timeout-ms     - Inter-chunk timeout after the first byte.
     - :semantic-timeout-ms - Maximum time without meaningful model progress.
                              SSE heartbeats do not reset this deadline.
     - :on-chunk            - Optional streaming callback.

   Returns same normalized shape as `chat-completion`:
   {:content :reasoning :provider-state :api-usage :http-response}"
  [request-body
   {:keys [api-key base-url responses-path headers timeout-ms ttft-timeout-ms first-byte-timeout-ms
           idle-timeout-ms semantic-timeout-ms on-chunk]
    :or {responses-path "/responses"
         timeout-ms router/DEFAULT_TIMEOUT_MS
         ttft-timeout-ms router/DEFAULT_TTFT_TIMEOUT_MS
         idle-timeout-ms router/DEFAULT_IDLE_TIMEOUT_MS
         semantic-timeout-ms router/DEFAULT_SEMANTIC_TIMEOUT_MS}
    :as opts}]
  (let [first-byte-timeout-ms
        (validated-first-byte-timeout-ms (if (contains? opts :first-byte-timeout-ms)
                                           first-byte-timeout-ms
                                           router/DEFAULT_FIRST_BYTE_TIMEOUT_MS))

        url
        (responses-url base-url responses-path)

        model
        (:model request-body)

        codex?
        (codex-responses-path? responses-path)

        stream?
        (or on-chunk codex?)

        request-body
        (cond-> request-body
          ;; Codex CLI sends no output-token cap, so the Codex backend gets none.
          ;; It accepts the `text` envelope (verbosity and format) like Codex CLI.
          codex?
          (dissoc :max_tokens :max_output_tokens)

          stream?
          (assoc :stream true))

        http-headers
        (merge {"Authorization" (str "Bearer " api-key) "Content-Type" "application/json"}
               (when stream? {"Accept" "text/event-stream"})
               headers)

        llm-request
        {:model model :base-url base-url :responses-path responses-path}]

    (trove/log! {:level :info
                 :data (log-data {:model model
                                  :url url
                                  :timeout-ms timeout-ms
                                  :ttft-timeout-ms ttft-timeout-ms
                                  :first-byte-timeout-ms first-byte-timeout-ms
                                  :idle-timeout-ms idle-timeout-ms
                                  :semantic-timeout-ms semantic-timeout-ms
                                  :stream? (boolean stream?)})
                 :msg "responses request dispatched"})
    (try
      (if stream?
        (binding [*stream-semantic-timeout-ms*
                  semantic-timeout-ms

                  *stream-first-byte-timeout-ms*
                  first-byte-timeout-ms]

          (http-post-stream! url
                             request-body
                             http-headers
                             timeout-ms
                             ttft-timeout-ms
                             idle-timeout-ms
                             extract-stream-delta
                             (when on-chunk
                               (fn [{:keys [content-acc reasoning-acc tool-args-acc
                                            tool-call-preview provider-state api-usage
                                            thinking-alive?]}]
                                 (on-chunk (cond-> {:content content-acc
                                                    :reasoning (nonblank-str reasoning-acc)
                                                    :tool-input (nonblank-str tool-args-acc)
                                                    :tool-call-preview tool-call-preview
                                                    :provider-state provider-state
                                                    :api-usage api-usage
                                                    :done? false}
                                             thinking-alive?
                                             (assoc :thinking-alive? true)))))))
        (extract-response-data (http-post! url request-body http-headers timeout-ms)))
      (catch Exception e
        (if (stream-finalization-error? e)
          (throw e)
          (let [ex-data-map
                (ex-data e)

                response-body
                (when (string? (:body ex-data-map)) (:body ex-data-map))

                api-key-error
                (detect-api-key-error response-body)

                base-message
                (http-error-message e)

                error-message
                (if api-key-error (str api-key-error " (Original: " base-message ")") base-message)]

            (when api-key-error
              (trove/log! {:level :error
                           :id ::api-key-error
                           :data (log-data {:api-key-error api-key-error
                                            :api-key-length (count api-key)
                                            :api-key-prefix
                                            (when api-key
                                              (subs api-key 0 (min 8 (count api-key))))})
                           :msg "detected API key configuration failure"}))
            (anomaly/fault! error-message
                            (cond-> (merge (http-error-data ex-data-map)
                                           {:type :svar.core/http-error :llm-request llm-request})
                              response-body
                              (assoc :body (truncate-error-body response-body))

                              api-key-error
                              (assoc :api-key-error api-key-error)))))))))

(defn- gemini-url
  "Gemini puts the model + method in the path:
   `{base}/models/{model}:generateContent` (or `:streamGenerateContent?alt=sse`)."
  [base-url model stream?]
  (str (str/replace base-url #"/+$" "")
       "/models/"
       model
       (if stream? ":streamGenerateContent?alt=sse" ":generateContent")))

(defn- gemini-call!
  "Shared Gemini transport: `post!` returns the HTTP envelope; `unwrap` maps it
   to the plain Gemini response. Fires one terminal chunk for `:on-chunk` and
   turns a failure into an HTTP fault."
  [post! unwrap {:keys [model base-url on-chunk]}]
  (try (let [result (extract-gemini-response-data (unwrap (post!)))]
         (when on-chunk
           (on-chunk {:content (:content result)
                      :reasoning (:reasoning result)
                      :provider-state nil
                      :api-usage (:api-usage result)
                      :done? false}))
         result)
       (catch Exception e
         (let [ex-data-map
               (ex-data e)

               response-body
               (when (string? (:body ex-data-map)) (:body ex-data-map))

               error-message
               (http-error-message e)]

           (anomaly/fault! error-message
                           (cond-> (merge (http-error-data ex-data-map)
                                          {:type :svar.core/http-error
                                           :llm-request {:model model :base-url base-url}})
                             response-body
                             (assoc :body (truncate-error-body response-body))))))))

(defn gemini-completion
  "Low-level Google Gemini transport (native generateContent). Auth is the
   `x-goog-api-key` header. Returns the same normalized shape as
   `chat-completion` / `openai-responses-completion`:
   {:content :reasoning :tool-calls :assistant-message :api-usage :http-response}.

   NOTE: v1 is non-streaming (`generateContent`). When `:on-chunk` is supplied
   it still does a single non-streaming call and fires one terminal chunk so
   streaming callers keep working; true `streamGenerateContent` SSE is a
   follow-up."
  [request-body
   {:keys [api-key base-url model headers timeout-ms]
    :or {timeout-ms router/DEFAULT_TIMEOUT_MS}
    :as opts}]
  (let [url
        (gemini-url base-url model false)

        http-headers
        (merge {"x-goog-api-key" api-key "Content-Type" "application/json"} headers)]

    (trove/log! {:level :info
                 :data (log-data {:model model :url url :timeout-ms timeout-ms})
                 :msg "gemini request dispatched"})
    (gemini-call! #(http-post! url request-body http-headers timeout-ms) identity opts)))

;; ---------------------------------------------------------------------------
;; Google Cloud Code Assist wire (Antigravity) — Gemini body in an envelope
;; ---------------------------------------------------------------------------
;;
;; `POST {base}/v1internal:generateContent` takes
;; `{project model request requestType userAgent requestId}` where `request` is
;; the native Gemini body, and answers `{"response" <Gemini response>}`. Auth is
;; a Google OAuth Bearer token. The `project` is the account's managed Cloud
;; Code project: `loadCodeAssist` names it, `onboardUser` provisions it.

(def ^:private CLOUD_CODE_IDE_VERSION "2.24.0")

(def ^:private CLOUD_CODE_USER_AGENT
  (str "antigravity/hub/"
       CLOUD_CODE_IDE_VERSION
       " (aidev_client; os_type=darwin; arch=arm64; cl=1000335682)"))

(def ^:private ^:const CLOUD_CODE_TIMEOUT_MS 30000)

(def ^:private ^:const CLOUD_CODE_ONBOARD_ATTEMPTS 5)

(def ^:private ^:const CLOUD_CODE_ONBOARD_DELAY_MS 2000)

(defn- cloud-code-post!
  "POST to `{base}/v1internal:{method}`; returns the HTTP envelope."
  [base-url method body api-key headers timeout-ms]
  (http-post! (str (str/replace base-url #"/+$" "") "/v1internal:" method)
              body
              (merge {"Authorization" (str "Bearer " api-key)
                      "Content-Type" "application/json"
                      "User-Agent" CLOUD_CODE_USER_AGENT}
                     headers)
              timeout-ms))

(defn- cloud-code-project-id
  "Project id from a `cloudaicompanionProject` value: a string or `{\"id\" ..}`."
  [v]
  (non-blank-string (if (map? v) (get v "id") v)))

(defn- cloud-code-tier-id
  "Tier to onboard with: the default allowed tier, the first allowed tier, the
   current tier, then `free-tier`."
  [load-response]
  (let [tiers (get load-response "allowedTiers")]
    (or (some #(when (get % "isDefault") (non-blank-string (get % "id"))) tiers)
        (some #(non-blank-string (get % "id")) tiers)
        (non-blank-string (get-in load-response ["currentTier" "id"]))
        "free-tier")))

(defn- cloud-code-onboard!
  [base-url api-key headers tier-id]
  (loop [attempt 1]
    (let [response (:parsed (cloud-code-post! base-url
                                              "onboardUser"
                                              {:tier_id tier-id
                                               :metadata {:ide_type "ANTIGRAVITY"
                                                          :ide_version CLOUD_CODE_IDE_VERSION
                                                          :ide_name "antigravity"}}
                                              api-key
                                              headers
                                              CLOUD_CODE_TIMEOUT_MS))
          project (when (get response "done")
                    (cloud-code-project-id (get-in response
                                                   ["response" "cloudaicompanionProject"])))]

      (cond project project
            (< attempt (long CLOUD_CODE_ONBOARD_ATTEMPTS))
            (do (Thread/sleep (long CLOUD_CODE_ONBOARD_DELAY_MS)) (recur (inc attempt)))
            :else nil))))

(defonce ^:private cloud-code-projects (atom {}))

(defn- cloud-code-project!
  "The managed Cloud Code project of the account behind `api-key`, cached per
   endpoint and token."
  [base-url api-key headers]
  (let [cache-key (sha256-hex (str base-url "\n" api-key))]
    (or (get @cloud-code-projects cache-key)
        (let [load-response (:parsed (cloud-code-post! base-url
                                                       "loadCodeAssist"
                                                       {:metadata {:ideType "ANTIGRAVITY"}}
                                                       api-key
                                                       headers
                                                       CLOUD_CODE_TIMEOUT_MS))
              project
              (or
                (cloud-code-project-id (get load-response "cloudaicompanionProject"))
                (cloud-code-onboard! base-url api-key headers (cloud-code-tier-id load-response)))]

          (when-not project
            (anomaly/fault! "Cloud Code Assist has no project for this account"
                            {:type :svar.core/http-error :llm-request {:base-url base-url}}))
          ;; Access tokens rotate, so old keys are dead weight: reset, do not grow.
          (swap! cloud-code-projects #(assoc (if (< (count %) 64) % {}) cache-key project))
          project))))

(defn cloud-code-completion
  "Low-level Google Cloud Code Assist transport (Antigravity). Sends the native
   Gemini `request-body` in the Cloud Code envelope with Bearer auth and returns
   the same normalized shape as `gemini-completion`. Non-streaming."
  [request-body
   {:keys [api-key base-url model headers timeout-ms]
    :or {timeout-ms router/DEFAULT_TIMEOUT_MS}
    :as opts}]
  (trove/log! {:level :info
               :data (log-data {:model model :base-url base-url :timeout-ms timeout-ms})
               :msg "cloud code request dispatched"})
  (gemini-call! #(cloud-code-post! base-url
                                   "generateContent"
                                   {:project (cloud-code-project! base-url api-key headers)
                                    :model model
                                    :request request-body
                                    :requestType "agent"
                                    :userAgent "antigravity"
                                    :requestId (str "agent-" (random-uuid))}
                                   api-key
                                   headers
                                   timeout-ms)
                (fn [envelope]
                  (update envelope :parsed #(let [r (get % "response")] (if (map? r) r %))))
                opts))

(defn- cloud-code-models!
  "Model list of `fetchAvailableModels` as `[{\"id\" ..} ..]`; the wire keys it by id."
  [base-url api-key headers]
  (let [response (:parsed (cloud-code-post! base-url
                                            "fetchAvailableModels"
                                            {:project
                                             (cloud-code-project! base-url api-key headers)}
                                            api-key
                                            headers
                                            CLOUD_CODE_TIMEOUT_MS))]
    (mapv (fn [[id m]]
            (assoc (if (map? m) m {}) "id" id))
          (get response "models"))))

(defn- chat-completion-with-retry
  "Calls the LLM API with the direct-call transient retry policy."
  [messages model api-key base-url retry-opts timeout-ms extra-body api-style]
  (let [api-style
        (or api-style :openai-compatible-chat)

        provider-id
        (:provider-id retry-opts)

        llm-headers
        (:llm-headers retry-opts)

        anthropic-oauth?
        (and (= api-style :anthropic) (anthropic-oauth-token? api-key))

        request-body
        (if (= api-style :anthropic)
          (build-anthropic-request-body messages
                                        model
                                        extra-body
                                        {:anthropic-oauth? anthropic-oauth?})
          (build-request-body messages model extra-body))

        input-tokens
        (router/count-messages model messages)

        chat-url
        (make-chat-url base-url api-style)

        headers
        (request-headers api-style api-key provider-id messages llm-headers extra-body)

        extract-fn
        (if (= api-style :anthropic) extract-anthropic-response-data extract-response-data)

        _
        (trove/log! {:level :info
                     :data (log-data {:model model
                                      :input-tokens input-tokens
                                      :max-output-tokens (:max_tokens extra-body)
                                      :timeout-ms timeout-ms})
                     :msg "HTTP request dispatched"})]

    (try
      (with-retry (fn []
                    (try
                      ;; `http-post!` returns a full envelope {:parsed :raw-body :url
                      ;; :status}. `extract-fn` knows how to unwrap it and, crucially,
                      ;; re-emit it under :http-response so callers higher up can
                      ;; attach the raw response to error ex-data (see `ask!*`).
                      (session-chat-completion!
                        api-style
                        request-body
                        headers
                        (fn [body request-headers]
                          (extract-fn (http-post! chat-url body request-headers timeout-ms))))
                      (catch clojure.lang.ExceptionInfo e
                        (when-let [body (:body (ex-data e))]
                          (trove/log! {:level :warn
                                       :id ::llm-error-body
                                       :data (log-data {:status (:status (ex-data e))
                                                        :body-snippet
                                                        (if (string? body)
                                                          (subs body 0 (min 200 (count body)))
                                                          (str body))})
                                       :msg "captured upstream error body snippet"}))
                        (throw e))))
                  retry-opts)
      (catch Exception e
        (when (= :svar.session/invalid-input (:type (ex-data e))) (throw e))
        ;; Check for API key configuration errors
        (let [ex-data-map
              (ex-data e)

              response-body
              (:body ex-data-map)

              api-key-error
              (detect-api-key-error response-body)

              sanitized-request
              {:model model
               :base-url base-url
               :timeout-ms timeout-ms
               :api-key-length (count api-key)
               :api-key-prefix (when api-key (subs api-key 0 (min 8 (count api-key))))
               :messages (sanitize-messages-for-logging messages)}

              base-message
              (http-error-message e)

              error-message
              (if api-key-error (str api-key-error " (Original: " base-message ")") base-message)]

          (when api-key-error
            (trove/log! {:level :error
                         :id ::api-key-error
                         :data (log-data {:api-key-error api-key-error
                                          :api-key-length (count api-key)
                                          :api-key-prefix
                                          (when api-key (subs api-key 0 (min 8 (count api-key))))})
                         :msg "detected API key configuration failure"}))
          (anomaly/fault! error-message
                          (cond-> (merge (dissoc (ex-data e) :request)
                                         {:type :svar.core/http-error
                                          :llm-request sanitized-request})
                            api-key-error
                            (assoc :api-key-error api-key-error))))))))

;; =============================================================================
;; SSE Streaming
;; =============================================================================

(def ^:private sse-done ::sse-done)

(defn- parse-sse-data
  "Parses an SSE data payload. Returns parsed JSON map, `sse-done`, or nil.
   Keys stay the wire's strings - see `http-post!` for why svar never interns
   a provider response."
  [^String data-str]
  (let [trimmed (str/trim data-str)]
    (cond (= trimmed "[DONE]") sse-done
          (str/blank? trimmed) nil
          :else (try (json/read-json trimmed :key-fn identity) (catch Exception _ nil)))))

(defn- sse-field-line
  "Parses one SSE line into `{:field f :value v}`. Comments return nil.
   Per SSE spec, only one optional ASCII space after `:` is stripped;
   tabs are preserved."
  [^String line]
  (when-not (str/starts-with? line ":")
    (let [idx (.indexOf line ":")]
      (if (neg? idx)
        {:field line :value ""}
        (let [raw (subs line (inc idx))]
          {:field (subs line 0 idx) :value (if (str/starts-with? raw " ") (subs raw 1) raw)})))))

(defn- parse-sse-event
  "Parses aggregated SSE event fields. Joins multi-line `data:` with LF
   and injects `event:` as `:type` when provider data omits one."
  [event-type data-lines]
  (when (seq data-lines)
    (let [parsed (parse-sse-data (str/join "\n" data-lines))]
      (cond (= sse-done parsed) sse-done
            (and (map? parsed) (seq event-type)) (cond-> (assoc parsed :sse-event-type event-type)
                                                   (nil? (get parsed "type"))
                                                   (assoc "type" event-type))
            :else parsed))))

(defn- stream-event-type [chunk] (or (get chunk "type") (get chunk "object")))

(defn- stream-finish-reason
  [chunk]
  (or (get chunk "finish_reason")
      (get chunk "finish-reason")
      (get-in chunk ["choices" 0 "finish_reason"])
      (get-in chunk ["choices" 0 "finish-reason"])
      ;; Anthropic message_delta: {:delta {:stop_reason "end_turn"|"max_tokens"|…}}.
      ;; Without it every Anthropic stream finalized with finish-reason nil —
      ;; a max_tokens truncation was indistinguishable from a clean end_turn
      ;; when diagnosing empty-content responses (vis session 372994ce).
      (get-in chunk ["delta" "stop_reason"])
      (get-in chunk ["response" "status"])
      (get chunk "status")))

(defn- stream-stop-details
  "Anthropic `stop_details` object riding the terminal `message_delta`, else
   nil. Present ONLY when `stop_reason` is `refusal` (null for every other stop
   reason), it names the safety category and a human explanation:
   `{\"type\" \"refusal\" \"category\" \"cyber\" \"explanation\" \"…\"}`. Both
   `category` and `explanation` may be null even on a refusal (an uncategorised
   decline). Parsed with `:key-fn identity`, so keys are strings. Non-Anthropic
   wires never carry it and return nil."
  [chunk]
  (or (get-in chunk ["delta" "stop_details"]) (get chunk "stop_details")))

(def ^:private nonterminal-stream-statuses #{"in_progress" "queued" "running"})

(def ^:private progress-only-event-types
  "Events that prove model progress without text: the model opened a message or a
   new output item, for example a reasoning item without a summary."
  #{"message_start" "response.output_item.added"})

(defn- stream-semantic-event?
  "True only when a parsed event advances model output or terminates the response.
   Transport notices, rate-limit snapshots and repeated provider state are liveness,
   not semantic progress."
  [parsed extracted content-piece reasoning-piece]
  (let [event-type
        (stream-event-type parsed)

        finish-reason
        (stream-finish-reason parsed)

        terminal-finish?
        (and finish-reason (not (contains? nonterminal-stream-statuses finish-reason)))]

    (boolean (or (seq content-piece)
                 (seq reasoning-piece)
                 (seq (:tool-args-delta extracted))
                 (:tool-call-preview extracted)
                 (contains? progress-only-event-types event-type)
                 terminal-finish?
                 (:terminal? extracted)
                 (:incomplete? extracted)))))

(defn- stream-silent-progress?
  "True when a semantic event carries no text: a new output item, a message start
   or a tool-call preview.

   It still moves the semantic deadline here, so the caller must also see it, as a
   chunk with `:thinking-alive?`. A caller stall clock that sees only text then
   counts a longer silence than this watchdog. Measured (vis CTB round m14c,
   2026-10-27): Vis saw 300 s of silence and Svar's 240 s deadline never fired."
  [parsed extracted content-piece reasoning-piece]
  (boolean (and (not (seq content-piece))
                (not (seq reasoning-piece))
                (not (seq (:tool-args-delta extracted)))
                (or (:tool-call-preview extracted)
                    (contains? progress-only-event-types (stream-event-type parsed))))))

(defn- stream-thinking-open?
  "Whether an Anthropic thinking block is open after the parsed event, given
   `open?` before it. A `thinking` block start opens it; any other block start
   and every `content_block_stop` close it."
  [open? parsed]
  (case (stream-event-type parsed)
    "content_block_start"
    (= "thinking" (get-in parsed ["content_block" "type"]))

    "content_block_stop"
    false

    open?))

(defn- stream-thinking-keepalive?
  "True for a `ping` that arrives while a thinking block is open.

   With the thinking display omitted, Anthropic streams no thinking text for
   minutes, and this keepalive is the only sign that the model still works. It
   counts as model progress, so long hidden thinking does not trip the semantic
   deadline. A ping outside a thinking block stays transport liveness, and the
   idle watchdog still closes a connection that sends nothing."
  [open? parsed]
  (boolean (and open? (= "ping" (stream-event-type parsed)))))

(defn- stream-failed-error
  "Provider-failure payload carried by an OpenAI Responses `response.failed`
   (or bare SSE `error`) event, else nil. The OpenAI Codex CLI parses this SAME
   event into a typed, rate-limit-aware error; pre-fix svar dropped it in the
   `:else` extractor branch, the stream ended \"cleanly\" with no output, and
   the turn was misread as an EMPTY REPLY — blind same-model resends hiding
   the provider's actual error (rate limit, upstream failure)."
  [parsed]
  (let [event-type
        (stream-event-type parsed)

        failed?
        (or (= "response.failed" event-type)
            (= "error" event-type)
            (= "failed" (get-in parsed ["response" "status"])))]

    (when failed?
      (let [err (or (get-in parsed ["response" "error"])
                    (get parsed "error")
                    (when (= "error" event-type) parsed))]
        {:code (some-> (or (get err "code") (get err "type"))
                       str)
         :message (or (get err "message") "provider reported stream failure")
         :event-type event-type}))))

(defn- stream-finalization-summary
  [{:keys [terminal incomplete last-event-type last-finish-reason stop-details content-acc
           reasoning-acc response]}]
  (cond-> {:terminal? (boolean terminal)
           :terminal-kind (:kind terminal)
           :terminal-event-type (:event-type terminal)
           :last-event-type last-event-type
           :finish-reason last-finish-reason
           :incomplete? (boolean incomplete)
           :incomplete-reason (:reason incomplete)
           :content-acc-len (.length ^StringBuilder content-acc)
           :reasoning-acc-len (.length ^StringBuilder reasoning-acc)}
    stop-details
    (assoc :stop-details stop-details)

    response
    (assoc :http-status (:status response))))

(defn- extract-stream-delta
  "Extracts content and reasoning deltas from a streaming SSE chunk."
  [chunk]
  (if-let [event-type (get chunk "type")]
    (cond (= "response.output_text.delta" event-type)
          ;; Preserve exact stream deltas. A whitespace-only delta can be
          ;; semantically required source, e.g. `:max-lines` + ` ` + `260`.
          ;; Generic text extractors drop blank strings; streaming must not.
          {:content-delta (get chunk "delta")
           :reasoning-delta nil
           :content-fallback nil
           :reasoning-fallback nil
           :api-usage (normalize-openai-usage (get chunk "usage"))}
          (= "response.output_text.done" event-type) {:content-delta nil
                                                      :reasoning-delta nil
                                                      :content-fallback (some-> (get chunk "text")
                                                                                content-part-text)
                                                      :reasoning-fallback nil
                                                      :api-usage (normalize-openai-usage
                                                                   (get chunk "usage"))}
          ;; Tool-call arguments stream as their own delta event (the function
          ;; arguments, e.g. run_python's `{"code": …}`, arrive piecewise). Surface
          ;; them as `:tool-args-delta` so callers can render the tool call being
          ;; written live, mirroring the anthropic input_json_delta path. The
          ;; finalized tool call still assembles via `output_item.done` below.
          (= "response.function_call_arguments.delta" event-type)
          {:content-delta nil
           :reasoning-delta nil
           :content-fallback nil
           :reasoning-fallback nil
           :tool-args-delta (get chunk "delta")
           :api-usage (normalize-openai-usage (get chunk "usage"))}
          (= "response.reasoning_summary_part.added" event-type)
          {:content-delta nil
           :reasoning-delta (when (:svar/reasoning-summary-part-boundary? chunk) "\n\n")
           :content-fallback nil
           :reasoning-fallback nil
           :api-usage (normalize-openai-usage (get chunk "usage"))}
          (contains? #{"response.reasoning.delta" "response.reasoning.done"
                       "response.reasoning_text.delta" "response.reasoning_text.done"
                       "response.reasoning_summary.delta" "response.reasoning_summary.done"
                       "response.reasoning_summary_text.delta"
                       "response.reasoning_summary_text.done"}
                     event-type)
          {:content-delta nil
           :reasoning-delta (when (str/includes? event-type ".delta")
                              (some-> (get chunk "delta")
                                      streaming-reasoning-delta-text))
           :content-fallback nil
           :reasoning-fallback (when (str/includes? event-type ".done")
                                 (some-> (get chunk "text")
                                         reasoning-part-text))
           :api-usage (normalize-openai-usage (get chunk "usage"))}
          (contains? #{"response.output_item.added" "response.output_item.done"} event-type)
          (let [item (get chunk "item")
                done? (= "response.output_item.done" event-type)
                function-call? (= "function_call" (get item "type"))
                tool-call-preview (when function-call?
                                    {:id (or (get item "call_id") (get item "id"))
                                     :name (get item "name")})
                ;; A completed `function_call` item carries its full arguments
                ;; here — codex with `store:false` does NOT echo it on
                ;; `response.completed`, so this is the only place to catch it.
                tool-call (when done? (function-call-item->tool-call item))]

            {:content-delta nil
             :reasoning-delta nil
             :content-fallback nil
             :reasoning-fallback (when (and (= "reasoning" (get item "type")) done?)
                                   (reasoning-part-text item))
             ;; `output_item.added` identifies the native call before argument
             ;; deltas arrive. Preserve that identity separately from reasoning/text.
             :tool-call-preview tool-call-preview
             :provider-state (cond tool-call {:provider :openai-responses :tool-calls [tool-call]}
                                   done? (reasoning-item-provider-state item))
             :api-usage (normalize-openai-usage (get chunk "usage"))})
          (contains? #{"response.completed" "response.done" "response.incomplete"} event-type)
          (let [response (get chunk "response")]
            {:content-delta nil
             :reasoning-delta nil
             :content-fallback (response-output-text response)
             :reasoning-fallback (response-output-reasoning response)
             ;; Output items already arrived on `output_item.done`; the snapshot
             ;; only names the provider and carries usage and status.
             :provider-state {:provider :openai-responses}
             :api-usage (normalize-openai-usage (or (get response "usage") (get chunk "usage")))
             :terminal? true
             :incomplete? (= "response.incomplete" event-type)
             :incomplete-reason (or (get-in response ["incomplete_details" "reason"])
                                    (get-in response ["incomplete-details" "reason"]))})
          :else {:content-delta nil
                 :reasoning-delta nil
                 :content-fallback nil
                 :reasoning-fallback nil
                 :api-usage (normalize-openai-usage (get chunk "usage"))})
    (let [delta (get-in chunk ["choices" 0 "delta"])
          raw-content (get delta "content")
          reasoning (or (get delta "reasoning_content")
                        (get delta "reasoning")
                        (get delta "reasoning_text")
                        (get delta "reasoning_summary"))
          tool-frags (get delta "tool_calls")
          first-tool-frag (first tool-frags)
          tool-name (not-empty (get-in first-tool-frag ["function" "name"]))
          tool-call-id (not-empty (get first-tool-frag "id"))
          tool-call-preview (not-empty (cond-> {}
                                         tool-call-id
                                         (assoc :id tool-call-id)

                                         tool-name
                                         (assoc :name tool-name)))]

      {:content-delta (cond
                        ;; Preserve exact string deltas, including a
                        ;; single-space token between adjacent code tokens.
                        (string? raw-content) raw-content
                        (sequential? raw-content) (content-blocks-text raw-content)
                        :else nil)
       :reasoning-delta (or (streaming-reasoning-delta-text reasoning)
                            (when (sequential? raw-content) (reasoning-blocks-text raw-content)))
       :content-fallback nil
       :reasoning-fallback nil
       ;; Native tool-call fragments accumulate via provider-state; the
       ;; finalizer assembles them (args arrive piecewise, paired by :index).
       :provider-state (when (seq tool-frags)
                         {:provider :openai-chat :tool-call-fragments (vec tool-frags)})
       :tool-call-preview tool-call-preview
       ;; ALSO surface the raw argument fragments as `:tool-args-delta` so the
       ;; streaming loop can render the tool call's arguments live (the same
       ;; live-code affordance the anthropic input_json_delta path gives).
       :tool-args-delta (when (seq tool-frags)
                          (not-empty (str/join (keep #(get-in % ["function" "arguments"])
                                                     tool-frags))))
       :api-usage (normalize-openai-usage (get chunk "usage"))})))

(defn- append-summary-text-to-last-part
  [item delta]
  (let [summary
        (vec (or (get item "summary") []))

        idx
        (dec (count summary))]

    (if (neg? idx)
      (assoc item "summary" [{"type" "summary_text" "text" (or delta "")}])
      (assoc item "summary" (update summary idx update "text" str (or delta ""))))))

(defn- apply-reasoning-summary-part-done
  [item part]
  (if part
    (let [summary (vec (or (get item "summary") []))]
      (if (seq summary)
        (assoc item "summary" (assoc summary (dec (count summary)) part))
        (assoc item "summary" [part])))
    (append-summary-text-to-last-part item "\n\n")))

(defn- enrich-responses-reasoning-event
  [current-reasoning-item event]
  (case (get event "type")
    "response.output_item.added"
    (let [item (get event "item")]
      (when (= "reasoning" (get item "type"))
        ;; Carry the cross-ITEM summary boundary: when a PRIOR reasoning item
        ;; already produced summary text, the FIRST summary part of this new
        ;; item still needs its "\n\n" separator - without it two items' bold
        ;; headlines glue together as `...**` + `**...` (the `****` artifact).
        (reset! current-reasoning-item (cond-> item
                                         (or (:svar/prior-summary? @current-reasoning-item)
                                             (seq (get @current-reasoning-item "summary")))
                                         (assoc :svar/prior-summary? true))))
      event)

    "response.reasoning_summary_part.added"
    (let [boundary? (or (seq (get @current-reasoning-item "summary"))
                        (:svar/prior-summary? @current-reasoning-item))]
      (swap! current-reasoning-item update "summary" (fnil conj []) (get event "part"))
      (cond-> event
        boundary?
        (assoc :svar/reasoning-summary-part-boundary? true)))

    "response.reasoning_summary_text.delta"
    (do (swap! current-reasoning-item append-summary-text-to-last-part (get event "delta")) event)

    "response.reasoning_summary_part.done"
    (do (swap! current-reasoning-item apply-reasoning-summary-part-done (get event "part")) event)

    "response.output_item.done"
    (let [item (get event "item")]
      (if (= "reasoning" (get item "type"))
        (let [merged (merge (dissoc @current-reasoning-item :svar/prior-summary?) item)]
          ;; Keep ONLY the boundary flag alive across the item gap so the next
          ;; reasoning item's first summary part still gets its separator.
          (reset! current-reasoning-item (when (seq (get merged "summary"))
                                           {:svar/prior-summary? true}))
          (assoc event "item" merged))
        event))

    event))

(defn- slurp-input-stream
  "Safely reads an InputStream to string. Returns nil on failure."
  [is]
  (try (slurp is) (catch Exception _ nil)))

(def ^:private watchdog-registry
  "token -> tick-fn for every in-flight stream watchdog. ONE shared
   scheduler ticks over this map, replacing the former 4-daemon-threads-
   per-request model (which fanned out to ~4*N threads under load)."
  (java.util.concurrent.ConcurrentHashMap.))

(def ^:private watchdog-token-seq (java.util.concurrent.atomic.AtomicLong.))

(def ^:private watchdog-lock
  "Guards the decision to arm or stop `watchdog-clock` against a registration."
  (Object.))

(def ^:private watchdog-clock
  "The armed periodic tick, or nil while no stream is watched."
  (atom nil))

(defn- watchdog-tick!
  "One scheduler pass: call every registered tick-fn. A fn returning falsey
   (success/fired/dead) deregisters itself. Each call is isolated so one
   throwing task cannot starve the rest. The pass that finds the registry
   empty stops the clock, so an idle process does not wake 20 times a second."
  []
  (doseq [^java.util.Map$Entry e
          (into [] (.entrySet ^java.util.concurrent.ConcurrentHashMap watchdog-registry))]
    (let [token (.getKey e)
          f (.getValue e)]

      (when-not (try (f) (catch Throwable _ false))
        (.remove ^java.util.concurrent.ConcurrentHashMap watchdog-registry token))))
  (locking watchdog-lock
    (when (.isEmpty ^java.util.concurrent.ConcurrentHashMap watchdog-registry)
      (when-let [^java.util.concurrent.ScheduledFuture clock @watchdog-clock]
        (.cancel clock false)
        (reset! watchdog-clock nil)))))

(defonce ^:private watchdog-scheduler
  ;; Lazy single-thread daemon scheduler. Started on first registration so a
  ;; process that never streams pays nothing. Fixed 50ms tick over all
  ;; requests: one thread, wakeups flat in N (was ~20/s/request just for the
  ;; cancel poll -> 1000/s at 50 streams). `watchdog-clock` runs the tick only
  ;; while a stream is watched.
  (delay (let [tf (reify
                    java.util.concurrent.ThreadFactory
                      (newThread [_ r]
                        (doto (Thread. ^Runnable r "svar-stream-watchdog") (.setDaemon true))))]
           (doto (java.util.concurrent.ScheduledThreadPoolExecutor. 1 tf)
             (.setRemoveOnCancelPolicy true)))))

(defn- register-watchdog!
  "Register `tick-fn` with the shared scheduler; returns a handle token.
   `tick-fn` is invoked every tick and must return truthy to stay armed,
   falsey to disarm (after firing or on success). Lazily boots the scheduler
   and arms its clock."
  [tick-fn]
  (let [token (.getAndIncrement ^java.util.concurrent.atomic.AtomicLong watchdog-token-seq)]
    (locking watchdog-lock
      (.put ^java.util.concurrent.ConcurrentHashMap watchdog-registry token tick-fn)
      (when-not @watchdog-clock
        (reset! watchdog-clock (.scheduleAtFixedRate
                                 ^java.util.concurrent.ScheduledThreadPoolExecutor
                                 @watchdog-scheduler
                                 ^Runnable watchdog-tick!
                                 (long watchdog-tick-ms)
                                 (long watchdog-tick-ms)
                                 java.util.concurrent.TimeUnit/MILLISECONDS))))
    token))

(defn- deregister-watchdog!
  "Remove a watchdog by its handle token. Idempotent and nil-safe."
  [token]
  (when token (.remove ^java.util.concurrent.ConcurrentHashMap watchdog-registry token)))

(defn- start-ttft-watchdog!
  "Arms a TTFT check on the shared scheduler: interrupts `caller` if
   `headers-received?-atom` is still false after `ttft-timeout-ms`. Bounds the
   wait inside `http/post` -> `HttpClient.send` -> `CompletableFuture.get`
   when the upstream accepts the connection but never returns headers.

   Distinct from `start-idle-stream-watchdog!`: that one closes the body
   `InputStream` (unavailable in this phase — the whole reason for a separate
   check). `Thread.interrupt()` on the caller is the lever that reaches the
   parked `CompletableFuture.get` cleanly: `Signaller.block` checks the
   interrupted flag on unpark and surfaces `InterruptedException`, which
   propagates out of `HttpClient.send` as `IOException` (wrapped by
   babashka.http-client as ExceptionInfo). Caller distinguishes via the
   `ttft-fired?-atom` flag we set BEFORE the interrupt; on a successful return
   the caller flips `headers-received?-atom` true and the check disarms.

   Returns a handle token; pass to `deregister-watchdog!` on success."
  [^Thread caller ttft-timeout-ms headers-received?-atom ttft-fired?-atom]
  (let [deadline-ns (+ (System/nanoTime) (* (long ttft-timeout-ms) 1000000))]
    (register-watchdog! (fn []
                          (cond
                            ;; Caller signalled success; disarm without interrupting.
                            @headers-received?-atom false
                            ;; Deadline crossed; recheck flag once more under race-window
                            ;; guard, then fire and disarm.
                            (>= (System/nanoTime) deadline-ns) (do (when-not @headers-received?-atom
                                                                     (reset! ttft-fired?-atom true)
                                                                     (.interrupt caller))
                                                                   false)
                            :else true)))))

(defn- idle-timeout-message
  "The idle watchdog's message, naming the PHASE it fired in: waiting for the
   FIRST stream byte, or waiting for the next one. `suffix` carries the closed
   stream's own message when the abort surfaced as an IOException."
  [fired-ms first-byte? suffix]
  (str (if first-byte?
         (str "Stream first-byte timeout (" fired-ms "ms with no stream bytes)")
         (str "Stream idle timeout (" fired-ms "ms with no bytes)"))
       suffix))

(defn- start-idle-stream-watchdog!
  "Arms an idle check on the shared scheduler: closes `stream` when
   `last-byte-ns-atom` is staler than the threshold for the phase the stream is
   in. Reader loop bumps that atom and flips `bytes-seen?-atom` on every line;
   when the wall-clock gap exceeds the threshold the close kicks the parked
   `.readLine` with an `IOException` and the surrounding catch re-throws as
   `:svar.core/stream-idle-timeout`. On normal completion the caller flips
   `alive?-atom` false and the check disarms without touching the stream.

   TWO phases, because they are not the same failure. AFTER the first byte a
   long gap can be legitimate extended thinking, which is why `idle-timeout-ms`
   is generous. BEFORE it nothing is streaming at all: headers are in, the
   provider owes its opening event (Anthropic's `message_start`, an SSE comment)
   within seconds, and silence there is a wedged connection that has produced
   nothing. Measured: 300 047 ms of it against a zero-length accumulator, five
   minutes spent on a request that never answered. So while `bytes-seen?-atom`
   is false the ceiling is `first-byte-timeout-ms`, and it only ever TIGHTENS
   the wait — the effective threshold is the smaller of the two, and a nil/0
   first-byte value leaves the idle budget alone.

   Why a separate timer, not `HttpRequest.timeout`: the JDK request timeout
   covers headers + total wall-clock, doesn't fire on a mid-stream idle
   (HTTP/2 frames open, no body delta), and on JDK 25 + streaming bodies is
   known to miss entirely. The idle check is signal-driven: stalls surface
   fast, slow-but-progressing reasoning streams keep flowing.

   `on-fire` called once before the close with elapsed-ms, the threshold that
   fired and whether it was the first-byte one; lets the caller stamp telemetry.
   Returns a handle token for shutdown."
  [^java.io.InputStream stream idle-timeout-ms first-byte-timeout-ms last-byte-ns-atom
   bytes-seen?-atom alive?-atom on-fire]
  (register-watchdog!
    (fn []
      (if @alive?-atom
        (let [first-byte?
              (and (not @bytes-seen?-atom)
                   (number? first-byte-timeout-ms)
                   (pos? (long first-byte-timeout-ms)))

              threshold-ms
              (if first-byte?
                (min (long idle-timeout-ms) (long first-byte-timeout-ms))
                (long idle-timeout-ms))

              elapsed-ms
              (long (/ (- (System/nanoTime) (long @last-byte-ns-atom)) 1000000))]

          (if (>= elapsed-ms threshold-ms)
            (do (try (on-fire elapsed-ms threshold-ms first-byte?) (catch Throwable _ nil))
                (try (.close stream) (catch Throwable _ nil))
                false)
            true))
        false))))

(defn- semantic-restart-safe?
  "True when a semantic stall emitted only rewindable reasoning, never answer/tool output."
  [^StringBuilder content-acc ^StringBuilder tool-args-acc tool-call-preview]
  (and (zero? (.length content-acc)) (zero? (.length tool-args-acc)) (empty? tool-call-preview)))

(defn- start-semantic-stream-watchdog!
  "Arms a semantic check on the shared scheduler: closes `stream` if
   model/progress events stop while transport may still emit pings/comments.
   While a first-byte watchdog owns the pre-body phase, semantic timeout is
   ineligible until the transport has produced a byte.
   Returns a handle token for shutdown."
  [^java.io.InputStream stream semantic-timeout-ms last-semantic-ns-atom bytes-seen?-atom
   first-byte-timeout-ms alive?-atom on-fire]
  (register-watchdog!
    (fn []
      (if @alive?-atom
        (let [elapsed-ms (long (/ (- (System/nanoTime) (long @last-semantic-ns-atom)) 1000000))]
          (if (and (>= elapsed-ms (long semantic-timeout-ms))
                   (or @bytes-seen?-atom
                       (not (and (number? first-byte-timeout-ms)
                                 (pos? (long first-byte-timeout-ms))))))
            (do (try (on-fire elapsed-ms) (catch Throwable _ nil))
                (try (.close stream) (catch Throwable _ nil))
                false)
            true))
        false))))

(defn- start-cancel-watchdog!
  "Arms caller-requested cancellation (`*cancel-fn*`) on the shared scheduler.
   Polls `cancel-requested?` each tick; on the first truthy read it sets
   `cancel-fired?` then applies BOTH levers (a blocking socket read ignores
   `Thread.interrupt()`, and a not-yet-arrived body has no stream to close, so
   neither lever alone covers every phase):
     - closes the body `InputStream` if present (`stream-ref`) — unblocks a
       parked `.readLine` mid-stream;
     - interrupts `caller` — unparks the pre-headers `CompletableFuture.get`
       and any retry/backoff `Thread/sleep`.
   Disarms when `alive?-atom` flips false (caller's `finally`) or after firing.
   Returns a handle token for shutdown."
  [^Thread caller cancel-requested? stream-ref cancel-fired? alive?-atom]
  (register-watchdog!
    (fn []
      (if @alive?-atom
        (if (cancel-requested?)
          (do (reset! cancel-fired? true)
              (if-let [s @stream-ref]
                ;; Post-headers: closing the body unblocks the parked
                ;; `.readLine`. Do NOT interrupt — the caller is in OUR read
                ;; loop, and interrupting the shared JDK client's send
                ;; machinery can wedge its SelectorManager, surfacing as
                ;; "selector manager closed" on every LATER send.
                (try (.close ^java.io.InputStream s) (catch Throwable _ nil))
                ;; Pre-headers: no body yet; the caller is parked in
                ;; HttpClient.send -> CompletableFuture.get. Interrupt to
                ;; unpark it (the TTFT lever) — unavoidable here, but rare.
                (try (.interrupt caller) (catch Throwable _ nil)))
              false)
          true)
        false))))

(defn- reclassify-pre-headers-interrupt!
  "Reclassify a RAW `InterruptedException` surfaced by the pre-headers
   `HttpClient.send`. The JDK client is declared `throws InterruptedException`,
   so a caller interrupt can escape UNWRAPPED past the ExceptionInfo/IOException
   catches. Turn OUR OWN watchdog fires into the same typed errors as the
   wrapped paths (`:svar.core/stream-cancelled` / `:svar.core/stream-ttft-timeout`)
   so downstream retry layers don't mistake a bare interrupt for a spurious blip
   and re-send it (doubling the effective stall). A genuinely external interrupt
   is propagated verbatim with the thread's interrupt flag restored.

   `cancel-fired?`/`ttft-fired?` are derefs of the two verdicts. Always throws."
  [^InterruptedException e cancel-fired? ttft-fired? url ttft-timeout-ms]
  (cond @cancel-fired? (do (Thread/interrupted)
                           (throw (ex-info
                                    "Stream cancelled by caller (pre-headers)."
                                    {:type :svar.core/stream-cancelled :stream? true :url url}
                                    e)))
        @ttft-fired? (do (Thread/interrupted)
                         (trove/log! {:level :warn
                                      :id ::stream-ttft-timeout
                                      :data (log-data {:url url :ttft-timeout-ms ttft-timeout-ms})
                                      :msg "TTFT timeout, no headers received"})
                         (throw (ex-info (str "Stream TTFT timeout (" ttft-timeout-ms
                                              "ms with no response headers): " (ex-message e))
                                         {:type :svar.core/stream-ttft-timeout
                                          :stream? true
                                          :url url
                                          :ttft-timeout-ms ttft-timeout-ms
                                          :cause-class (.getName (class e))}
                                         e)))
        :else
        ;; Not our watchdog — a real external interrupt. Restore the flag and
        ;; propagate as-is (clean cancellation).
        (do (.interrupt (Thread/currentThread)) (throw e))))

(defn- http-post-stream!
  "Makes a streaming HTTP POST request. Reads SSE events and fires on-delta
   for each. `headers` - HTTP headers map. `delta-fn` - extracts delta
   from parsed SSE chunk. `ttft-timeout-ms` - optional time-to-first-token
   ceiling for the pre-headers phase (nil/0 disables). `idle-timeout-ms`
   - optional inter-chunk idle ceiling for the post-headers stream
   (nil/0 disables).

   Returns an envelope:
     {:content :reasoning :api-usage
      :http-response {:url :streaming? :status}}
   Mirrors the shape of non-streaming `extract-response-data` so
   downstream callers destructure uniformly. There is no `:raw-body` on
   streaming paths - the SSE chunks are consumed incrementally, so the
   accumulated `:content` / `:reasoning` are the closest analogues."
  [url body headers timeout-ms ttft-timeout-ms idle-timeout-ms delta-fn on-delta]
  (let [_
        (trove/log! {:level :debug
                     :id ::stream-started
                     :data (log-data {:url url
                                      :timeout-ms timeout-ms
                                      :ttft-timeout-ms ttft-timeout-ms
                                      :idle-timeout-ms idle-timeout-ms
                                      :semantic-timeout-ms *stream-semantic-timeout-ms*})
                     :msg "stream HTTP POST dispatched"})

        request-start-ns
        (System/nanoTime)

        caller-thread
        (Thread/currentThread)

        headers-received?
        (atom false)

        ttft-fired?
        (atom false)

        ttft-watchdog
        (when (and (number? ttft-timeout-ms) (pos? (long ttft-timeout-ms)))
          (start-ttft-watchdog! caller-thread ttft-timeout-ms headers-received? ttft-fired?))

        ;; Caller-driven cancellation (bound `*cancel-fn*`). Captured on the
        ;; caller thread so the watchdog (different thread, no dynamic
        ;; binding) can read it. Zero cost when no cancel-fn is bound.
        cancel-fn
        *cancel-fn*

        cancel-requested?
        (fn []
          (boolean (and cancel-fn (try (cancel-fn) (catch Throwable _ false)))))

        cancel-fired?
        (atom false)

        cancel-alive?
        (atom true)

        stream-ref
        (atom nil)

        cancel-watchdog
        (when cancel-fn
          (start-cancel-watchdog! caller-thread
                                  cancel-requested?
                                  stream-ref
                                  cancel-fired?
                                  cancel-alive?))

        ;; A host can interrupt this thread with its stop, before the next
        ;; watchdog tick reads the request. So a failure asks the caller too:
        ;; an interrupt that the caller asked for is a cancel, not a connection error.
        cancelled?
        (fn []
          (or @cancel-fired? (cancel-requested?)))

        response
        (try
          (try
            (with-http-client-heal (fn [client]
                                     (http/post url
                                                {:client client
                                                 ;; STREAMING PIN - never let the transport compress an
                                                 ;; SSE body. babashka.http-client's defaults advertise
                                                 ;; `accept-encoding: gzip, deflate` and wrap the body in
                                                 ;; a GZIPInputStream; a gzip stream cannot yield its
                                                 ;; first line until a whole deflate block is buffered,
                                                 ;; so upstreams that honour it (api.anthropic.com does)
                                                 ;; turn a live token stream into one burst at the end.
                                                 :headers (assoc headers
                                                            "accept-encoding" "identity")
                                                 :body (json/write-json-str body)
                                                 :timeout timeout-ms
                                                 :as :stream})))
            (catch clojure.lang.ExceptionInfo e
              ;; If the TTFT watchdog fired, the interrupt may
              ;; surface as ExceptionInfo wrapping IOException.
              ;; Reclassify before propagating; otherwise convert
              ;; InputStream body to string and re-throw as today.
              (when (cancelled?)
                (Thread/interrupted)
                (throw (ex-info "Stream cancelled by caller (pre-headers)."
                                {:type :svar.core/stream-cancelled :stream? true :url url}
                                e)))
              (if @ttft-fired?
                (do
                  ;; Consume any leftover interrupt so we don't
                  ;; poison unrelated code further up the stack.
                  (Thread/interrupted)
                  (trove/log! {:level :warn
                               :id ::stream-ttft-timeout
                               :data (log-data {:url url :ttft-timeout-ms ttft-timeout-ms})
                               :msg "TTFT timeout, no headers received"})
                  (throw (ex-info (str "Stream TTFT timeout (" ttft-timeout-ms
                                       "ms with no response headers): " (ex-message e))
                                  {:type :svar.core/stream-ttft-timeout
                                   :stream? true
                                   :url url
                                   :ttft-timeout-ms ttft-timeout-ms
                                   :cause-class (.getName (class e))}
                                  e)))
                (if (connection-error? e)
                  (throw (connection-error->ex-info e url))
                  (let [ed
                        (ex-data e)

                        body-str
                        (when (instance? java.io.InputStream (:body ed))
                          (slurp-input-stream (:body ed)))]

                    (throw (ex-info (ex-message e)
                                    (cond-> (dissoc ed :body :request)
                                      body-str
                                      (assoc :body body-str))
                                    (ex-cause e)))))))
            (catch java.io.IOException e
              ;; Same reclassification for raw IOExceptions (the
              ;; JDK may surface InterruptedIOException here).
              (when (cancelled?)
                (Thread/interrupted)
                (throw (ex-info "Stream cancelled by caller (pre-headers)."
                                {:type :svar.core/stream-cancelled :stream? true :url url}
                                e)))
              (if @ttft-fired?
                (do (Thread/interrupted)
                    (trove/log! {:level :warn
                                 :id ::stream-ttft-timeout
                                 :data (log-data {:url url :ttft-timeout-ms ttft-timeout-ms})
                                 :msg "TTFT timeout, no headers received"})
                    (throw (ex-info (str "Stream TTFT timeout (" ttft-timeout-ms
                                         "ms with no response headers): " (ex-message e))
                                    {:type :svar.core/stream-ttft-timeout
                                     :stream? true
                                     :url url
                                     :ttft-timeout-ms ttft-timeout-ms
                                     :cause-class (.getName (class e))}
                                    e)))
                (if (connection-error? e) (throw (connection-error->ex-info e url)) (throw e))))
            (catch InterruptedException e
              ;; The JDK `HttpClient.send` is declared
              ;; `throws InterruptedException` and CAN surface the
              ;; caller interrupt RAW (unwrapped) — our TTFT/cancel
              ;; watchdog lever, or a genuinely external interrupt.
              ;; Neither the ExceptionInfo nor the IOException clause
              ;; above catches it, so without this it escapes as a BARE
              ;; `InterruptedException` — which downstream retry layers
              ;; mistake for a spurious blip and re-send, doubling the
              ;; effective stall. Reclassify OUR OWN watchdog fires into
              ;; the same typed errors as the wrapped paths; propagate a
              ;; genuinely external interrupt verbatim (flag restored).
              (reclassify-pre-headers-interrupt! e
                                                 (delay (cancelled?))
                                                 ttft-fired?
                                                 url
                                                 ttft-timeout-ms))
            (finally
              ;; Order matters: flip the flag BEFORE deregistering so
              ;; a racing tick sees the success and never fires. Then
              ;; deregister so the shared scheduler drops this check.
              (reset! headers-received? true)
              (deregister-watchdog! ttft-watchdog)))
          (catch Throwable error
            ;; No body-reader finally runs when acquiring headers fails. Retire
            ;; the cancellation poll before returning this abandoned request.
            (reset! cancel-alive? false)
            (deregister-watchdog! cancel-watchdog)
            (throw error)))

        _
        (mark-connection-healthy! url)

        ;; Time to response headers and the upstream request id go into every
        ;; progress profile: a long silence before the first token is either the
        ;; upstream holding the request before it answers, or an open stream that
        ;; sends nothing. Only these two facts tell them apart.
        headers-ms
        (long (/ (- (System/nanoTime) request-start-ns) 1000000))

        upstream-request-id
        (failure/header-request-id (:headers response))

        _
        (trove/log! {:level :debug
                     :id ::stream-headers
                     :data (log-data {:url url
                                      :status (:status response)
                                      :headers-elapsed-ms headers-ms
                                      :request-id upstream-request-id})
                     :msg "stream headers received"})

        input-stream
        (:body response)

        ;; Hand the body to the cancel watchdog so it can close it (the only
        ;; way to unblock a parked `.readLine` on a cancel mid-stream).
        _
        (reset! stream-ref input-stream)

        content-acc
        (StringBuilder.)

        reasoning-acc
        (StringBuilder.)

        ;; Accumulates streamed tool-call argument fragments and the identity
        ;; announced before them. Keeping this separate from content/reasoning
        ;; lets callers render a native-call preview without reclassifying text.
        tool-args-acc
        (StringBuilder.)

        tool-call-preview-atom
        (atom nil)

        ;; Diagnostics for a body that is NOT an SSE stream. Some gateways
        ;; (e.g. Z.ai) answer an error with HTTP 200 + a plain JSON body like
        ;; `{"code":500,"msg":"404 NOT_FOUND"}`. Read as a stream that yields
        ;; zero SSE events, the generic "Stream ended before terminal marker."
        ;; hides the real cause. We capture a bounded head of the raw body and
        ;; whether ANY `event:`/`data:` line was seen so finalization can
        ;; surface the actual payload instead.
        raw-head
        (StringBuilder.)

        saw-sse?
        (volatile! false)

        usage-atom
        (atom nil)

        provider-state-atom
        (atom nil)

        current-reasoning-item
        (atom nil)

        thinking-block-open?
        (atom false)

        terminal-event
        (atom nil)

        last-event-type
        (atom nil)

        last-finish-reason
        (atom nil)

        stop-details
        (atom nil)

        incomplete-response
        (atom nil)

        failed-response
        (atom nil)

        last-byte-ns
        (atom (System/nanoTime))

        bytes-seen?
        (atom false)

        ;; Model-progress accounting, shared with the WebSocket reader so the
        ;; semantic deadline and its telemetry cannot exist on one transport
        ;; only. That deadline is a HEURISTIC constant and nothing in the logs
        ;; carried the distribution to tune it against, so the profile records
        ;; time-to-first progress, the longest silence, the phase it fell in and
        ;; how many keepalive-class events arrived - never any model text.
        progress
        (stream-progress-monitor {:content-acc content-acc
                                  :reasoning-acc reasoning-acc
                                  :tool-args-acc tool-args-acc
                                  :started-ns request-start-ns})

        last-semantic-ns
        (:last-semantic-ns progress)

        progress-phase
        (:phase progress)

        progress-profile
        (fn []
          (assoc ((:profile progress))
            :headers-ms headers-ms
            :request-id upstream-request-id))

        idle-fired?
        (atom false)

        idle-fired-ms
        (atom nil)

        idle-first-byte?
        (atom false)

        semantic-fired?
        (atom false)

        watchdog-alive?
        (atom true)

        semantic-timeout-ms
        *stream-semantic-timeout-ms*

        first-byte-timeout-ms
        *stream-first-byte-timeout-ms*

        watchdog
        (when (and (number? idle-timeout-ms) (pos? (long idle-timeout-ms)))
          (start-idle-stream-watchdog!
            input-stream
            idle-timeout-ms
            first-byte-timeout-ms
            last-byte-ns
            bytes-seen?
            watchdog-alive?
            (fn [elapsed-ms threshold-ms first-byte?]
              (reset! idle-fired? true)
              (reset! idle-fired-ms threshold-ms)
              (reset! idle-first-byte? first-byte?)
              (trove/log!
                {:level :warn
                 :id (if first-byte? ::stream-first-byte-timeout ::stream-idle-timeout)
                 :data (log-data {:url url
                                  :idle-timeout-ms idle-timeout-ms
                                  :first-byte-timeout-ms first-byte-timeout-ms
                                  :fired-timeout-ms threshold-ms
                                  :elapsed-ms elapsed-ms
                                  :content-acc-len (.length content-acc)
                                  :reasoning-acc-len (.length reasoning-acc)})
                 :msg (if first-byte? "no first stream byte, closing" "stream idle, closing")}))))

        semantic-watchdog
        (when (and (number? semantic-timeout-ms) (pos? (long semantic-timeout-ms)))
          (start-semantic-stream-watchdog!
            input-stream
            semantic-timeout-ms
            last-semantic-ns
            bytes-seen?
            first-byte-timeout-ms
            watchdog-alive?
            (fn [elapsed-ms]
              (reset! semantic-fired? true)
              (trove/log! {:level :warn
                           :id ::stream-semantic-timeout
                           :data (log-data (merge (progress-profile)
                                                  {:url url
                                                   :semantic-timeout-ms semantic-timeout-ms
                                                   :elapsed-ms elapsed-ms
                                                   :phase (progress-phase)
                                                   :content-acc-len (.length content-acc)
                                                   :reasoning-acc-len (.length reasoning-acc)}))
                           :msg "stream semantic timeout, closing"}))))]

    (try
      (with-open [reader (BufferedReader. (InputStreamReader. ^java.io.InputStream input-stream
                                                              "UTF-8"))]
        (letfn
          [(handle-parsed! [parsed]
             (cond (= sse-done parsed) (do (reset! terminal-event {:kind :done-marker})
                                           (reset! last-semantic-ns (System/nanoTime)))
                   parsed
                   (let [parsed (enrich-responses-reasoning-event current-reasoning-item parsed)
                         {:keys [content-delta reasoning-delta content-fallback reasoning-fallback
                                 tool-args-delta tool-call-preview provider-state api-usage
                                 terminal? incomplete? incomplete-reason]
                          :as extracted}
                         (delta-fn parsed)
                         content-piece (or content-delta
                                           (when (zero? (.length content-acc))
                                             (some-> content-fallback
                                                     content-part-text)))
                         reasoning-piece (or reasoning-delta
                                             (when (zero? (.length reasoning-acc))
                                               (some-> reasoning-fallback
                                                       reasoning-part-text)))
                         thinking-alive? (stream-thinking-keepalive? @thinking-block-open? parsed)]

                     (when-let [event-type (stream-event-type parsed)]
                       (reset! last-event-type event-type))
                     (when-let [finish-reason (stream-finish-reason parsed)]
                       (reset! last-finish-reason finish-reason)
                       ;; Anthropic sends `stop_details` in the SAME terminal
                       ;; `message_delta` as `stop_reason`; capture it so a
                       ;; `refusal` carries its category + explanation into the
                       ;; finalization the blank-reply classifier reads.
                       (when-let [sd (stream-stop-details parsed)]
                         (reset! stop-details sd))
                       (when (and (not @terminal-event)
                                  (not= "message_delta" (stream-event-type parsed))
                                  (not (contains? nonterminal-stream-statuses finish-reason)))
                         (reset! terminal-event {:kind :finish-reason
                                                 :event-type (stream-event-type parsed)})))
                     (when terminal?
                       (reset! terminal-event {:kind :terminal-event
                                               :event-type (stream-event-type parsed)}))
                     (when incomplete?
                       (reset! incomplete-response {:reason incomplete-reason :chunk parsed}))
                     (when-let [err (stream-failed-error parsed)]
                       (reset! failed-response err))
                     (swap! thinking-block-open? stream-thinking-open? parsed)
                     ((:observe! progress)
                       (or thinking-alive?
                           (stream-semantic-event? parsed extracted content-piece reasoning-piece))
                       (stream-event-type parsed))
                     (when content-piece (.append content-acc content-piece))
                     (when reasoning-piece (.append reasoning-acc reasoning-piece))
                     (when tool-args-delta (.append tool-args-acc ^String tool-args-delta))
                     (when tool-call-preview (swap! tool-call-preview-atom merge tool-call-preview))
                     (when provider-state
                       (swap! provider-state-atom merge-provider-state provider-state))
                     (when api-usage (reset! usage-atom api-usage))
                     (when on-delta
                       (on-delta {:content-delta content-piece
                                  :reasoning-delta reasoning-piece
                                  :content-acc (str content-acc)
                                  :reasoning-acc (str reasoning-acc)
                                  :tool-args-acc (str tool-args-acc)
                                  :tool-call-preview @tool-call-preview-atom
                                  :provider-state @provider-state-atom
                                  :api-usage api-usage
                                  ;; A progress event without text keeps the caller's
                                  ;; stall clock in step with the semantic deadline.
                                  :thinking-alive? (or thinking-alive?
                                                       (stream-silent-progress?
                                                         parsed
                                                         extracted
                                                         content-piece
                                                         reasoning-piece))})))))
           (dispatch-event! [event-type data-lines]
             (when-let [parsed (parse-sse-event event-type data-lines)]
               (handle-parsed! parsed)))]
          (loop [event-type nil
                 data-lines []
                 line-count (long 0)
                 last-line-ns (System/nanoTime)]

            (let [line (.readLine reader)
                  now-ns (System/nanoTime)
                  gap-ms (long (/ (- now-ns last-line-ns) 1000000))]

              ;; Reset idle on every observed line: comments, blank
              ;; separators, and data all prove transport liveness.
              (reset! last-byte-ns now-ns)
              ;; First line of the body: the pre-first-byte ceiling stops
              ;; applying and the inter-chunk idle budget takes over.
              (when (and line (not @bytes-seen?)) (reset! bytes-seen? true))
              ;; Caller cancelled while deltas are still flowing: break
              ;; between lines (the watchdog's stream-close covers a parked
              ;; read; this covers a fast stream that never parks). Cheap
              ;; volatile read — set by the cancel watchdog.
              (when @cancel-fired?
                (throw (ex-info "Stream cancelled by caller."
                                {:type :svar.core/stream-cancelled :stream? true :url url})))
              ;; Optional per-line trace. Gated on the cached boolean
              ;; so the disabled path is a single branch with zero
              ;; allocations - measurable improvement at high event
              ;; rates (anthropic delta storms peak >2000 lines/s).
              (when (and stream-line-trace-enabled?
                         (or (>= gap-ms STREAM_LINE_TRACE_GAP_MS)
                             (== 0 (Math/floorMod line-count (long STREAM_LINE_TRACE_EVERY_N)))))
                (trove/log!
                  {:level :info
                   :id ::stream-line-trace
                   :data (log-data
                           {:url url
                            :line-count line-count
                            :gap-ms gap-ms
                            :line-len (when line (count line))
                            :line-preview
                            (when line
                              (subs line 0 (min STREAM_LINE_TRACE_PREVIEW_CHARS (count line))))
                            :line-eof? (nil? line)
                            :pending-event-type event-type
                            :last-event-type @last-event-type
                            :content-acc-len (.length content-acc)
                            :reasoning-acc-len (.length reasoning-acc)})
                   :msg "sse line"}))
              (when (some? line)
                ;; Capture a bounded head of the raw body for the not-an-SSE
                ;; diagnostic (see `raw-head` binding). Cheap: a single length
                ;; guard, only the first ~600 chars are kept.
                (when (and (not (str/blank? line)) (< (.length raw-head) 600))
                  (.append raw-head line)
                  (.append raw-head "\n"))
                (if (str/blank? line)
                  (do (dispatch-event! event-type data-lines)
                      (recur nil [] (unchecked-inc line-count) now-ns))
                  (let [{:keys [field value]} (sse-field-line line)]
                    (case field
                      "event"
                      (do (vreset! saw-sse? true)
                          (recur value data-lines (unchecked-inc line-count) now-ns))

                      "data"
                      (do (vreset! saw-sse? true)
                          (recur event-type
                                 (conj data-lines value)
                                 (unchecked-inc line-count)
                                 now-ns))

                      (recur event-type data-lines (unchecked-inc line-count) now-ns)))))))))
      (when @semantic-fired?
        (let [stream-finalization (stream-finalization-summary {:terminal @terminal-event
                                                                :incomplete @incomplete-response
                                                                :last-event-type @last-event-type
                                                                :last-finish-reason
                                                                @last-finish-reason
                                                                :content-acc content-acc
                                                                :reasoning-acc reasoning-acc
                                                                :response response})]
          (throw (ex-info (str "Stream semantic timeout ("
                               semantic-timeout-ms
                               "ms without model/progress event).")
                          {:type :svar.core/stream-semantic-timeout
                           :stream? true
                           :url url
                           :semantic-timeout-ms semantic-timeout-ms
                           :stream-finalization stream-finalization
                           :content-acc-len (.length content-acc)
                           :reasoning-acc-len (.length reasoning-acc)
                           :tool-args-acc-len (.length tool-args-acc)
                           :safe-to-restart? (semantic-restart-safe? content-acc
                                                                     tool-args-acc
                                                                     @tool-call-preview-atom)
                           :partial-content (when (pos? (.length content-acc)) (str content-acc))
                           :reasoning (when (pos? (.length reasoning-acc)) (str reasoning-acc))}))))
      (when @idle-fired?
        (let [stream-finalization (stream-finalization-summary {:terminal @terminal-event
                                                                :incomplete @incomplete-response
                                                                :last-event-type @last-event-type
                                                                :last-finish-reason
                                                                @last-finish-reason
                                                                :content-acc content-acc
                                                                :reasoning-acc reasoning-acc
                                                                :response response})]
          (throw (ex-info
                   (idle-timeout-message (or @idle-fired-ms idle-timeout-ms) @idle-first-byte? ".")
                   {:type :svar.core/stream-idle-timeout
                    :stream? true
                    :url url
                    :idle-timeout-ms (or @idle-fired-ms idle-timeout-ms)
                    :first-byte? @idle-first-byte?
                    :stream-finalization stream-finalization
                    :content-acc-len (.length content-acc)
                    :reasoning-acc-len (.length reasoning-acc)
                    :partial-content (when (pos? (.length content-acc)) (str content-acc))
                    :reasoning (when (pos? (.length reasoning-acc)) (str reasoning-acc))}))))
      ;; A provider-reported failure event (`response.failed` / SSE `error`)
      ;; is the REAL outcome of this call - surface it as a typed error
      ;; instead of letting the empty stream be misread as an EMPTY REPLY
      ;; (pre-fix: the `failed` status set terminal-event, the stream ended
      ;; "cleanly" with no output, and the empty-reply ladder blindly re-sent
      ;; the SAME request 3x into the SAME failure while hiding the provider's
      ;; actual error). Mirrors the OpenAI Codex CLI, which parses this event
      ;; into a typed rate-limit-aware error. Checked BEFORE `incomplete`:
      ;; failed is strictly more specific.
      (when-let [{:keys [code message]} @failed-response]
        (let [stream-finalization (stream-finalization-summary {:terminal @terminal-event
                                                                :incomplete @incomplete-response
                                                                :last-event-type @last-event-type
                                                                :last-finish-reason
                                                                @last-finish-reason
                                                                :content-acc content-acc
                                                                :reasoning-acc reasoning-acc
                                                                :response response})
              context-overflow? (context-overflow-failure? code message)
              status (if context-overflow?
                       400
                       (get stream-failed-code->status
                            (some-> code
                                    str/lower-case)))]

          (throw
            (ex-info (str "Provider stream failed" (when code (str " (" code ")")) ": " message)
                     (cond-> {:type (if context-overflow?
                                      :svar.tokens/context-overflow
                                      :svar.core/stream-failed)
                              :source :provider
                              :stream? true
                              :output-started? (or (pos? (.length content-acc))
                                                   (pos? (.length reasoning-acc)))
                              :url url
                              :provider-error-code code
                              :provider-message message
                              :stream-finalization stream-finalization
                              :content-acc-len (.length content-acc)
                              :reasoning-acc-len (.length reasoning-acc)}
                       status
                       (assoc :status status))))))
      (when-let [incomplete @incomplete-response]
        ;; A Responses stream that ends `incomplete` (reason max_output_tokens /
        ;; content_filter / — on some proxies, notably GitHub Copilot — NULL) is
        ;; a hard stream error: partial output is never returned as a completed
        ;; answer. Unknown/content-filter incompletes may retry before any output.
        ;; max_output_tokens is the output-budget exhaustion Chat reports as
        ;; `finish_reason: length`, so it throws the same canonical
        ;; `:svar.llm/max-tokens-exceeded`: an unchanged replay stops at the same
        ;; cap, and `ask-code!*` owns the larger-budget re-send. The reason is
        ;; null-checked with an "unknown" fallback, matching the OpenAI Codex CLI.
        (let [stream-finalization (stream-finalization-summary {:terminal @terminal-event
                                                                :incomplete incomplete
                                                                :last-event-type @last-event-type
                                                                :last-finish-reason
                                                                @last-finish-reason
                                                                :content-acc content-acc
                                                                :reasoning-acc reasoning-acc
                                                                :response response})]
          (throw
            (ex-info (str "Stream ended with incomplete response, reason: "
                          (or (:reason incomplete) "unknown"))
                     {:type (if (= "max_output_tokens" (:reason incomplete))
                              :svar.llm/max-tokens-exceeded
                              :svar.core/stream-incomplete)
                      :stream? true
                      :url url
                      :reason (or (:reason incomplete) "unknown")
                      :stream-finalization stream-finalization
                      :api-usage @usage-atom
                      ;; The wire budget is absent on Codex, which strips this control.
                      :max-output-tokens (:max_output_tokens body)
                      :tool-args-acc-len (.length tool-args-acc)
                      :tool-call-count (count (:tool-calls @provider-state-atom))
                      :content-acc-len (.length content-acc)
                      :reasoning-acc-len (.length reasoning-acc)
                      ;; Azure names the flagged filter categories in the terminal event.
                      :content-filter-categories (failure/content-filter-categories (:chunk
                                                                                      incomplete))
                      :partial-content (when (pos? (.length content-acc)) (str content-acc))
                      :reasoning (when (pos? (.length reasoning-acc)) (str reasoning-acc))}))))
      (when-not @terminal-event
        (let [stream-finalization (stream-finalization-summary {:terminal nil
                                                                :incomplete nil
                                                                :last-event-type @last-event-type
                                                                :last-finish-reason
                                                                @last-finish-reason
                                                                :content-acc content-acc
                                                                :reasoning-acc reasoning-acc
                                                                :response response})]
          (if-not @saw-sse?
            ;; The body was NEVER an SSE stream — no `event:`/`data:` line was
            ;; seen. Almost always a gateway error answered as HTTP 200 + a
            ;; plain JSON/text body (Z.ai: `{"code":500,"msg":"404 NOT_FOUND"}`;
            ;; misrouted base-url, auth/quota error pages, HTML 502s). Surface
            ;; the actual body so the cause is legible instead of the generic
            ;; truncation message.
            (let [body (str/trim (str raw-head))]
              (throw (ex-info (str "Non-SSE response body (no stream events). "
                                   "The endpoint returned a non-streaming payload "
                                   "(often an error answered with HTTP 200): "
                                   (subs body 0 (min 400 (count body))))
                              {:type :svar.core/non-sse-response
                               :stream? true
                               :url url
                               :response-body body
                               :stream-finalization stream-finalization})))
            ;; The throw used to be SILENT while its success twin logs
            ;; `::stream-finalized` with the same summary, so a truncated stream
            ;; left nothing behind: which SSE event arrived last, whether a
            ;; finish reason was seen and how much had already accumulated all
            ;; died with the exception unless a caller printed its ex-data.
            (do (trove/log! {:level :warn
                             :id ::stream-truncated
                             :data (log-data (merge stream-finalization
                                                    (progress-profile)
                                                    {:url url :outcome :truncated}))
                             :msg "stream ended before terminal marker"})
                (throw (ex-info "Stream ended before terminal marker."
                                {:type :svar.core/stream-truncated
                                 :stream? true
                                 :url url
                                 :stream-finalization stream-finalization
                                 :content-acc-len (.length content-acc)
                                 :reasoning-acc-len (.length reasoning-acc)
                                 :tool-args-acc-len (.length tool-args-acc)
                                 :tool-call-count (count (:tool-calls @provider-state-atom))
                                 :partial-content (when (pos? (.length content-acc))
                                                    (str content-acc))
                                 :reasoning (when (pos? (.length reasoning-acc))
                                              (str reasoning-acc))}))))))
      (let [final-content
            (let [s (str content-acc)]
              (when-not (str/blank? s) s))

            final-reasoning
            (let [s (str reasoning-acc)]
              (when-not (str/blank? s) s))

            ps
            @provider-state-atom

            ;; Each provider has a dedicated extract-assistant-message
            ;; helper that maps its accumulated provider-state shape
            ;; to svar's canonical assistant message. Anthropic
            ;; flushes already-canonical blocks in arrival order;
            ;; OpenAI Responses surfaces reasoning items that we lift
            ;; into thinking blocks (signed wire shape JSON-encoded
            ;; under :thinking-signature for byte-perfect replay).
            ;; Plain chat completions (z.ai GLM, OpenRouter, etc.)
            ;; arrive without a populated provider-state; build the
            ;; canonical message from the streamed visible text plus
            ;; the accumulated reasoning_content channel so callers
            ;; round-trip through the same shape as non-streaming.
            assistant-msg
            (case (:provider ps)
              :anthropic
              (when (or (seq (:blocks ps)) (= "pause_turn" (:stop-reason ps)))
                ;; After a mid-output server-side fallback, the blocks of the
                ;; declining model go now: the caller must never run its tool call.
                {:role "assistant" :content (fallback-boundary-content (:blocks ps) true)})

              :openai-responses
              (responses-extract-assistant-message (:reasoning-items ps) final-content)

              (openai-chat-canonical-assistant-message {:content final-content
                                                        :reasoning-content final-reasoning}))

            ;; Native tool calls, per wire:
            ;;   anthropic — tool_use blocks already in provider-state :blocks
            ;;               (→ assistant-msg content).
            ;;   responses — terminal `response.completed` carried function_call
            ;;               items into provider-state :tool-calls.
            ;;   chat      — delta.tool_calls fragments accumulated in
            ;;               provider-state :tool-call-fragments; assemble now.
            msg-tool-calls
            (->> (:content assistant-msg)
                 (filter #(= "tool_use" (:type %)))
                 (mapv (fn [b]
                         {:id (:id b) :name (:name b) :input (decode-tool-arguments (:input b))})))

            ps-tool-calls
            (or (not-empty (:tool-calls ps))
                (when (seq (:tool-call-fragments ps))
                  (assemble-chat-tool-call-fragments (:tool-call-fragments ps))))

            tool-calls
            (vec (or (not-empty msg-tool-calls) ps-tool-calls))

            ;; responses/chat assistant-msg has no tool_use blocks yet — graft
            ;; them on so the calls round-trip into the next request.
            assistant-msg
            (if (and (seq ps-tool-calls) (empty? msg-tool-calls))
              (with-tool-use-blocks assistant-msg ps-tool-calls)
              assistant-msg)

            stream-finalization
            (assoc (stream-finalization-summary {:terminal @terminal-event
                                                 :incomplete nil
                                                 :last-event-type @last-event-type
                                                 :last-finish-reason @last-finish-reason
                                                 :stop-details @stop-details
                                                 :content-acc content-acc
                                                 :reasoning-acc reasoning-acc
                                                 :response response})
              :progress (progress-profile))]

        (trove/log! {:level (stream-profile-log-level (progress-profile))
                     :id ::stream-progress
                     :data (log-data (assoc (progress-profile)
                                       :url url
                                       :outcome :complete))
                     :msg "stream progress profile"})
        (trove/log! {:level :debug
                     :id ::stream-finalized
                     :data (log-data (assoc stream-finalization :url url))
                     :msg "stream finalized"})
        (cond-> {:content final-content
                 :reasoning final-reasoning
                 :provider-state ps
                 :api-usage (cond-> @usage-atom
                              (= :anthropic (:provider ps))
                              (with-anthropic-reasoning-estimate assistant-msg))
                 :stream-finalization stream-finalization
                 :http-response {:url url
                                 :streaming? true
                                 :status (:status response)
                                 :headers (:headers response)
                                 :stream-finalization stream-finalization}}
          (seq tool-calls)
          (assoc :tool-calls tool-calls)

          assistant-msg
          (assoc :assistant-message assistant-msg)))
      (catch clojure.lang.ExceptionInfo e
        ;; Cancellation wins over idle/semantic reclassification — the
        ;; watchdog closed the stream / interrupted us on purpose.
        (when (cancelled?)
          (Thread/interrupted)
          (throw (ex-info "Stream cancelled by caller."
                          {:type :svar.core/stream-cancelled :stream? true :url url}
                          e)))
        (if (stream-finalization-error? e)
          (throw e)
          (let [stream-finalization
                (stream-finalization-summary {:terminal @terminal-event
                                              :incomplete @incomplete-response
                                              :last-event-type @last-event-type
                                              :last-finish-reason @last-finish-reason
                                              :content-acc content-acc
                                              :reasoning-acc reasoning-acc
                                              :response response})

                idle?
                @idle-fired?

                semantic?
                @semantic-fired?]

            (throw
              (ex-info (cond semantic? (str "Stream semantic timeout (" semantic-timeout-ms
                                            "ms without model/progress event): " (ex-message e))
                             idle? (idle-timeout-message (or @idle-fired-ms idle-timeout-ms)
                                                         @idle-first-byte?
                                                         (str ": " (ex-message e)))
                             :else (str "Stream connection error: " (ex-message e)))
                       {:type (cond semantic? :svar.core/stream-semantic-timeout
                                    idle? :svar.core/stream-idle-timeout
                                    :else :svar.core/http-error)
                        :stream? true
                        :url url
                        :idle-timeout-ms (when idle? (or @idle-fired-ms idle-timeout-ms))
                        :first-byte? (boolean (and idle? @idle-first-byte?))
                        :semantic-timeout-ms (when semantic? semantic-timeout-ms)
                        :cause-class (.getName (class e))
                        :stream-finalization stream-finalization
                        :content-acc-len (.length content-acc)
                        :reasoning-acc-len (.length reasoning-acc)
                        :tool-args-acc-len (.length tool-args-acc)
                        :safe-to-restart? (boolean (and semantic?
                                                        (semantic-restart-safe?
                                                          content-acc
                                                          tool-args-acc
                                                          @tool-call-preview-atom)))
                        :partial-content (when (pos? (.length content-acc)) (str content-acc))
                        :reasoning (when (pos? (.length reasoning-acc)) (str reasoning-acc))}
                       e)))))
      (catch Exception e
        ;; A watchdog-closed stream surfaces here as a plain IOException —
        ;; reclassify as cancellation before the idle/connection branches.
        (when (cancelled?)
          (Thread/interrupted)
          (throw (ex-info "Stream cancelled by caller."
                          {:type :svar.core/stream-cancelled :stream? true :url url}
                          e)))
        (let [stream-finalization
              (stream-finalization-summary {:terminal @terminal-event
                                            :incomplete @incomplete-response
                                            :last-event-type @last-event-type
                                            :last-finish-reason @last-finish-reason
                                            :content-acc content-acc
                                            :reasoning-acc reasoning-acc
                                            :response response})

              idle?
              @idle-fired?

              semantic?
              @semantic-fired?]

          (throw
            (ex-info (cond semantic? (str "Stream semantic timeout (" semantic-timeout-ms
                                          "ms without model/progress event): " (ex-message e))
                           idle? (idle-timeout-message (or @idle-fired-ms idle-timeout-ms)
                                                       @idle-first-byte?
                                                       (str ": " (ex-message e)))
                           :else (str "Stream connection error: " (ex-message e)))
                     {:type (cond semantic? :svar.core/stream-semantic-timeout
                                  idle? :svar.core/stream-idle-timeout
                                  :else :svar.core/http-error)
                      :stream? true
                      :url url
                      :idle-timeout-ms (when idle? (or @idle-fired-ms idle-timeout-ms))
                      :first-byte? (boolean (and idle? @idle-first-byte?))
                      :semantic-timeout-ms (when semantic? semantic-timeout-ms)
                      :cause-class (.getName (class e))
                      :stream-finalization stream-finalization
                      :content-acc-len (.length content-acc)
                      :reasoning-acc-len (.length reasoning-acc)
                      :tool-args-acc-len (.length tool-args-acc)
                      :safe-to-restart? (boolean (and semantic?
                                                      (semantic-restart-safe?
                                                        content-acc
                                                        tool-args-acc
                                                        @tool-call-preview-atom)))
                      :partial-content (when (pos? (.length content-acc)) (str content-acc))
                      :reasoning (when (pos? (.length reasoning-acc)) (str reasoning-acc))}
                     e))))
      (finally
        ;; Always stop the watchdog — reset alive? first so a racing
        ;; check sees the flag, then interrupt the sleep loop. Idempotent
        ;; if no watchdog was started (nil thread).
        (reset! watchdog-alive? false)
        (deregister-watchdog! watchdog)
        (deregister-watchdog! semantic-watchdog)
        (reset! cancel-alive? false)
        (deregister-watchdog! cancel-watchdog)
        ;; The cancel watchdog interrupts the caller thread to break parks;
        ;; clear any residual interrupt so it can't poison the caller's next
        ;; blocking op now that cancellation is captured as an exception.
        (when @cancel-fired? (Thread/interrupted))))))

(defn- chat-completion-streaming
  "Streaming variant of chat-completion. Sends stream:true, reads SSE events,
   fires on-chunk with accumulated text. Returns same shape as non-streaming."
  [messages model api-key base-url retry-opts timeout-ms ttft-timeout-ms idle-timeout-ms
   semantic-timeout-ms extra-body on-chunk api-style]
  (let [api-style
        (or api-style :openai-compatible-chat)

        provider-id
        (:provider-id retry-opts)

        first-byte-timeout-ms
        (if (contains? retry-opts :first-byte-timeout-ms)
          (:first-byte-timeout-ms retry-opts)
          router/DEFAULT_FIRST_BYTE_TIMEOUT_MS)

        llm-headers
        (:llm-headers retry-opts)

        anthropic?
        (= api-style :anthropic)

        anthropic-oauth?
        (and anthropic? (anthropic-oauth-token? api-key))

        base-body
        (if anthropic?
          (build-anthropic-request-body messages
                                        model
                                        extra-body
                                        {:anthropic-oauth? anthropic-oauth?})
          (build-request-body messages model extra-body))

        request-body
        (cond-> (assoc base-body :stream true)
          (not anthropic?)
          (assoc :stream_options {:include_usage true}))

        chat-url
        (make-chat-url base-url api-style)

        headers
        (merge (request-headers api-style api-key provider-id messages llm-headers extra-body)
               {"Accept" "text/event-stream"})]

    (try
      (with-retry (fn []
                    (binding [*stream-semantic-timeout-ms*
                              semantic-timeout-ms

                              *stream-first-byte-timeout-ms*
                              first-byte-timeout-ms]

                      (session-chat-completion!
                        api-style
                        request-body
                        headers
                        (fn [body request-headers]
                          (http-post-stream!
                            chat-url
                            body
                            request-headers
                            timeout-ms
                            ttft-timeout-ms
                            idle-timeout-ms
                            (if anthropic? (make-anthropic-stream-delta-fn) extract-stream-delta)
                            (fn [{:keys [content-acc reasoning-acc tool-args-acc tool-call-preview
                                         provider-state api-usage thinking-alive?]}]
                              (on-chunk (cond-> {:content content-acc
                                                 :reasoning (nonblank-str reasoning-acc)
                                                 :tool-input (nonblank-str tool-args-acc)
                                                 :tool-call-preview tool-call-preview
                                                 :provider-state provider-state
                                                 :api-usage api-usage
                                                 :done? false}
                                          thinking-alive?
                                          (assoc :thinking-alive? true)))))))))
                  retry-opts)
      (catch Exception e
        (if (or (stream-finalization-error? e) (= :svar.session/invalid-input (:type (ex-data e))))
          (throw e)
          (let [ex-data-map
                (ex-data e)

                response-body
                (let [b (:body ex-data-map)]
                  (when (string? b) b))

                api-key-error
                (detect-api-key-error response-body)

                base-message
                (http-error-message e)

                error-message
                (if api-key-error (str api-key-error " (Original: " base-message ")") base-message)]

            (anomaly/fault! error-message
                            (cond-> (merge (dissoc (ex-data e) :body)
                                           {:type :svar.core/http-error
                                            :llm-request {:model model :base-url base-url}})
                              response-body
                              (assoc :body (truncate-error-body response-body))

                              api-key-error
                              (assoc :api-key-error api-key-error)

                              true
                              (assoc :cause-class
                                (some-> (ex-cause e)
                                        class
                                        .getName)
                                :original-message
                                (some-> (ex-cause e)
                                        ex-message))))))))))

(defn chat-completion
  "Calls the LLM API (OpenAI compatible) with the given messages.

   Params:
   `messages` - Vector. Chat messages.
   `model` - String. Model name.
   `api-key` - String. Bearer token.
   `base-url` - String. API base URL.
   `opts` - Map, optional:
     - :timeout-ms      - Integer. Whole-request timeout (default:
                          router/DEFAULT_TIMEOUT_MS).
     - :ttft-timeout-ms - Integer. Time-to-first-token timeout for
                          streaming responses (default:
                          router/DEFAULT_TTFT_TIMEOUT_MS). Bounds the
                          pre-headers wait. Pass `nil` to disable.
     - :first-byte-timeout-ms - Number. Bounds the post-headers wait for the
                               first stream byte (default:
                               router/DEFAULT_FIRST_BYTE_TIMEOUT_MS). Pass
                               nil/0 to disable.
     - :idle-timeout-ms - Integer. Inter-chunk idle timeout after the first
                          byte (default: router/DEFAULT_IDLE_TIMEOUT_MS).
                          Pass `nil` to disable.
     - :semantic-timeout-ms - Integer. Model/progress timeout for streaming
                              responses while transport bytes still arrive.
                              Surfaces `:svar.core/stream-semantic-timeout`.
                              A ping inside an open Anthropic thinking block
                              counts as progress: hidden thinking sends no text.
                              Pass `nil` to disable.
     - :extra-body - Map. Additional params for the API request body.
     - :on-chunk - Function. When provided, enables SSE streaming. Callback receives
                   accumulated text string after each chunk.
     - :max-retries, :initial-delay-ms, :max-delay-ms, :multiplier - retry config.

   Returns:
   Map with :content, :reasoning (may be nil), :api-usage."
  ([messages model api-key base-url] (chat-completion messages model api-key base-url {}))
  ([messages model api-key base-url opts]
   (let [base-url
         (provider-api-base base-url (:provider-id opts) (:api-style opts))

         timeout-ms
         (get opts :timeout-ms router/DEFAULT_TIMEOUT_MS)

         ;; `contains?` (not `get` with default) so a caller can explicitly
         ;; disable each watchdog with nil without falling through to defaults.
         ttft-timeout-ms
         (if (contains? opts :ttft-timeout-ms)
           (:ttft-timeout-ms opts)
           router/DEFAULT_TTFT_TIMEOUT_MS)

         first-byte-timeout-ms
         (validated-first-byte-timeout-ms (if (contains? opts :first-byte-timeout-ms)
                                            (:first-byte-timeout-ms opts)
                                            router/DEFAULT_FIRST_BYTE_TIMEOUT_MS))

         idle-timeout-ms
         (if (contains? opts :idle-timeout-ms)
           (:idle-timeout-ms opts)
           router/DEFAULT_IDLE_TIMEOUT_MS)

         semantic-timeout-ms
         (if (contains? opts :semantic-timeout-ms)
           (:semantic-timeout-ms opts)
           router/DEFAULT_SEMANTIC_TIMEOUT_MS)

         extra-body
         (router/keyword-body (:extra-body opts))

         on-chunk
         (or (:on-chunk opts)
             (when (copilot-stream-required? (:provider-id opts) base-url) (constantly nil)))

         api-style
         (:api-style opts)

         responses-path
         (:responses-path opts)

         llm-headers
         (:llm-headers opts)

         provider-id
         (:provider-id opts)

         headers
         (merge (when (copilot-provider-id? provider-id) (copilot-static-headers))
                (when (copilot-provider-id? provider-id) (copilot-dynamic-headers messages))
                ;; Caller headers win. Mirrors request-headers for
                ;; Responses transport.
                llm-headers)]

     ;; Stamp the producing model onto the canonical :assistant-message at the
     ;; single dispatch funnel (every wire + every caller flows through here), so
     ;; a later turn can drop this reasoning if a DIFFERENT model is called next.
     (stamp-assistant-model
       (cond
         (= api-style :gemini) (gemini-completion
                                 (build-gemini-request-body messages model extra-body)
                                 {:api-key api-key
                                  :base-url base-url
                                  :model model
                                  :headers llm-headers
                                  :timeout-ms timeout-ms
                                  :on-chunk on-chunk})
         (= api-style :cloud-code) (cloud-code-completion
                                     (build-gemini-request-body messages model extra-body)
                                     {:api-key api-key
                                      :base-url base-url
                                      :model model
                                      :headers llm-headers
                                      :timeout-ms timeout-ms
                                      :on-chunk on-chunk})
         (= api-style :openai-compatible-responses)
         (let [responses-call
               (fn [build-opts]
                 (let [request-body
                       (build-openai-responses-request-body messages model extra-body build-opts)

                       completion-opts
                       {:api-key api-key
                        :base-url base-url
                        :responses-path (or responses-path "/responses")
                        :headers headers
                        :timeout-ms timeout-ms
                        :ttft-timeout-ms ttft-timeout-ms
                        :first-byte-timeout-ms first-byte-timeout-ms
                        :idle-timeout-ms idle-timeout-ms
                        :semantic-timeout-ms semantic-timeout-ms
                        :on-chunk on-chunk}

                       accounting
                       (router/responses-request-accounting model
                                                            request-body
                                                            (select-keys opts [:tokenizer]))]

                   (try (assoc (if (and *responses-session-transport* (= :openai-codex provider-id))
                                 (*responses-session-transport*
                                   request-body
                                   completion-opts
                                   (fn [session-headers]
                                     (openai-responses-completion
                                       request-body
                                       (update completion-opts :headers merge session-headers))))
                                 (openai-responses-completion request-body completion-opts))
                          :request-accounting accounting)
                        (catch clojure.lang.ExceptionInfo e
                          (throw (ex-info (ex-message e)
                                          (assoc (ex-data e) :request-accounting accounting)
                                          e))))))

               ;; Two payload capabilities are sticky per host. Stateless replay:
               ;; an explicit provider opt, or a host that already rejected a
               ;; replayed server item id. Explicit cache breakpoints: an endpoint
               ;; that takes the field at all, and one that has not refused it.
               ;; Either is proven by THAT exact 400 and self-heals once on the
               ;; spot - but never after the stream has emitted output, which a
               ;; resend would duplicate.
               attempt
               (fn attempt [build-opts]
                 (try (responses-call build-opts)
                      (catch Exception e
                        (cond (and (not (:stateless-items? build-opts))
                                   (failure/retry-without-server-item-ids? e))
                              (do (failure/mark-stateless-items! base-url)
                                  (attempt (assoc build-opts :stateless-items? true)))
                              (and (:explicit-cache? build-opts)
                                   (failure/retry-without-explicit-cache? e))
                              (do (failure/mark-explicit-cache-refused! base-url)
                                  (attempt (assoc build-opts :explicit-cache? false)))
                              :else (throw e)))))]

           (attempt (responses-build-options base-url opts)))
         :else (if on-chunk
                 (chat-completion-streaming messages
                                            model
                                            api-key
                                            base-url
                                            (assoc opts
                                              :first-byte-timeout-ms first-byte-timeout-ms)
                                            timeout-ms
                                            ttft-timeout-ms
                                            idle-timeout-ms
                                            semantic-timeout-ms
                                            extra-body
                                            on-chunk
                                            api-style)
                 (chat-completion-with-retry messages
                                             model
                                             api-key
                                             base-url
                                             opts
                                             timeout-ms
                                             extra-body
                                             api-style)))
       model))))

(defn- url? [s] (or (str/starts-with? s "http://") (str/starts-with? s "https://")))

(defn- build-user-content
  "Builds user message content, supporting both text-only and multimodal formats."
  [text images]
  (if (empty? images)
    ;; Text-only: return plain string
    text
    ;; Multimodal: build content array with images first, then text
    (let [image-blocks
          (mapv (fn [{:keys [url base64 media-type] :or {media-type "image/png"}}]
                  {:type "image_url"
                   :image_url {:url (if url url (str "data:" media-type ";base64," base64))}})
                images)

          text-block
          {:type "text" :text text}]

      (conj image-blocks text-block))))

;; =============================================================================
;; Message Construction Helpers (Public API)
;; =============================================================================

(defn image
  "Creates an image attachment for use with `user` messages.

   Accepts either base64-encoded image data or an HTTP(S) URL.
   URLs are passed through directly to the LLM API; base64 strings
   are wrapped in a data URI with the given media-type.

   Params:
   `source` - String. Base64-encoded image data or an image URL (http/https).
   `media-type` - String, optional. MIME type (default: \"image/png\").
                  Ignored when source is a URL.

   Returns:
   Map marker that `user` recognizes and converts to multimodal content.
   When source is a URL, returns {:svar/type :image :url \"...\"}.
   When source is base64, returns {:svar/type :image :base64 \"...\" :media-type \"...\"}."
  ([source] (image source "image/png"))
  ([source media-type]
   (if (url? source)
     {:svar/type :image :url source}
     {:svar/type :image :base64 source :media-type media-type})))

(defn cached
  "Wraps text in a cacheable content block.

   On `:anthropic` api-style, emitted as a text block carrying
   `cache_control: {type: \"ephemeral\"}`. On other api-styles the marker
   is stripped from the wire - OpenAI's implicit caching reads the same
   stable prefix without any client signal.

   Anthropic enforces ≤ 4 cache breakpoints per call. A `cache_control`
   on a block caches everything in the request UP TO and INCLUDING that
   block, so place cached blocks at the END of your stable prefix
   (caller-system + spec, before any dynamic user/assistant turns).

   Params:
   `text` - String. Block content.
   `opts` - Map, optional:
     - `:ttl` - `:5min` (default) or `:1h`. The 1-hour tier requires
       Anthropic's `extended-cache-ttl-2025-04-11` beta header on the
       provider; without it Anthropic falls back to the 5min tier.

   Returns:
   Content block map: `{:type \"text\" :text text :svar/cache true}`,
   plus `:svar/cache-ttl` when set. Use inside `system`/`user`/`assistant`
   content vectors.

   Example:
     (svar/system [(svar/cached big-stable-prompt)
                   live-env-block])
     ;; Anthropic emits :system as an array, last cached block becomes
     ;; the cache breakpoint."
  ([text] (cached text {}))
  ([text {:keys [ttl]}]
   (cond-> {:type "text" :text text :svar/cache true}
     ttl
     (assoc :svar/cache-ttl ttl))))

(defn system
  "Creates a system message.

   Params:
   `content` - String OR vector of content blocks (strings, text-blocks
               `{:type \"text\" :text str ...}`, or `(cached ...)` blocks).
               Cache markers are honored on Anthropic api-style and
               stripped on others.

   Returns:
   Message map with :role \"system\"."
  [content]
  {:role "system" :content content})

(defn user
  "Creates a user message, optionally with images for multimodal models.

   Params:
   `content` - String OR vector of content blocks.
   `images` - Zero or more image maps created with `image`."
  [content & images]
  (if (seq images)
    {:role "user"
     :content (build-user-content content
                                  (mapv #(select-keys % [:url :base64 :media-type]) images))}
    {:role "user" :content content}))

(defn assistant
  "Creates an assistant message (for few-shot examples or conversation history).

   Params:
   `content` - String OR vector of content blocks.

   Returns:
   Message map with :role \"assistant\"."
  [content]
  {:role "assistant" :content content})

;; =============================================================================
;; Config Resolution Helper
;; =============================================================================

(defn- resolve-opts
  "Extracts effective values from router + opts.
   Router provides network/tokens defaults. Opts provides per-call overrides.
   If :provider-id is present, uses provider-scoped pricing/context overlays.

   Returns a map carrying the resolved network/pricing/context values plus
   the per-call LLM tuning options."
  [router
   {:keys [model timeout-ms ttft-timeout-ms first-byte-timeout-ms idle-timeout-ms
           semantic-timeout-ms check-context? output-reserve api-key base-url provider-id api-style
           extra-body provider-state cache-system? format-retries format-retry-on on-format-error
           responses-path llm-headers verbosity context stateless-items? cache-account]
    :as opts}]
  (let [{:keys [network tokens]}
        router

        default-pricing
        (or (:pricing tokens) router/MODEL_PRICING)

        default-context-limits
        (or (:context-limits tokens) router/MODEL_CONTEXT_LIMITS)

        pricing
        (if provider-id
          (assoc default-pricing model (router/provider-model-pricing provider-id model))
          default-pricing)

        ;; Prefer the routed model's explicit `:context` (set on the runtime
        ;; provider — e.g. LM Studio detection or a user override) over the
        ;; static catalog lookup, which knows nothing about runtime-configured
        ;; local models and would fall back to DEFAULT_CONTEXT_LIMIT.
        model-context
        (or context
            (when provider-id
              (if (:input-limit opts)
                (:context (router/provider-model-entry provider-id model))
                (router/provider-model-context provider-id model))))

        context-limits
        (cond-> default-context-limits
          model-context
          (assoc model (long model-context)))]

    (cond-> {:model model
             :timeout-ms (or timeout-ms (:timeout-ms network) router/DEFAULT_TIMEOUT_MS)
             ;; TTFT + idle timeouts: caller > router > package default.
             ;; `contains?` (not `or`) at each step so an explicit nil
             ;; disables the corresponding watchdog without falling
             ;; through.
             :ttft-timeout-ms (cond (contains? opts :ttft-timeout-ms) ttft-timeout-ms
                                    (contains? network :ttft-timeout-ms) (:ttft-timeout-ms network)
                                    :else router/DEFAULT_TTFT_TIMEOUT_MS)
             :first-byte-timeout-ms
             (validated-first-byte-timeout-ms
               (cond (contains? opts :first-byte-timeout-ms) first-byte-timeout-ms
                     (contains? network :first-byte-timeout-ms) (:first-byte-timeout-ms network)
                     :else router/DEFAULT_FIRST_BYTE_TIMEOUT_MS))
             :idle-timeout-ms (cond (contains? opts :idle-timeout-ms) idle-timeout-ms
                                    (contains? network :idle-timeout-ms) (:idle-timeout-ms network)
                                    :else router/DEFAULT_IDLE_TIMEOUT_MS)
             :semantic-timeout-ms (cond (contains? opts :semantic-timeout-ms) semantic-timeout-ms
                                        (contains? network :semantic-timeout-ms)
                                        (:semantic-timeout-ms network)
                                        :else router/DEFAULT_SEMANTIC_TIMEOUT_MS)
             :check-context?
             (if (some? check-context?)
               check-context?
               (if (contains? tokens :check-context?) (:check-context? tokens) true))
             :output-reserve (or output-reserve
                                 (:output-reserve tokens)
                                 (:max_output_tokens extra-body)
                                 (:max_tokens extra-body))
             :input-limit (:input-limit opts)
             :tokenizer (:tokenizer opts)
             :api-key api-key
             :base-url base-url
             :api-style (or api-style :openai-compatible-chat)
             :provider-id provider-id
             :network network
             :pricing pricing
             :context-limits context-limits}
      ;; Caller-provided LLM-shaping options pass through verbatim. We use
      ;; `some?` for most so we don't fabricate keys when the caller didn't
      ;; set them. For `:json-object-mode?` we use `contains?` because an
      ;; explicit `false` opts out a model that's flagged in metadata, and
      ;; we must distinguish it from "missing" (which inherits the flag).
      (some? extra-body)
      (assoc :extra-body extra-body)

      (some? provider-state)
      (assoc :provider-state provider-state)

      (some? cache-system?)
      (assoc :cache-system? cache-system?)

      (some? format-retries)
      (assoc :format-retries format-retries)

      (some? format-retry-on)
      (assoc :format-retry-on format-retry-on)

      (contains? opts :json-object-mode?)
      (assoc :json-object-mode? (:json-object-mode? opts))

      (some? on-format-error)
      (assoc :on-format-error on-format-error)

      (some? responses-path)
      (assoc :responses-path responses-path)

      (some? llm-headers)
      (assoc :llm-headers llm-headers)

      (some? verbosity)
      (assoc :verbosity verbosity)

      (some? stateless-items?)
      (assoc :stateless-items? stateless-items?)

      (some? cache-account)
      (assoc :cache-account cache-account))))

(defn- preflight-input-tokens
  "Ask the host for a route-validated usage estimate; nil keeps local/exact counting.
   The callback sees canonical messages and an opaque account/request identity, never
   credentials. Counts include cached input. It must decline changed prefixes/routes."
  [model messages opts accounting]
  (let [estimate (when-let [f (:input-token-estimator opts)]
                   (f {:provider-id (:provider-id opts)
                       :model model
                       :messages messages
                       :prompt-cache-context (prompt-cache-context-for-opts opts)
                       :tokenizer (:tokenizer opts)
                       :local-input-tokens (:input-tokens accounting)}))]
    (or (when (and (integer? estimate) (<= 0 estimate Long/MAX_VALUE)) estimate)
        (:input-tokens accounting))))

;; =============================================================================
;; Provider Router (fallback, rate limiting, provider selection)
;; =============================================================================
;;
;; All LLM calls (ask!, refine!, chat-completion) go through the router.
;; The router selects the best provider, handles rate limits, and retries
;; on transient errors with automatic fallback to the next provider.

;; =============================================================================
;; Router delegation - all routing logic lives in router.clj
;; =============================================================================

(def make-router
  "Creates a router from a vector of provider maps. Delegates to router/make-router."
  router/make-router)

(def select-provider
  "Returns [provider model-map] or nil. Delegates to router/select-provider."
  router/select-provider)

(def router-stats
  "Returns cumulative + windowed stats. Delegates to router/router-stats."
  router/router-stats)

(defn prompt-cache-status
  "Returns route-local provider prompt-cache telemetry. Delegates to router/prompt-cache-status."
  ([router] (router/prompt-cache-status router))
  ([router cache-scope provider-id model]
   (router/prompt-cache-status router cache-scope provider-id model)))

(def reset-budget!
  "Resets the router's budget counters. Delegates to router/reset-budget!."
  router/reset-budget!)

(def reset-provider!
  "Resets a provider's circuit breaker. Delegates to router/reset-provider!."
  router/reset-provider!)

(defn- routing-opts-with-reasoning
  "Merges svar-level opts that influence routing/fallback into the `:routing`
   map so `resolve-routing` can build a complete prefs map:
     - `:reasoning`         → implies `:require-reasoning? true` (not for `:off`)
     - `:reasoning-effort`  → exact provider-native rung (`router/EFFORT_LADDER`)
     - `:on-format-error`   → enables format-error provider fallback
     - `:format-retry-on`   → customises the format-error type set
     - `:cache-key`         → scopes Svar's prompt-cache meter without exposing it
     - `:on-chunk`          → surfaced to the router so routing events
                              (`:llm.routing/provider-retry`/`-fallback`/
                              `-format-fallback`) fire live alongside
                              streaming content chunks. Without this
                              passthrough, callers see no progress during
                              multi-second 429 retry sleeps.
   Calls without an explicit cache key use the same stable conversation identity
   Svar derives for OpenAI caching; the identity is observability-only elsewhere.
   Returns the augmented `:routing` map. Called by every routed entrypoint before
   `resolve-routing`."
  [opts]
  (let [cache-scope (or (:cache-key opts)
                        (get-in opts [:extra-body :prompt_cache_key])
                        (stable-auto-cache-key (:messages opts))
                        (str "svar-call-" (java.util.UUID/randomUUID)))]
    (cond-> (assoc (or (:routing opts) {}) :prompt-cache-scope cache-scope)
      (:reasoning opts)
      (assoc :reasoning (:reasoning opts))

      (:reasoning-effort opts)
      (assoc :reasoning-effort (:reasoning-effort opts))

      (:on-format-error opts)
      (assoc :on-format-error (:on-format-error opts))

      (:format-retry-on opts)
      (assoc :format-retry-on (:format-retry-on opts))

      (contains? opts :on-chunk)
      (assoc :on-chunk (:on-chunk opts)))))

(defn- positive-token-limit
  [value]
  (when (and (integer? value) (pos? (compare value 0)) (not (pos? (compare value Long/MAX_VALUE))))
    (long value)))

(defn- require-live-model-limits!
  "Reject missing or contradictory budgets of a provider whose live model list is the
   source of its limits (`:live-model-limits?`), before the unknown-model fallback is used.
   The caller then refreshes the model catalog."
  [provider {:keys [name context input-limit output-limit] :as model}]
  (when (:live-model-limits? (router/known-provider (:id provider)))
    (let [invalid?
          (or (some #(and (some? %) (nil? (positive-token-limit %)))
                    (vals (select-keys model [:context :input-limit :output-limit])))
              (and context input-limit (> (long input-limit) (long context)))
              (and context output-limit (>= (long output-limit) (long context))))

          reason
          (cond invalid? :invalid-limits
                (not (or context input-limit)) :missing-input-limit)]

      (when reason
        (anomaly/incorrect!
          (str "Model metadata is missing or invalid for "
               (some-> (:id provider)
                       clojure.core/name)
               "/"
               name
               ". Refresh the model catalog or configure verified input/context limits.")
          {:type :svar.llm/model-metadata-unavailable
           :provider-id (:id provider)
           :model name
           :reason reason})))))

(defn- routed-params
  "Injects router-chosen `[provider model-map]` + caller opts into the opts map
   destined for a `*!*` primitive. Centralises the reasoning translation so
   every routed entrypoint gets the same treatment:

   - `:model`, `:api-key`, `:base-url`, `:api-style`, `:provider-id` come from
     the selected provider/model.
   - `:extra-body` is built from (provider) < (model) < (max_tokens
     auto-params) < (auto reasoning) < (caller extra-body). Every layer has
     keyword keys: `router/normalize-provider` converts the provider and model
     layers and `router/keyword-body` the caller's, so a JSON-keyed member
     replaces the same keyword member instead of duplicating it. The abstract
     `:reasoning :low|:balanced|:deep` opt is translated per the model's
     api-style; non-reasoning models ignore it.
   - `:reasoning`, `:reasoning-effort`, `:preferred-reasoning-effort`,
     `:preserved-thinking?` and `:thinking-display` are consumed here and
     removed downstream (they're svar-level opts, not provider params).
     `:thinking-display` only changes the adaptive Claude `thinking` block
     that the reasoning translation emits. Callers who set explicit
     reasoning keys inside `:extra-body` keep
     those overrides.
   - `:json-object-mode?` is propagated from the routed model's metadata
     when the caller didn't set it explicitly. Used by `ask!*` to auto-inject
     `response_format: {type: \"json_object\"}` on
     `:openai-compatible-chat` api-style - hardens prose-leaking models (GLM
     family historically leaks prose into
     `content` under `:deep` reasoning).
   - `:llm-headers` merges provider defaults with caller headers; caller wins.
   - `:server-fallbacks` (`\"default\"` or a list of models) becomes the Anthropic
     `fallbacks` body field only where `router/server-fallbacks-wire` allows it
     for this provider and model; other attempts never carry it.
   - routed primitives carry `:router-handles-transients?`, making the router
     the sole owner of retry schedule, budget, telemetry, and fallback."
  [opts provider model-map]
  (let [auto-params
        {:max_tokens (router/model-output-budget model-map)}

        api-style
        (or (:api-style model-map) (:api-style provider))

        effort-resolution
        (if (some? (:reasoning-effort opts))
          (router/resolve-reasoning-effort api-style model-map (:reasoning-effort opts))
          ;; A preferred rung is not a contract: each attempt clamps it to the
          ;; ladder of its own model, and a model without rungs keeps `:reasoning`.
          (some->> (:preferred-reasoning-effort opts)
                   (router/nearest-reasoning-effort api-style model-map)
                   (router/resolve-reasoning-effort api-style model-map)))

        reasoning-params
        (router/apply-thinking-display (if effort-resolution
                                         (:extra-body effort-resolution)
                                         (router/reasoning-extra-body
                                           api-style
                                           model-map
                                           (:reasoning opts)
                                           {:preserved-thinking? (:preserved-thinking? opts)}))
                                       (:thinking-display opts))

        server-fallbacks
        (when (= :anthropic api-style)
          (router/server-fallbacks-wire (:id provider) (:name model-map) (:server-fallbacks opts)))

        merged-body
        (cond-> (merge (:extra-body provider)
                       (:extra-body model-map)
                       auto-params
                       reasoning-params
                       (router/keyword-body (:extra-body opts)))
          (:verbosity opts)
          (assoc :verbosity (:verbosity opts)))

        ;; A caller's own `:fallbacks` in `:extra-body` wins.
        merged-body
        (cond-> merged-body
          (and server-fallbacks (not (contains? merged-body :fallbacks)))
          (assoc :fallbacks server-fallbacks))

        merged-headers
        (not-empty (merge (:llm-headers provider) (:llm-headers opts)))

        ;; Caller's explicit :json-object-mode? (true OR false) wins; otherwise
        ;; inherit the routed model's metadata flag. `contains?` so explicit
        ;; `false` opts out of auto-injection even when the model is flagged.
        json-object-mode?
        (if (contains? opts :json-object-mode?)
          (:json-object-mode? opts)
          (:json-object-mode? model-map))]

    (-> opts
        (dissoc :reasoning
                :reasoning-effort
                :preferred-reasoning-effort
                :preserved-thinking?
                :thinking-display
                :server-fallbacks)
        (assoc :model (:name model-map)
               :api-key (:api-key provider)
               :base-url (:base-url provider)
               :api-style (or (:api-style model-map) (:api-style provider))
               :provider-id (:id provider)
               :router-handles-transients? true
               :json-object-mode? json-object-mode?
               :extra-body merged-body)
        ;; Forward the routed model's real context window so `resolve-opts`'
        ;; pre-flight `check-context-limit` uses it instead of re-deriving from
        ;; the static catalog (which has nothing for runtime-configured local
        ;; models → DEFAULT_CONTEXT_LIMIT). This is what carries LM Studio's
        ;; detected window into the overflow check.
        (merge (select-keys model-map [:context :input-limit :output-limit :tokenizer]))
        ;; The largest budget this model accepts bounds `ask-code!*`'s larger-budget
        ;; re-send after an output-budget failure.
        (cond->
          (router/model-output-ceiling model-map)
          (assoc :output-ceiling (router/model-output-ceiling model-map)))
        (cond->
          (some? (:responses-path provider))
          (assoc :responses-path (:responses-path provider)))
        (cond->
          (some? (:stateless-items? provider))
          (assoc :stateless-items? (:stateless-items? provider)))
        (cond->
          (some? (:cache-account provider))
          (assoc :cache-account (:cache-account provider)))
        (cond->
          merged-headers
          (assoc :llm-headers merged-headers)))))

(defn- inject-routed-params
  "[[routed-params]] for a request: first reject missing live model limits."
  [opts provider model-map]
  (require-live-model-limits! provider model-map)
  (routed-params opts provider model-map))

(defn prompt-cache-context
  "Returns an opaque deterministic identity for the exact provider cache namespace
   and fixed prefix selected by `router` + `opts`:
   `{:id pcctx-v1-<sha256> :fixed-prefix-weight n}`.

   `opts` accepts the same `:routing`, `:tools`, `:tool-choice`, `:cache-key` and
   `:prompt-cache-policy` values as [[ask-code!]]. The identifier includes the
   resolved provider/model/endpoint/account namespace, final wire-shaped tools,
   provider-injected preamble and cache policy. Credentials never leave the digest.
   `:fixed-prefix-weight` is a serialized-size proxy, not a token count."
  [router opts]
  (let [resolved
        (router/resolve-routing router (routing-opts-with-reasoning opts))

        [provider model-map]
        (or (router/select-provider router (:prefs resolved))
            (throw (ex-info "No provider is available for prompt-cache context."
                            {:type :svar.llm/no-provider})))

        [_ _ cache-opts]
        (prepare-llm-opts (:messages opts) opts)

        routed-opts
        (-> (routed-params cache-opts provider model-map)
            apply-known-tool-quirk)]

    (prompt-cache-context-for-opts routed-opts)))

(defn context-budget
  "Resolve the SAME input/output budget used by routed preflight, without inference.
   Returns provider/model identity, declared limits/tokenizer, requested output reserve
   and :max-input-tokens. Explicit output controls participate in the total-window bound.
   `:output-ceiling` is the largest `max_tokens` the provider accepts (see
   `router/model-output-ceiling`); a caller that raises one call's budget through
   `:extra-body` stays at or below it."
  [router opts]
  (let [resolved
        (router/resolve-routing router (routing-opts-with-reasoning opts))

        [provider model-map]
        (or (router/select-provider router (:prefs resolved))
            (throw (ex-info "No provider is available for context budget."
                            {:type :svar.llm/no-provider})))

        routed
        (inject-routed-params opts provider model-map)

        budget-opts
        (resolve-opts router routed)

        output-ceiling
        (router/model-output-ceiling model-map)]

    (cond-> (merge (select-keys model-map [:context :input-limit :output-limit :tokenizer])
                   {:provider-id (:id provider)
                    :model (:name model-map)
                    :output-reserve (or (:output-reserve budget-opts) router/DEFAULT_OUTPUT_RESERVE)
                    :max-input-tokens (router/max-input-tokens (:name model-map) budget-opts)})
      output-ceiling
      (assoc :output-ceiling output-ceiling))))

(defn- resolved-network-timeout
  "Single point of truth for the streaming-timeout precedence chain:
   caller > router > package-default. `contains?` (not `or`) at each
   layer so an explicit `nil` from the caller disables the watchdog
   without falling through to the router default.

   `k` is one of `:timeout-ms`, `:ttft-timeout-ms`,
   `:first-byte-timeout-ms`, `:idle-timeout-ms`, `:semantic-timeout-ms`.
   `default` is `router/DEFAULT_*_MS`. Mirrors what `resolve-opts` / `ask-code!*` /
   `ask!*` already do internally; lifted here so every public entrypoint resolves
   the same way."
  [opts router-network k default]
  (let [value (cond (contains? opts k) (get opts k)
                    (contains? router-network k) (get router-network k)
                    :else default)]
    (if (= k :first-byte-timeout-ms) (validated-first-byte-timeout-ms value) value)))

(def ^:private WATCHDOG_DEFAULTS
  "Package defaults that a streaming request applies when neither the caller nor the
   router network sets a limit. The whole-request `:timeout-ms` has no stream default."
  [[:ttft-timeout-ms router/DEFAULT_TTFT_TIMEOUT_MS]
   [:first-byte-timeout-ms router/DEFAULT_FIRST_BYTE_TIMEOUT_MS]
   [:idle-timeout-ms router/DEFAULT_IDLE_TIMEOUT_MS]
   [:semantic-timeout-ms router/DEFAULT_SEMANTIC_TIMEOUT_MS] [:timeout-ms nil]])

(defn watchdog-limits
  "Streaming watchdog limits that svar applies to one request, as positive
   milliseconds. Precedence per key is caller `opts`, then `router-network`, then the
   package default. A key is absent when its watchdog is off, for example after an
   explicit nil."
  ([opts] (watchdog-limits opts nil))
  ([opts router-network]
   (into {}
         (keep (fn [[k default]]
                 (let [v (resolved-network-timeout opts router-network k default)]
                   (when (and (number? v) (pos? (long v))) [k (long v)]))))
         WATCHDOG_DEFAULTS)))

(defn watchdog-deadline-ms
  "Wall-clock ms when the next svar watchdog closes one request attempt, or nil.

   `limits` is a `watchdog-limits` map. `attempt` has `:started-ms`, the last stream
   event `:byte-ms`, the last model output `:output-ms` and the last keepalive of
   hidden thinking `:thinking-ms`; the last three are nil until they occur. Before the
   first stream event, svar waits for the response headers, then for the first body
   byte. After it, svar closes on transport silence (idle) or on model silence
   (semantic). A keepalive inside a thinking block is model progress. A caller that
   sees parsed events only misses SSE comments, so a passed idle estimate gives way
   to the next deadline that has not passed."
  [limits {:keys [started-ms byte-ms output-ms thinking-ms]} now-ms]
  (when started-ms
    (let [{:keys [ttft-timeout-ms first-byte-timeout-ms idle-timeout-ms semantic-timeout-ms
                  timeout-ms]}
          limits

          shortest
          (fn [vs]
            (some->> vs
                     (remove nil?)
                     seq
                     (apply min)))

          candidates
          (if byte-ms
            [(when idle-timeout-ms (+ (long idle-timeout-ms) (long byte-ms)))
             (when semantic-timeout-ms
               (+ (long semantic-timeout-ms)
                  (max (long (or output-ms started-ms)) (long (or thinking-ms 0)))))]
            (let [headers-ms
                  (when-let [wait-ms (shortest [ttft-timeout-ms timeout-ms])]
                    (+ (long wait-ms) (long started-ms)))

                  body-ms
                  (shortest [first-byte-timeout-ms idle-timeout-ms])]

              [headers-ms (when (and headers-ms body-ms) (+ (long headers-ms) (long body-ms)))]))]

      (shortest (filter #(and % (> (long %) (long now-ms))) candidates)))))

(defn routed-chat-completion
  "Routes a chat-completion across providers with fallback.

   opts may include:
     - :routing, :on-chunk, :reasoning, :extra-body — routing inputs.
     - :timeout-ms      — whole-request HTTP timeout (svar passes this
                          to babashka.http-client's `:timeout`).
     - :ttft-timeout-ms — time-to-first-token (pre-headers) ceiling.
                          Interrupts `HttpClient.send` if the upstream
                          never returns response headers within the
                          window. Raises `:svar.core/stream-ttft-timeout`.
     - :first-byte-timeout-ms — post-headers ceiling until the first stream
                                byte. Raises `:svar.core/stream-idle-timeout`
                                with `:first-byte? true`.
     - :idle-timeout-ms — inter-chunk idle ceiling after the first byte.
     - :semantic-timeout-ms — model/progress ceiling while transport pings
                              may continue.

   Precedence per key: caller `opts` > router `:network` > package
   default. Pass an explicit `nil` to disable the corresponding watchdog."
  [router messages opts]
  (let [resolved
        (router/resolve-routing router (routing-opts-with-reasoning opts))

        network
        (:network router)

        timeout-ms
        (resolved-network-timeout opts network :timeout-ms router/DEFAULT_TIMEOUT_MS)

        ttft-timeout-ms
        (resolved-network-timeout opts network :ttft-timeout-ms router/DEFAULT_TTFT_TIMEOUT_MS)

        first-byte-timeout-ms
        (resolved-network-timeout opts
                                  network
                                  :first-byte-timeout-ms
                                  router/DEFAULT_FIRST_BYTE_TIMEOUT_MS)

        idle-timeout-ms
        (resolved-network-timeout opts network :idle-timeout-ms router/DEFAULT_IDLE_TIMEOUT_MS)

        semantic-timeout-ms
        (resolved-network-timeout opts
                                  network
                                  :semantic-timeout-ms
                                  router/DEFAULT_SEMANTIC_TIMEOUT_MS)]

    (router/with-provider-fallback router
                                   (:prefs resolved)
                                   (fn [provider model-map]
                                     (let [{:keys [extra-body api-style responses-path llm-headers]}
                                           (inject-routed-params opts provider model-map)]
                                       (chat-completion
                                         messages
                                         (:name model-map)
                                         (:api-key provider)
                                         (:base-url provider)
                                         (cond-> {:extra-body extra-body
                                                  :api-style api-style
                                                  :timeout-ms timeout-ms
                                                  :ttft-timeout-ms ttft-timeout-ms
                                                  :first-byte-timeout-ms first-byte-timeout-ms
                                                  :idle-timeout-ms idle-timeout-ms
                                                  :semantic-timeout-ms semantic-timeout-ms
                                                  :router-handles-transients? true}
                                           (:id provider)
                                           (assoc :provider-id (:id provider))

                                           (:on-chunk opts)
                                           (assoc :on-chunk (:on-chunk opts))

                                           responses-path
                                           (assoc :responses-path responses-path)

                                           llm-headers
                                           (assoc :llm-headers llm-headers))))))))

;; =============================================================================
;; Explicit session protocol
;; =============================================================================

(defprotocol StatefulSession
  (-ask-session! [session input])
  (-close-session! [session])
  (-session-history [session])
  (-session-status [session]))

;; =============================================================================
;; ask!* - Low-level structured output (primitive, no routing)
;; =============================================================================

;; Forward declaration - ask!* is defined next, ask! (routed) wraps it below
(declare ask!*)

;; =============================================================================
;; ask! - Routed structured output (ALL calls go through the router)
;; =============================================================================

(defn ask!
  "Structured output with automatic provider routing, fallback, and rate limiting.

   When `router` is an explicit session from `open-session`, `opts` is the next
   turn (text, canonical message(s), or `{:input ...}` plus ordinary call
   options). `{:history [...]}` replaces the session's canonical replay history
   and starts a new logical Responses chain on the SAME physical WebSocket. A
   per-turn `:routing :model` also switches the logical chain while retaining
   that socket; changing providers on an existing session is rejected.

   Params:
   `router` - Router instance from make-router. Required.
   `opts` - Map. Accepts all opts that ask!* accepts, plus:
     :routing - Map with routing preferences:
       :optimize - :cost, :intelligence, or :speed (nil = first model)
       :provider - keyword, override specific provider
       :model - string, override specific model
       :on-transient-error - :hybrid (default), :auto-route-cross-providers,
                             :fallback-model-in-the-same-provider, :fail
       :on-auth-error - :fallback-provider opts into provider-scoped credential
                        failover before visible output; unset means fail.
       :refresh-credentials - fn of {:provider :model :error :attempt :max-retries}
                        called after an auth rejection; answers the provider map
                        to re-send with on the same provider, or nil to decline.
       :exclude-providers - set of provider ids to skip for this call.
     :reasoning - Abstract reasoning depth: :low, :balanced, or :deep
       (strings + OpenAI-style :low/:medium/:high aliases also accepted).
       Automatically translated per the selected model's api-style:
         OpenAI/GPT-5/o-series → `{:reasoning_effort \"low|medium|high\"}`
         Anthropic Claude 4.x  → `{:thinking {:type \"enabled\" :budget_tokens N}}`
         Z.ai GLM-4.6+         → `{:thinking {:type \"enabled\"|\"disabled\"}}`
       Models without `:reasoning?` in their metadata ignore this silently.
       Anything set in `:extra-body` wins over this automatic translation.
     :preferred-reasoning-effort - Provider-native rung to aim for
       (`router/EFFORT_LADDER`, e.g. \"xhigh\"). Each attempt sends the rung
       of its own model that is nearest (`nearest-reasoning-effort`), so
       fallback keeps every model. A model that offers no rung uses
       `:reasoning`. An exact `:reasoning-effort` wins.
     :preserved-thinking? - Z.ai-only. When true AND the selected model uses
       `:reasoning-style :zai-thinking`, emits `clear_thinking: false` so
       reasoning_content is preserved across assistant turns (Preserved
       Thinking on GLM-5 / GLM-4.7). Callers MUST echo the unmodified
       reasoning_content back in subsequent assistant turns or quality and
       cache hit rates degrade. No-op on non-z.ai styles. The Coding Plan
       endpoint (`:zai-coding`) has preserved thinking ON by default
        server-side - setting this flag is harmless there.
     :thinking-display - Claude adaptive thinking only: \"summarized\" (the
        default) streams a readable thinking summary; \"omitted\" sends empty
        thinking blocks and no thinking_delta events, so the answer can start
        sooner. Accepts strings or keywords. Unknown values and other models
        ignore it. A `:thinking` map in `:extra-body` wins.
     :extra-body - Map merged into the API request body. Use this to pass
       provider-specific params (e.g. {:temperature 0.3}, {:top_p 0.9}) or
       to override reasoning params with explicit wire-shape overrides.
     :cache-system? - When true, marks the system message (caller-system +
       inlined spec-prompt) as a cache breakpoint. On Anthropic this
       emits `cache_control: {type: \"ephemeral\"}` on the last block of
       the system message; on other api-styles the marker is stripped
       (OpenAI implicit caching keys on the same stable prefix without a
       client signal). For finer control, use `(svar/cached ...)` blocks
       directly inside system/user/assistant content vectors.
     :schema-tail-pointer? - Boolean, default true. Appends a short
       reminder to the last user message that points back to the cached
       schema in the system message. Restores recency-driven schema
       adherence after head-inlining the schema body. Pass `false` for
       head-only mode. See `ask!*` for the full rationale.
     :on-format-error - Routing strategy when a provider returns content
       that fails schema parsing. One of:
         :fail               (default) - throw with the full forensic envelope.
         :fallback-provider  - treat the failure as transient and try the
            next provider/model in the fleet, excluding the offender. The
            final exception (when all providers fail) is the LAST format
            error seen, with `:routed/trace` and `:format-failed`
            merged into ex-data. Pairs well with `:format-retries N` per
            provider - retries first absorb prose-leaks locally, fallback
            kicks in only when the whole model is broken for this spec.
     :format-retries / :format-retry-on / :json-object-mode? - See `ask!*`.
       These reach the LLM call via the routed-params pipeline.

   Network / streaming timeouts (precedence per key: caller `opts` > router
   `:network` > package default; pass an explicit `nil` to disable):
     :timeout-ms      - Whole-request HTTP timeout. Default
                        `router/DEFAULT_TIMEOUT_MS` (5 min).
     :ttft-timeout-ms - Time-to-first-token: bounds the pre-headers
                        phase by interrupting the calling thread inside
                        `HttpClient.send` if no response headers arrive
                        within the window. Surfaces typed ex-info
                        `:type :svar.core/stream-ttft-timeout`. Default
                        `router/DEFAULT_TTFT_TIMEOUT_MS` (2 minutes).
     :idle-timeout-ms - Inter-chunk idle ceiling for streaming responses.
                        Closes the body `InputStream` if no SSE bytes
                        arrive within the window. Surfaces
                        `:type :svar.core/stream-idle-timeout`. Resets
                        on every line incl. SSE `: ping` comments, so
                        the watchdog is ping-aware for free. Default
                        `router/DEFAULT_IDLE_TIMEOUT_MS` (120 s).
     For Opus-style extended-thinking workloads bump `:idle-timeout-ms`
     to 240000-300000; reproductions of legitimate 185 s silences are
     documented in anthropics/claude-agent-sdk-typescript#44."
  [router opts]
  (if (satisfies? StatefulSession router)
    (-ask-session! router opts)
    ;; Bind the caller's cancellation hook across the whole routed call (all
    ;; fallback attempts + backoff sleeps). See `*cancel-fn*`.
    (binding [*cancel-fn* (or (:cancel-fn opts) *cancel-fn*)]
      (let [resolved (router/resolve-routing router (routing-opts-with-reasoning opts))]
        (router/with-provider-fallback
          router
          (:prefs resolved)
          (fn [provider model-map]
            (ask!* router (inject-routed-params opts provider model-map))))))))

;; =============================================================================
;; ask!* - Main structured output function (primitive)
;; =============================================================================

;; =============================================================================
;; Format-retry support - in-process retry on schema-rejected provider output
;; =============================================================================
;;
;; Some providers (notably GLM-5.1 under `:deep` reasoning) emit a bare prose
;; string in `content` instead of the schema-conformant JSON object. svar
;; rejects loudly with `:svar.spec/schema-rejected`, but if every rejection
;; bubbles up to the caller's agent loop (Vis/RLM/etc.), the user pays for
;; provider noise out of their iteration budget AND loses post-mortem signal.
;;
;; `:format-retries` lets `ask!*` absorb that noise locally: catch the
;; schema-rejection, append a tiny FORMAT-RETRY turn to messages, and re-call
;; the provider. Tokens are still billed (we cannot avoid the bad attempt's
;; tokens - the provider already produced them) but the caller sees one
;; logical `ask!` call, not N visible failed iterations.
;;
;; Retries are NOT semantic agent retries. The retry message is a transport
;; instruction, not feedback to the model's task. Keep it short.

(def ^:private DEFAULT_FORMAT_RETRY_TYPES
  "Exception `:type`s that trigger an in-process format retry. Default set
   covers schema-shape failures (bare prose, wrong top-level type, missing
   required fields). Callers can extend via `:format-retry-on`."
  #{:svar.spec/schema-rejected :svar.spec/required-field-missing})

;; =============================================================================
;; Schema tail pointer - recency anchor past the cache breakpoint
;; =============================================================================
;;
;; The full schema-prompt is inlined into the SYSTEM message for cache
;; friendliness (Anthropic breakpoint covers caller-system + schema in one
;; cached prefix; OpenAI implicit caching keys on the same stable head).
;; That placement, taken alone, weakens schema adherence: the model attends
;; most strongly to the most recent tokens before generation, and a long
;; multi-turn transcript can dilute a head-anchored schema.
;;
;; The tail pointer is a tiny (~30 tok) reminder appended as the LAST text
;; block of the LAST user message. It does NOT repeat the schema body -
;; that stays cached at the head - it just points back to it. Sits PAST
;; any cache breakpoint on Anthropic, so it never bloats the cached prefix
;; and never burns a breakpoint slot. Tokens billed per call are cheap and
;; constant.
;;
;; Empirically restores recency-driven schema adherence to pre-v0.4.0
;; levels while keeping the v0.4.0 cache wins. Callers who explicitly want
;; the head-only placement (e.g. quirky local models that double-emit on
;; reminders) can opt out with `:schema-tail-pointer? false`.

(def ^:private SCHEMA_TAIL_POINTER
  "Short schema-pointer text appended as the last block of the last user
   message. Does not repeat the schema body - points back to the cached
   schema in the system message. Sits past the cache breakpoint, so it is
   billed but never cached, never burns a breakpoint slot."
  (str "Reply with one JSON object matching the schema in the system message.\n"
       "First non-whitespace character MUST be `{`. "
       "No prose. No markdown commentary. No explanation."))

(defn- append-schema-tail-pointer
  "Appends `SCHEMA_TAIL_POINTER` as a trailing text block on the LAST user
   message. If no user message exists in `messages`, appends a new user
   message carrying just the pointer (degenerate input - schema-only ask).

   Multimodal content is preserved: the pointer is added as one extra text
   block alongside any existing text/image blocks in the user content vec."
  [messages]
  (let [v
        (vec messages)

        last-user-idx
        (->> v
             (map-indexed vector)
             (filter (fn [[_ m]]
                       (= "user" (:role m))))
             last
             first)]

    (if last-user-idx
      (update v
              last-user-idx
              (fn [{:keys [content] :as m}]
                (assoc m
                  :content (conj (normalize-content content)
                                 {:type "text" :text SCHEMA_TAIL_POINTER}))))
      (conj v {:role "user" :content [{:type "text" :text SCHEMA_TAIL_POINTER}]}))))

(defn- format-retry-prompt
  "Tiny re-prompt appended after the model's failed assistant response. Kept
   short - long retry messages waste tokens on every attempt and dilute the
   instruction. Echoes the parser's exact reason verbatim so the model sees
   which contract clause it violated."
  [attempt total reason received-type field]
  (str "FORMAT RETRY ("
       attempt
       "/"
       total
       ").\n"
       "Previous response violated the structured-output contract:\n"
       "  reason: "
       (name (or reason :unknown))
       "\n"
       "  received-type: "
       (or received-type "?")
       (when field (str "\n  field: " (name field)))
       "\n\n" "Return ONLY one JSON object matching the schema in the system message.\n"
       "First non-whitespace character MUST be `{`.\n"
       "No prose. No markdown commentary. No explanation."))

(defn- append-format-retry-turn
  "Appends [assistant<previous-bad-content>, user<retry-prompt>] to messages
   so the model sees its own failed output AND the corrective instruction.
   Empirically outperforms a bare retry instruction - the model self-diagnoses
   what it produced."
  [messages prev-content attempt total reason received-type field]
  (conj (vec messages)
        {:role "assistant" :content [{:type "text" :text (or prev-content "")}]}
        {:role "user"
         :content [{:type "text"
                    :text (format-retry-prompt attempt total reason received-type field)}]}))

(defn- envelope-data
  "Forensic envelope merged into every error ex-data thrown from `ask!*`. No
   truncation - callers (Vis triage, post-mortem tooling) need the full raw
   value to reproduce / persist / display. If a consumer wants a preview, it
   can substr `:content` itself; svar must not destroy forensic data here."
  [{:keys [model api-style chat-url duration-ms api-usage reasoning content provider-state
           http-response provider-id]}]
  (cond-> {:model model
           :api-style api-style
           :chat-url chat-url
           :duration-ms duration-ms
           :api-usage api-usage
           :reasoning reasoning
           :content content
           :provider-state provider-state
           :http-response http-response}
    provider-id
    (assoc :provider-id provider-id)))

(defn- api-usage->tokens
  "Project canonical api-usage shape (Phase A) onto the flat caller-facing
   `:tokens` map returned by ask! / ask-code!.

   The canonical shape carries :input-tokens / :input-tokens-details /
   :output-tokens / :output-tokens-details / :total-tokens / :raw.
   This projection flattens onto the historical keys with TOTAL semantics:

     {:input         <input-tokens, TOTAL across providers>
      :output        <output-tokens>
      :reasoning     <output-tokens-details.reasoning>
      :total         <total-tokens>
      :cached        <input-tokens-details.cache-read>
      :cache-created <input-tokens-details.cache-write>
      :input-regular <input-tokens-details.regular>}

   `:input` now ALWAYS means TOTAL prompt tokens — Anthropic-additive
   raw values are summed at the canonical-normalizer boundary, so vis
   loop / TUI footer / Telegram tagline read one consistent value."
  [api-usage]
  (usage/canonical->tokens api-usage))

(defn- token-stats->tokens
  [token-stats]
  (let [cached
        (:cached-tokens token-stats)

        cache-created
        (:cache-creation-tokens token-stats)]

    (cond-> {:input (:input-tokens token-stats)
             :output (:output-tokens token-stats)
             :reasoning (:reasoning-tokens token-stats)
             :total (:total-tokens token-stats)}
      (some? cached)
      (assoc :cached cached)

      (some? cache-created)
      (assoc :cache-created cache-created))))

(declare empty-reply-anomaly-type
         output-cap-message
         refusal-message
         call-with-empty-reply-resend
         sum-api-usage)

(defn ask!*
  "Low-level ask - calls the LLM directly without routing. Use ask! instead.

   Includes automatic pre-flight context limit checking. If your input exceeds
   the model's context window, throws a clear error with actionable suggestions
   BEFORE making the API call.

   Supports multimodal input via the `user` + `image` helpers.

   Params:
   `opts` - Map with keys:
     - :spec - Spec definition, required.
     - :messages - Vector of message maps, required.
     - :model - String, required. LLM model to use.
     - :output-reserve - Integer, optional.
     - :check-context? - Boolean, optional. When on (default), DIRECT
       Anthropic providers (`:api-style :anthropic`) auto-refine the
       pre-flight estimate with Anthropic's free exact `count_tokens` API
       near the context limit (>= `router/CONTEXT_REFINE_UTILIZATION`),
       falling back to the offline tiktoken estimate on any failure.
     - :timeout-ms - Integer, optional.
     - :format-retries - Integer, optional. Default 0. Number of in-process
       retries when the provider returns content that fails schema parsing
       (e.g. bare prose, wrong top-level type, missing required fields).
       Each retry is a separate HTTP call - tokens are still billed by the
       provider - but the caller sees one logical `ask!` call rather than
       multiple visible failures. Disabled when `:on-chunk` is provided
       (streaming + retries don't compose). See also `:format-retry-on`.
     - :format-retry-on - Set of exception `:type` keywords that trigger a
       format retry. Defaults to
       #{:svar.spec/schema-rejected :svar.spec/required-field-missing}.
       Callers can opt in to retrying `:svar.llm/empty-content` (provider
       returned reasoning but no content) by including it in the set.
     - :on-empty-reply-resend - Fn of 1 arg, optional. Observability hook
       fired before each transparent empty-reply re-send with
       {:model :provider-id :attempt :max-resends :delay-ms :error}.
       Exceptions thrown by the hook are logged and swallowed.
     - :json-object-mode? - Boolean, optional. When true AND the selected
       provider uses `:openai-compatible-chat` api-style, auto-injects
       `response_format: {type: \"json_object\"}` into the request body.
       Hardens prose-leaking models (GLM family historically leaks prose into
       `content` under `:deep` reasoning). When unset, `ask!` uses the routed
       model's metadata (GLM family is opted in by default). When the caller
       already sets `:response_format` in `:extra-body`, that wins.
     - :schema-tail-pointer? - Boolean, optional. Default true. Appends a
       short (~30 tok) reminder as the last text block of the last user
       message that points back to the schema in the system message. Does
       NOT repeat the schema body - the body stays cached at the head.
       Restores recency-driven schema adherence after head-inlining the
       schema for cache friendliness. Pass `false` for head-only mode
       (rare - mostly for quirky local models that double-emit on
       reminders, or for benchmarking the placement effect).

   Returns:
   Map with :result, :tokens, :cost, :duration-ms. When format retries
   occurred, includes :format-attempts - a vector of per-attempt records
   carrying the full content, reasoning, api-usage, and rejection reason for
   each failed attempt before the final success.

   Throws:
   ex-info with full forensic envelope merged into ex-data: :model,
   :api-style, :chat-url, :duration-ms, :api-usage, :reasoning, :content,
   :http-response, plus :format-attempts when retries were exhausted. No
   truncation - ex-data is the canonical post-mortem record."
  [router opts0]
  (let [{:keys [spec schema-tail-pointer?] :as opts0}
        opts0

        {:keys [model api-key base-url api-style timeout-ms ttft-timeout-ms first-byte-timeout-ms
                idle-timeout-ms semantic-timeout-ms check-context? output-reserve network pricing
                context-limits responses-path llm-headers]}
        (resolve-opts router opts0)

        provider-id
        (:provider-id opts0)

        chat-url
        (make-chat-url base-url api-style)

        schema-prompt
        (spec/spec->prompt spec)

        ;; Schema placement: full schema body is inlined into the SYSTEM
        ;; message (head, cache-friendly) AND a tiny tail pointer is
        ;; appended to the LAST user message (recency-friendly). The
        ;; pointer does not repeat the schema body - it just points back
        ;; to the cached schema in system. Trade-off rationale:
        ;;  - Schema body is the most stable thing in the payload; head
        ;;    placement lets a single cache_control breakpoint (or OpenAI
        ;;    implicit caching) cache caller-system + schema together.
        ;;  - Tail pointer sits past the breakpoint, so it is billed per
        ;;    call but never cached and never burns a breakpoint slot.
        ;;  - Recency-bias on schema adherence is restored without losing
        ;;    cache wins. Pre-v0.4.0 (schema as the only tail content)
        ;;    had recency but no caching. v0.4.0 (head-only) had caching
        ;;    but degraded adherence. This is both.
        ;;  - `:schema-tail-pointer? false` opts out (head-only mode) for
        ;;    quirky models that double-emit on reminders.
        ;; Step 1: schema injection FIRST so that auto-cache can tag
        ;; the actual last block (schema-prompt) after we've added it.
        ;; Running apply-llm-opts before schema injection would tag the
        ;; ORIGINAL last block, but then schema-injection appends a new
        ;; block past the marker — cache breakpoint lands on the
        ;; pre-schema block, schema body falls outside the cache prefix.
        in-msgs
        (vec (:messages opts0))

        sys-idx
        (->> in-msgs
             (map-indexed vector)
             (some (fn [[i m]]
                     (when (= "system"
                              (some-> (:role m)
                                      name))
                       i))))

        with-spec
        (if sys-idx
          (update in-msgs
                  sys-idx
                  (fn [{:keys [content] :as m}]
                    (assoc m
                      :content (conj (normalize-content content)
                                     {:type "text" :text schema-prompt}))))
          (into [{:role "system" :content [{:type "text" :text schema-prompt}]}] in-msgs))

        ;; Step 2: caller-opt → wire-body chokepoint. Runs ONCE per call
        ;; so role normalisation / top-level :system / auto-cache /
        ;; :cache-key forwarding all land in one place. With schema
        ;; already injected, auto-cache tags the last block which is
        ;; the schema prompt itself — exactly what we want.
        ;; Wrappers (abstract!*, eval!*, refine!*, sample!*) inherit by
        ;; merging caller opts into their inner ask!* call.
        [with-cache opts]
        (apply-llm-opts with-spec opts0)

        ;; Tail pointer ON by default - only skipped when caller passes
        ;; an explicit `false`. `nil`/missing → ON.
        with-tail
        (if (false? schema-tail-pointer?) with-cache (append-schema-tail-pointer with-cache))

        base-messages
        with-tail

        ;; Count the same output-format declaration that transport receives.
        caller-extra-body
        (or (router/keyword-body (:extra-body opts)) {})

        extra-body
        (cond-> caller-extra-body
          (and (contains? #{:openai-compatible-chat :openai-compatible-responses} api-style)
               (:json-object-mode? opts)
               (not (contains? caller-extra-body :response_format)))
          (assoc :response_format {:type "json_object"}))

        ;; Pre-flight and transport share the prepared accounting implementation.
        preflight-accounting
        (when check-context?
          (responses-accounting base-messages
                                model
                                (assoc opts
                                  :api-style api-style
                                  :base-url base-url
                                  :extra-body extra-body)))

        check-opts
        (cond-> {:context-limits context-limits
                 :input-limit (:input-limit opts)
                 :tokenizer (:tokenizer opts)
                 :message-token-counter (:message-token-counter opts)
                 :input-tokens (preflight-input-tokens model
                                                       base-messages
                                                       (assoc opts :extra-body extra-body)
                                                       preflight-accounting)
                 :exact-count-fn (anthropic-exact-count-fn base-messages
                                                           model
                                                           {:api-style api-style
                                                            :api-key api-key
                                                            :base-url base-url
                                                            :provider-id provider-id
                                                            :llm-headers llm-headers})}
          output-reserve
          (assoc :output-reserve output-reserve))

        context-check
        (when check-context?
          (let [check (router/check-context-limit model base-messages check-opts)]
            (when-not (:ok? check)
              (anomaly/incorrect! (:error check)
                                  (cond-> {:type :svar.core/context-overflow
                                           :model model
                                           :input-tokens (:input-tokens check)
                                           :max-input-tokens (:max-input-tokens check)
                                           :overflow (:overflow check)
                                           :utilization (:utilization check)
                                           :suggestion
                                           (str "Reduce task content by ~"
                                                (int (* (double (:overflow check)) 0.75))
                                                " words, " "or use a larger context model.")}
                                    preflight-accounting
                                    (assoc :request-accounting preflight-accounting))))
            check))

        ;; API call - streaming if :on-chunk provided
        on-chunk
        (:on-chunk opts)

        streaming-on-chunk
        (when on-chunk
          (fn [{:keys [content reasoning provider-state api-usage thinking-alive?]}]
            (let [tokens
                  (api-usage->tokens api-usage)

                  cost
                  (when api-usage
                    (router/estimate-cost model
                                          (or (:input-tokens api-usage) 0)
                                          (or (:output-tokens api-usage) 0)
                                          pricing
                                          {:api-usage api-usage :api-style api-style}))

                  partial-map
                  (jsonish/parse-partial content)

                  coerced
                  (when partial-map
                    (try (spec/str->data-with-spec (json/write-json-str partial-map)
                                                   spec
                                                   {:partial? true})
                         (catch Exception _ partial-map)))]

              ;; Fire callback when reasoning OR content is available.
              ;; Reasoning streams before content - don't gate on content.
              ;; Hidden thinking has neither: forward its keepalive.
              (when (or coerced (some? reasoning) thinking-alive?)
                (on-chunk (cond-> {:result coerced
                                   :reasoning reasoning
                                   :provider-state provider-state
                                   :tokens tokens
                                   :cost (when cost
                                           (select-keys cost
                                                        [:input-cost :output-cost :total-cost]))
                                   :done? false}
                            thinking-alive?
                            (assoc :thinking-alive? true)))))))

        retry-opts
        (cond-> (merge network
                       {:timeout-ms timeout-ms
                        :api-style api-style
                        ;; Carry resolved streaming timeouts verbatim so explicit nil
                        ;; disables each phase-specific deadline.
                        :ttft-timeout-ms ttft-timeout-ms
                        :first-byte-timeout-ms first-byte-timeout-ms
                        :idle-timeout-ms idle-timeout-ms
                        :semantic-timeout-ms semantic-timeout-ms})
          provider-id
          (assoc :provider-id provider-id)

          (some? (:stateless-items? opts))
          (assoc :stateless-items? (:stateless-items? opts))

          ;; A routed call owns ONE retry phase: the router's. Without this key the
          ;; low-level ladder retried a 429 before the router saw it, so `:fail-fast?`
          ;; never applied and the two ladders multiplied the requests.
          (:router-handles-transients? opts)
          (assoc :router-handles-transients? true)

          ;; The low-level HTTP ladder heals inside ONE call; route its
          ;; retries to the caller's RAW `on-chunk` (the same seam the
          ;; router emits routing events on) so a provider overload is
          ;; visible progress instead of a frozen bubble.
          on-chunk
          (assoc :on-retry
            on-chunk :model
            model)

          streaming-on-chunk
          (assoc :on-chunk streaming-on-chunk)

          (seq extra-body)
          (assoc :extra-body extra-body)

          responses-path
          (assoc :responses-path responses-path)

          llm-headers
          (assoc :llm-headers llm-headers))

        ;; Format-retry config. Streaming + retries don't compose (per-attempt
        ;; partial-parse callbacks would confuse consumers about which attempt
        ;; the stream belongs to), so retries are forced to 0 in streaming.
        format-retries
        (long (or (:format-retries opts) 0))

        retry-types
        (or (:format-retry-on opts) DEFAULT_FORMAT_RETRY_TYPES)

        effective-retries
        (if streaming-on-chunk 0 format-retries)

        do-attempt
        (fn do-attempt [msgs attempt-n]
          (let [[{:keys [content reasoning provider-state api-usage http-response
                         stream-finalization request-accounting]} attempt-duration-ms]
                (util/with-elapsed (chat-completion msgs model api-key chat-url retry-opts))

                stream-finalization
                (or stream-finalization (:stream-finalization http-response))]

            (trove/log! {:level :info
                         :data (log-data {:model model
                                          :duration-ms attempt-duration-ms
                                          :input-tokens (:input-tokens api-usage)
                                          :output-tokens (:output-tokens api-usage)
                                          ;; nil distinguishes "no field in response" from
                                          ;; "field present but empty" - crucial for triaging
                                          ;; provider quirks where content is omitted entirely
                                          ;; versus returned as an empty string.
                                          :reasoning-length (when reasoning (count reasoning))
                                          :content-length (when content (count content))
                                          :content-preview
                                          (when content (subs content 0 (min 200 (count content))))
                                          :attempt attempt-n})
                         :msg "HTTP response received"})
            ;; Structured output REQUIRES content, so ANY blank reply throws -
            ;; but the finish reason (same classifier as `ask-code!*`) decides
            ;; WHICH type and whether a transparent re-send can help:
            ;;   - token cap         -> :svar.llm/max-tokens-exceeded (a
            ;;     re-send cannot fix it; propagates immediately). An unknown
            ;;     finish reason with billed output tokens is a token cap too.
            ;;   - clean stop        -> :svar.llm/empty-content marked NOT
            ;;     resend-eligible: the model DELIBERATELY emitted nothing, a
            ;;     prompt-quality problem for `:format-retry-on`, not a stall
            ;;   - unknown/truncated -> :svar.llm/empty-content, resend-eligible
            ;;     (emission stall on an accepted request; healed by
            ;;     `call-with-empty-reply-resend` before callers ever see it)
            (when (or (= "refusal" (:finish-reason stream-finalization)) (str/blank? content))
              (let [anomaly-type
                    (empty-reply-anomaly-type (some-> stream-finalization
                                                      :finish-reason
                                                      str)
                                              (:output-tokens api-usage))

                    throw-type
                    (or anomaly-type :svar.llm/empty-content)

                    stop-details
                    (:stop-details stream-finalization)

                    refusal?
                    (= :svar.llm/refusal throw-type)]

                (throw
                  (ex-info
                    (cond (= :svar.llm/max-tokens-exceeded throw-type)
                          (output-cap-message (:finish-reason stream-finalization)
                                              (:output-tokens api-usage)
                                              "structured output")
                          refusal? (refusal-message stop-details)
                          :else
                          (str "The model produced reasoning but no structured JSON output. "
                               "This usually means the response budget was consumed by reasoning, "
                               "the spec could not be satisfied for the given input, or the task "
                               "is ambiguous. Retry by emitting a minimal valid JSON matching the "
                               "iteration spec; if the task is ambiguous, clarify intent or shrink "
                               "context."))
                    (cond-> (assoc (envelope-data {:model model
                                                   :api-style api-style
                                                   :chat-url chat-url
                                                   :duration-ms attempt-duration-ms
                                                   :api-usage api-usage
                                                   :reasoning reasoning
                                                   :content content
                                                   :provider-state provider-state
                                                   :http-response http-response
                                                   :stream-finalization stream-finalization
                                                   :provider-id provider-id})
                              :type throw-type
                              :attempt attempt-n)
                      (nil? anomaly-type)
                      (assoc :empty-reply-resend-eligible? false)

                      stop-details
                      (assoc :stop-details stop-details))))))
            {:content content
             :request-accounting request-accounting
             :reasoning reasoning
             :provider-state provider-state
             :api-usage api-usage
             :http-response http-response
             :duration-ms attempt-duration-ms}))]

    (loop [msgs
           base-messages

           attempt
           0

           prior-attempts
           []]

      ;; Two-step outcome: HTTP first (which may throw `:svar.llm/empty-content`
      ;; with the envelope ALREADY in ex-data because `do-attempt` populated
      ;; it), then parse (which throws `:svar.spec/schema-rejected` /
      ;; `:svar.spec/required-field-missing` from the spec layer - spec has
      ;; no idea about HTTP, so its ex-data carries no envelope). We capture
      ;; the HTTP envelope OUTSIDE the parse try/catch so it's available for
      ;; both branches and merges into the terminal throw regardless of which
      ;; step failed.
      (let [http-outcome
            (try (-> (call-with-empty-reply-resend {:model model
                                                    :provider-id provider-id
                                                    :on-resend (:on-empty-reply-resend opts)}
                                                   #(do-attempt msgs attempt))
                     (assoc :ok? true))
                 (catch clojure.lang.ExceptionInfo e
                   (let [data
                         (ex-data e)

                         ex-type
                         (:type data)]

                     {:ok? false
                      :ex e
                      :ex-type ex-type
                      :reason (:reason data)
                      :received-type (:received-type data)
                      :retryable? (contains? retry-types ex-type)
                      :content (:content data)
                      :reasoning (:reasoning data)
                      :provider-state (:provider-state data)
                      :api-usage (:api-usage data)
                      :http-response (:http-response data)
                      :duration-ms (:duration-ms data)})))

            ;; If HTTP succeeded, attempt the parse. Bind envelope first so
            ;; it's in scope for both success and parse-failure branches.
            {:keys [content reasoning provider-state api-usage http-response duration-ms
                    request-accounting]}
            http-outcome

            parse-outcome
            (when (:ok? http-outcome)
              (try (let [token-stats (router/count-and-estimate
                                       model
                                       msgs
                                       content
                                       {:pricing pricing
                                        :api-usage api-usage
                                        :api-style api-style
                                        :input-tokens (or (:input-tokens request-accounting)
                                                          (:input-tokens context-check))})]
                     {:ok? true
                      :result (spec/str->data-with-spec content spec)
                      :token-stats token-stats})
                   (catch clojure.lang.ExceptionInfo e
                     (let [data
                           (ex-data e)

                           ex-type
                           (:type data)]

                       {:ok? false
                        :ex e
                        :ex-type ex-type
                        :reason (:reason data)
                        :received-type (:received-type data)
                        :field (:field data)
                        :retryable? (contains? retry-types ex-type)}))))

            ;; Unify outcome:
            ;;   - HTTP failed       -> http-outcome
            ;;   - HTTP ok + parse ok-> parse-outcome merged with envelope
            ;;   - HTTP ok + parse !ok -> parse-outcome merged with envelope
            outcome
            (cond (not (:ok? http-outcome)) http-outcome
                  (:ok? parse-outcome) (assoc parse-outcome
                                         :content content
                                         :reasoning reasoning
                                         :provider-state provider-state
                                         :api-usage api-usage
                                         :http-response http-response
                                         :duration-ms duration-ms)
                  :else (assoc parse-outcome
                          :content content
                          :reasoning reasoning
                          :provider-state provider-state
                          :api-usage api-usage
                          :http-response http-response
                          :duration-ms duration-ms))]

        (cond
          ;; SUCCESS - parse worked; fire done callback, return.
          (:ok? outcome)
          (let [{:keys [result token-stats http-response]}
                outcome

                {:keys [empty-reply-resends empty-reply-resend-usage]}
                http-outcome

                rate-limit
                (ratelimit/parse api-style (:headers http-response))

                ;; Burned empty-reply re-sends are billed by the provider -
                ;; cost is recomputed over the SUMMED usage so :cost stays
                ;; honest, while :tokens stays last-attempt (context-accurate).
                cost-stats
                (if empty-reply-resend-usage
                  (router/count-and-estimate model
                                             msgs
                                             content
                                             {:pricing pricing
                                              :api-usage (sum-api-usage [api-usage
                                                                         empty-reply-resend-usage])
                                              :api-style api-style})
                  token-stats)

                final-result
                result

                attempt-record
                {:attempt attempt
                 :ok? true
                 :duration-ms duration-ms
                 :api-usage api-usage
                 :content content
                 :reasoning reasoning
                 :provider-state provider-state}

                all-attempts
                (conj prior-attempts attempt-record)]

            (log-cache-outcome! {:api-style api-style
                                 :model model
                                 :provider-id provider-id
                                 :cache-key (get-in opts [:extra-body :prompt_cache_key])
                                 :api-usage api-usage
                                 :duration-ms duration-ms})
            (when on-chunk
              (on-chunk (cond-> {:result final-result
                                 :reasoning reasoning
                                 :provider-state provider-state
                                 :tokens (token-stats->tokens token-stats)
                                 :cost (select-keys (:cost cost-stats)
                                                    [:input-cost :output-cost :total-cost])
                                 :done? true}
                          request-accounting
                          (assoc :request-accounting request-accounting))))
            (cond-> {:result final-result
                     :tokens (token-stats->tokens token-stats)
                     :cost (select-keys (:cost cost-stats) [:input-cost :output-cost :total-cost])
                     :duration-ms duration-ms}
              request-accounting
              (assoc :request-accounting request-accounting)

              reasoning
              (assoc :reasoning reasoning)

              rate-limit
              (assoc :rate-limit rate-limit)

              provider-state
              (assoc :provider-state provider-state)

              empty-reply-resends
              (assoc :empty-reply-resends empty-reply-resends)

              empty-reply-resend-usage
              (assoc :empty-reply-resend-usage empty-reply-resend-usage)

              ;; Only surface :format-attempts when retries actually happened.
              ;; Empty / single-element vec is noise on the happy path.
              (> (count all-attempts) 1)
              (assoc :format-attempts all-attempts)))
          ;; RETRYABLE FAILURE with budget remaining - append format-retry turn
          ;; and recur. Token cost of the bad attempt is already sunk (provider
          ;; produced + billed it); we record it for forensic accounting.
          (and (:retryable? outcome) (< attempt effective-retries))
          (let [{:keys [reason received-type field ex-type content reasoning provider-state
                        api-usage http-response duration-ms]}
                outcome

                ;; For empty-content the model produced no `content` to echo
                ;; back. Synthesize a placeholder so the assistant turn isn't
                ;; literally empty (some providers reject empty assistant
                ;; messages on the next call).
                echo-content
                (if (str/blank? content) "<no content; reasoning-only response>" content)

                attempt-record
                {:attempt attempt
                 :ok? false
                 :ex-type ex-type
                 :reason reason
                 :received-type received-type
                 :field field
                 :duration-ms duration-ms
                 :api-usage api-usage
                 :content content
                 :reasoning reasoning
                 :provider-state provider-state
                 :http-response http-response}]

            (trove/log! {:level :warn
                         :id ::format-retry
                         :data (log-data {:model model
                                          :attempt attempt
                                          :max-retries effective-retries
                                          :reason reason
                                          :received-type received-type
                                          :ex-type ex-type
                                          :content-length (when content (count content))})
                         :msg "format-retry: parse failed; re-prompting"})
            (recur (append-format-retry-turn msgs
                                             echo-content
                                             (inc attempt)
                                             effective-retries
                                             (or reason ex-type)
                                             received-type
                                             field)
                   (inc attempt)
                   (conj prior-attempts attempt-record)))
          ;; TERMINAL FAILURE - either non-retryable type or retries exhausted.
          ;; Re-throw with full forensic envelope merged into ex-data.
          :else (let [{:keys [ex ex-type reason received-type field content reasoning provider-state
                              api-usage http-response duration-ms]}
                      outcome

                      attempt-record
                      {:attempt attempt
                       :ok? false
                       :ex-type ex-type
                       :reason reason
                       :received-type received-type
                       :field field
                       :duration-ms duration-ms
                       :api-usage api-usage
                       :content content
                       :reasoning reasoning
                       :provider-state provider-state
                       :http-response http-response}

                      all-attempts
                      (conj prior-attempts attempt-record)]

                  (throw (ex-info (ex-message ex)
                                  (merge (ex-data ex)
                                         (envelope-data {:model model
                                                         :api-style api-style
                                                         :chat-url chat-url
                                                         :duration-ms duration-ms
                                                         :api-usage api-usage
                                                         :reasoning reasoning
                                                         :content content
                                                         :provider-state provider-state
                                                         :http-response http-response
                                                         :provider-id provider-id})
                                         {:format-attempts all-attempts
                                          :format-retries-attempted attempt
                                          :format-retries-allowed effective-retries})
                                  ex))))))))

;; =============================================================================
;; ask-code!* / ask-code! — native tool-calling completion (no spec)
;; =============================================================================
;;
;; The non-structured sibling of `ask!*`: sends `:messages` verbatim and
;; advertises `:tools` (canonical defs). The model either calls a tool
;; (`:stop-reason :tool-calls`) or returns its final text answer
;; (`:stop-reason :end` — NO tool call = the turn is done, the maki /
;; Claude-Code model). No schema, no fence parsing, no lenient extraction —
;; the model's action arrives as a native tool call, not fenced code.

(def ^:private TOKEN_CAP_FINISH_REASONS
  "Finish reasons that name an exhausted output budget or context window."
  #{"length" "max_tokens" "model_context_window_exceeded"})

(defn- empty-reply-anomaly-type
  "Classify a BLANK reply (no tool calls AND no text) by its finish reason.
   Returns the anomaly `:type` to throw, or `nil` when the blank reply is a
   LEGITIMATE empty completion that should fall through and return normally.

   A clean stop (Anthropic `end_turn`/`stop_sequence`, OpenAI chat `stop`,
   OpenAI Responses `completed`) with empty text is NOT an error: extended
   thinking / reasoning models can return a turn whose only output is a
   reasoning item with no message text, and the API treats the turn as
   \"done\". Mature agent loops (pi, Codex, opencode) treat a no-tool-call turn
   as final, not an error.
     - `length` (OpenAI) / `max_tokens` (Anthropic) -> :max-tokens-exceeded
       (pre-fix only `length` matched, so an Anthropic cap was misread as a
        generic empty-content blip instead of a token-cap error)
     - `stop` / `end_turn` / `stop_sequence` / `completed` -> nil (legit empty
       completion; `completed` is the Responses API terminal status surfaced
       by `stream-finish-reason` via [:response :status] — pre-fix a
       reasoning-only Responses turn (e.g. gpt-5 via Codex) was misread as
       :empty-content and retried into a bogus \"Provider unavailable\";
       a truncated Responses stream never reaches here, it throws
       `:svar.llm/max-tokens-exceeded` or :svar.core/stream-incomplete earlier)
     - `refusal` (Anthropic Fable 5 / Opus 5 safety classifier) -> :refusal.
       A DOCUMENTED, non-transient outcome (HTTP 200 + `stop_reason: refusal`):
       replaying the SAME request to the SAME model \"usually earns another
       refusal\" (Anthropic), so it is deliberately NOT `:empty-content` and so
       NEVER resend-eligible. The recovery Anthropic recommends is a fallback
       MODEL — server-side (`fallbacks`/`server-side-fallback` beta) or client-
       side — not a same-model retry. The typed error carries `stop_details`
       (category + explanation) for the caller to surface honestly.
     - `model_context_window_exceeded` (Anthropic) -> :max-tokens-exceeded: the
       response filled the whole context window before `max_tokens`; same
       truncation family as a token cap, handled by the same bump path.
     - `pause_turn` (Anthropic server-tool sampling-loop pause) -> nil: a paused
       turn normally carries a `server_tool_use` block, so it never reaches this
       BLANK-reply classifier; a blank pause is treated as a legit stop, never a
       blind resend.
     - anything else (nil / mid-stream truncation)   -> :empty-content (retry),
       except when the reply billed output tokens (`output-tokens` > 0) and the
       reason is not `content_filter`. Some gateways lose the finish reason. A
       blank reply that used its output budget is then a token cap: an
       identical re-send stops at the same cap (Blockether/svar#2)."
  ([finish-reason] (empty-reply-anomaly-type finish-reason nil))
  ([finish-reason output-tokens]
   (let [fr (some-> finish-reason
                    str)]
     (cond (contains? TOKEN_CAP_FINISH_REASONS fr) :svar.llm/max-tokens-exceeded
           (= "refusal" fr) :svar.llm/refusal
           (contains? #{"stop" "end_turn" "stop_sequence" "completed" "pause_turn"} fr) nil
           (and (pos-int? output-tokens) (not= "content_filter" fr)) :svar.llm/max-tokens-exceeded
           :else :svar.llm/empty-content))))

(defn- output-cap-message
  "Message for a blank reply that `empty-reply-anomaly-type` typed as a token cap.
   `what` names the missing output. Without a token-cap finish reason, the billed
   output tokens show the cap, often a gateway default below the request budget."
  [finish-reason output-tokens what]
  (if (contains? TOKEN_CAP_FINISH_REASONS
                 (some-> finish-reason
                         str))
    (str "Stream truncated at max_tokens before any "
         what
         ". Raise `:extra-body {:max_tokens N}` or shorten input/reasoning.")
    (str "The model used "
         output-tokens
         " output tokens but returned no "
         what
         ", and the stream named no token cap. An output cap probably stopped it, often a"
         " gateway or provider default below the request budget. Raise that cap or shorten"
         " input/reasoning.")))

(defn- refusal-message
  "Human-facing message for an Anthropic safety refusal. Surfaces the
   classifier's own `explanation` VERBATIM (Anthropic: the text is not stable —
   display it, do not parse it) and names the `category`. Both fields may be
   null on an uncategorised refusal, so each is optional. `stop-details` keys
   are strings (parsed with `:key-fn identity`)."
  [stop-details]
  (let [category
        (get stop-details "category")

        explanation
        (get stop-details "explanation")]

    (str "The model declined this request"
         (when category (str " (category: " category ")"))
         "."
         (when explanation (str " " explanation))
         " Retrying the same request on the same model usually earns the same"
         " refusal; a different model (server-side or client-side fallback) is the"
         " documented recovery.")))

(defn- refusal-ex?
  "True when `e` carries svar's typed `:svar.llm/refusal`."
  [e]
  (= :svar.llm/refusal (:type (ex-data e))))

(def ^:private ^:const EMPTY_REPLY_RESEND_LIMIT
  "How many times a call that came back EMPTY (`:svar.llm/empty-content` — an
   HTTP-200 stream carrying no text and no tool call) is transparently re-sent
   to the SAME model before the typed error propagates to the caller. Empty
   reply = model-side emission stall on an ACCEPTED request: nothing durable
   was delivered, so re-sending the identical request is the safest retry
   there is, and observed stalls clear with time — not with a different
   request. Deliberately NOT a model or provider hop: routing stays exactly
   where the caller pinned it."
  3)

(def ^:private EMPTY_REPLY_RESEND_BASE_DELAY_MS
  "Base backoff for empty-reply re-sends; resend n sleeps `base * 2^(n-1)` ms
   -> 2s / 4s / 8s. Not `^:const`: tests set it to 0 with `with-redefs`."
  2000)

(defn- empty-reply-resend-delay-ms
  "Backoff (ms) before re-send `attempt` (1-based): 2s, 4s, 8s."
  ^long [^long attempt]
  (* (long EMPTY_REPLY_RESEND_BASE_DELAY_MS) (bit-shift-left 1 (dec attempt))))

(defn- sum-api-usage
  "Key-wise sum of api-usage maps (nil entries skipped). Numeric values add;
   non-numeric values keep the last non-nil one. Returns nil when every input
   is nil so callers can `cond->` on the result without fabricating keys."
  [usages]
  (let [ms (remove nil? usages)]
    (when (seq ms)
      (apply merge-with
        (fn [a b]
          (if (and (number? a) (number? b))
            (let [add +]
              (add a b))
            (or b a)))
        ms))))

(defn- empty-reply-resend-eligible?
  "True when `e` is an empty-reply error the resend ladder may re-send: typed
   `:svar.llm/empty-content` and not explicitly marked
   `:empty-reply-resend-eligible? false` (a clean-stop blank reply in `ask!*`
   sets that flag - a deliberate stop is a prompt-quality problem, not a
   transport stall)."
  [e]
  (let [data (ex-data e)]
    (and (= :svar.llm/empty-content (:type data))
         (not (false? (:empty-reply-resend-eligible? data))))))

(defn- annotate-empty-reply-ex
  "Rebuilds an empty-reply exception with the resend bookkeeping merged into
   ex-data: `:empty-reply-resends` (re-sends burned) and, when any attempts
   were discarded, `:empty-reply-resend-usage` (their summed api-usage)."
  [e resends burned-usage]
  (ex-info (ex-message e)
           (cond-> (assoc (ex-data e) :empty-reply-resends resends)
             burned-usage
             (assoc :empty-reply-resend-usage burned-usage))
           e))

(defn- call-with-empty-reply-resend
  "Runs `send!` (ONE full provider call), transparently re-sending the SAME
   request to the SAME model when it throws a resend-eligible
   `:svar.llm/empty-content` - up to `EMPTY_REPLY_RESEND_LIMIT` times with
   exponential backoff (`empty-reply-resend-delay-ms`). Honors the caller's
   `*cancel-fn*` between attempts and never swallows interrupts (an interrupt
   during backoff re-interrupts and throws the pending empty-reply error,
   annotated exactly like an exhaustion). Every other failure - including
   `:svar.llm/max-tokens-exceeded`, which only a LARGER budget can fix (see
   `call-with-output-budget-resend`), and clean-stop empties marked
   `:empty-reply-resend-eligible? false` - propagates immediately.

   Accounting: each discarded attempt's `:api-usage` (billed by the provider)
   is accumulated. A HEALED call returns `send!`'s value with
   `:empty-reply-resends` + `:empty-reply-resend-usage` assoc'ed (absent on a
   clean first try); an EXHAUSTED call throws with the same two keys in
   ex-data.

   `opts` may carry `:on-resend`, an observability hook fired before each
   re-send with {:model :provider-id :attempt :max-resends :delay-ms :error};
   hook exceptions are logged and swallowed."
  [{:keys [model provider-id on-resend]} send!]
  (let [cancel-fn
        *cancel-fn*

        cancelled?
        (fn []
          (boolean (and cancel-fn (try (cancel-fn) (catch Throwable _ false)))))]

    (loop [attempt
           0

           burned
           []]

      (let [burned-usage
            (sum-api-usage burned)

            outcome
            (try {:ok? true :value (send!)}
                 (catch clojure.lang.ExceptionInfo e
                   (if (and (empty-reply-resend-eligible? e)
                            (< attempt EMPTY_REPLY_RESEND_LIMIT)
                            (not (cancelled?)))
                     {:ok? false :error e}
                     (throw (if (= :svar.llm/empty-content (:type (ex-data e)))
                              (annotate-empty-reply-ex e attempt burned-usage)
                              e)))))]

        (if (:ok? outcome)
          (let [value (:value outcome)]
            (if (pos? attempt)
              (cond-> (assoc value :empty-reply-resends attempt)
                burned-usage
                (assoc :empty-reply-resend-usage burned-usage))
              value))
          (let [error
                (:error outcome)

                next-attempt
                (inc attempt)

                delay-ms
                (empty-reply-resend-delay-ms next-attempt)]

            (trove/log!
              {:level :warn
               :id ::empty-reply-resend
               :data (log-data {:model model
                                :provider-id provider-id
                                :attempt next-attempt
                                :max-resends EMPTY_REPLY_RESEND_LIMIT
                                :delay-ms delay-ms})
               :msg
               "empty reply (no text, no tool call) -> re-sending identical request to same model after backoff"})
            (when on-resend
              (try (on-resend {:model model
                               :provider-id provider-id
                               :attempt next-attempt
                               :max-resends EMPTY_REPLY_RESEND_LIMIT
                               :delay-ms delay-ms
                               :error error})
                   (catch Throwable t
                     (trove/log! {:level :debug
                                  :id ::empty-reply-resend-hook-failed
                                  :data (log-data {:model model :error (ex-message t)})
                                  :msg "empty-reply :on-resend hook threw; ignored"}))))
            (try (Thread/sleep (long delay-ms))
                 (catch InterruptedException _
                   (.interrupt (Thread/currentThread))
                   (throw (annotate-empty-reply-ex error attempt burned-usage))))
            (recur next-attempt (conj burned (:api-usage (ex-data error))))))))))

(def ^:private ^:const OUTPUT_BUDGET_RESEND_LIMIT
  "Larger-budget re-sends after the model exhausts its output budget. With a known
   output ceiling the one re-send asks for the whole ceiling; without one it doubles
   the budget. A second re-send would pay again for the same output, so the caller
   changes strategy and can use `:next-output-budget` from the failure."
  1)

(defn- output-budget-failure
  "The `:svar.llm/max-tokens-exceeded` throwable in `e`'s bounded cause chain, or
   nil. Transport wrappers keep the typed failure as a cause."
  [^Throwable e]
  (loop [t
         e

         n
         0]

    (cond (or (nil? t) (> n 8)) nil
          (= :svar.llm/max-tokens-exceeded (:type (ex-data t))) t
          :else (recur (.getCause ^Throwable t) (inc n)))))

(defn- output-budget-limit
  "Largest output budget a re-send may request: the model's output ceiling and the
   context window left after the failed request's input, whichever is smaller.
   Nil when neither is known."
  [output-ceiling context data]
  (let [input
        (get-in data [:api-usage :input-tokens])

        room
        (when (and context input) (- (long context) (long input)))]

    (some->> [output-ceiling room]
             (remove nil?)
             seq
             (apply min))))

(defn- output-budget-resend-budget
  "The output budget for re-sending the request that failed with `data`, bounded by
   `limit`. With a known output `ceiling`, ask for the whole `limit` at once, so a
   gateway default far below the model's limit needs one re-send (Blockether/vis#464).
   Without a ceiling, double the exhausted budget. A request without an output budget
   got the gateway or provider default, so the billed output tokens are the exhausted
   budget (Blockether/svar#2). Streamed answer text does not stop a re-send: the
   provider-retry event tells a streaming caller to discard it, and no partial tool
   call runs. Nil when a re-send cannot help: neither budget is known, the billed
   output stayed below the sent budget, or `limit` leaves no room above the
   exhausted budget."
  [data limit ceiling]
  (let [sent
        (:max-output-tokens data)

        used
        (get-in data [:api-usage :output-tokens])

        spent
        (max (long (if (pos-int? sent) sent 0)) (long (if (pos-int? used) used 0)))]

    (when (and (pos? spent)
               ;; Billed output below the sent budget: a lower cap outside the
               ;; request stopped the reply, so a larger budget cannot help.
               (not (and (pos-int? sent) (pos-int? used) (< (long used) (long sent)))))
      (let [doubled
            (* 2 spent)

            budget
            (cond (and ceiling limit) (long limit)
                  limit (min doubled (long limit))
                  :else doubled)]

        (when (> (long budget) spent) budget)))))

(defn- output-budget-evidence
  "Names the output tokens the reply used and the budget the request sent, so a
   reader can tell a gateway cap from the model's limit. Nil when the provider
   billed no output tokens."
  [data]
  (let [used
        (get-in data [:api-usage :output-tokens])

        sent
        (:max-output-tokens data)]

    (when (pos-int? used)
      (str " The reply stopped at "
           used
           " output tokens; the request sent "
           (if (pos-int? sent)
             (str "an output budget of " sent)
             "no output budget, so a provider or gateway default applied")
           "."))))

(defn- annotate-output-budget-ex
  "Rebuilds the typed output-budget failure `cause` at the call boundary with the
   re-send count, the output ceiling, the larger budget a next request can use and
   the discarded attempts' summed usage. The message names the output tokens used
   and the budget sent."
  [^Throwable e ^Throwable cause resends burned-usage output-ceiling next-budget]
  (ex-info (str (ex-message cause) (output-budget-evidence (ex-data cause)))
           (cond-> (assoc (ex-data cause) :output-budget-resends resends)
             output-ceiling
             (assoc :output-ceiling output-ceiling)

             next-budget
             (assoc :next-output-budget next-budget)

             burned-usage
             (assoc :output-budget-resend-usage burned-usage))
           e))

(defn- announce-output-budget-resend!
  "Logs one larger-budget re-send and announces it on the caller's raw `on-chunk`
   as a provider retry, so a streaming caller discards the reasoning and text it painted."
  [{:keys [model provider-id on-chunk]} attempt budget ^Throwable cause]
  (trove/log! {:level :warn
               :id ::output-budget-resend
               :data (log-data {:model model
                                :provider-id provider-id
                                :attempt attempt
                                :max-resends OUTPUT_BUDGET_RESEND_LIMIT
                                :max-output-tokens budget
                                :output-tokens (get-in (ex-data cause)
                                                       [:api-usage :output-tokens])})
               :msg "output budget exhausted -> re-sending with a larger budget"})
  (when on-chunk
    (try (on-chunk (cond-> {:event/type :llm.routing/provider-retry
                            :reason :output-budget-exhausted
                            :attempt attempt
                            :max-retries OUTPUT_BUDGET_RESEND_LIMIT
                            :delay-ms 0
                            :max-output-tokens budget
                            :error (ex-message cause)}
                     (some? provider-id)
                     (assoc :provider
                       (name provider-id) :from-provider
                       (name provider-id))

                     (some? model)
                     (assoc :model
                       (str model) :from-model
                       (str model))))
         (catch Throwable t
           (trove/log! {:level :debug
                        :id ::output-budget-resend-hook-failed
                        :data (log-data {:model model :error (ex-message t)})
                        :msg "output-budget re-send :on-chunk hook threw; ignored"})))))

(defn- call-with-output-budget-resend
  "Runs `send!` (fn of an output-budget override, nil on the first attempt) and,
   when it throws `:svar.llm/max-tokens-exceeded`, re-sends the SAME request to the
   SAME model with a larger output budget (see `output-budget-resend-budget`) - at
   most `OUTPUT_BUDGET_RESEND_LIMIT` times, bounded by the model's `:output-ceiling`
   and the remaining `:context` window. An unchanged replay would
   stop at the same cap, so every re-send raises it. A route that strips the
   budget control (`:output-budget-stripped?`, Codex) never re-sends. Honors
   `*cancel-fn*`.

   A HEALED call returns `send!`'s value with `:output-budget-resends` and
   `:output-budget-resend-usage` (the discarded attempts' summed api-usage). A
   failure throws the typed exception with `:output-budget-resends`,
   `:output-ceiling`, `:next-output-budget` (a larger budget that a next request
   can still use, when one exists) and `:output-budget-resend-usage` merged into
   ex-data."
  [{:keys [output-ceiling context output-budget-stripped?] :as opts} send!]
  (let [cancel-fn *cancel-fn*]
    (loop [attempt 0
           budget nil
           burned []]

      (let [outcome (try {:value (send! budget)}
                         (catch Exception e
                           (if-let [cause (output-budget-failure e)]
                             {:error e :cause cause}
                             (throw e))))
            burned-usage (sum-api-usage burned)]

        (if-let [cause (:cause outcome)]
          (let [data (ex-data cause)
                larger (when-not output-budget-stripped?
                         (output-budget-resend-budget
                           data
                           (output-budget-limit output-ceiling context data)
                           output-ceiling))
                next-budget (when (and (< attempt OUTPUT_BUDGET_RESEND_LIMIT)
                                       (not (caller-cancel-requested? cancel-fn)))
                              larger)]

            (when-not next-budget
              (throw (annotate-output-budget-ex (:error outcome)
                                                cause
                                                attempt
                                                burned-usage
                                                output-ceiling
                                                larger)))
            (announce-output-budget-resend! opts (inc attempt) next-budget cause)
            (recur (inc attempt) next-budget (conj burned (:api-usage data))))
          (cond-> (:value outcome)
            (pos? attempt)
            (assoc :output-budget-resends attempt)

            burned-usage
            (assoc :output-budget-resend-usage burned-usage)))))))

(defn- prompt-cache-warm-output-budget
  "Returns the smallest output budget that `api-style` accepts. The Responses
   API rejects `max_output_tokens` below 16."
  [api-style]
  (if (= :openai-compatible-responses api-style) 16 1))

(defn- anthropic-response-model
  "The last model that served an Anthropic reply, including a mid-output handoff."
  [assistant-message api-usage http-response provider-state]
  (or (some->> (:content assistant-message)
               (filter fallback-block?)
               last
               :to
               (#(get % "model")))
      (some #(when (= "fallback_message" (get % "type")) (get % "model"))
            (reverse (get-in api-usage [:raw "iterations"])))
      (get-in http-response [:parsed "model"])
      (:model provider-state)))

(defn ask-code!*
  "Low-level native-tool-calling completion — no routing. Prefer `ask-code!`
   which routes + falls back into this.

   opts:
     :messages    - REQUIRED. Canonical messages; may carry prior `tool_use`
                    (assistant) + `tool_result` (user) content blocks.
     :tools       - Canonical defs `[{:name :description :schema}]`
                     (`:schema` is a JSON-Schema map for the tool input;
                     any `strict` field is always removed).
     :tool-choice - Optional. :auto (default) | :required | :none | {:name \"x\"}
                    | \"x\" (force a specific tool).
     plus the usual :model/:timeout-ms/:extra-body/:on-chunk keys resolved
     through `resolve-opts`.

   Returns:
     {:stop-reason :tool-calls | :end      ; :end (no tool call) IS the answer
      :tool-calls  [{:id :name :input}]    ; [] when :end
      :content     <text or nil>
      :reasoning :assistant-message :provider-state :api-usage
      :prompt-cache-context :tokens :cost :duration-ms :http-response}

   `:assistant-message` MUST be appended to `:messages` on the next call so the
   tool_use blocks round-trip; append matching `tool_result` user blocks too."
  [router opts0]
  (let [[messages opts1]
        (apply-llm-opts (:messages opts0) opts0)

        opts
        (assoc opts1 :messages messages)

        {:keys [on-chunk tools tool-choice]}
        opts

        {:keys [model api-key base-url api-style timeout-ms ttft-timeout-ms first-byte-timeout-ms
                idle-timeout-ms semantic-timeout-ms output-reserve check-context? network pricing
                context-limits responses-path llm-headers]}
        (resolve-opts router opts)

        provider-id
        (:provider-id opts)

        warm?
        (:svar/prompt-cache-warm? opts)

        cache-context
        (prompt-cache-context-for-opts (assoc opts
                                         :model model
                                         :api-key api-key
                                         :base-url base-url
                                         :api-style api-style
                                         :responses-path responses-path
                                         :llm-headers llm-headers
                                         :tools tools
                                         :tool-choice tool-choice))

        chat-url
        (make-chat-url base-url api-style)

        in-msgs
        (vec messages)

        caller-extra-body
        (or (router/keyword-body (:extra-body opts)) {})

        ;; Tools must be shaped before counting, just as they are before transport.
        extra-body
        (cond-> caller-extra-body
          (seq tools)
          (assoc :svar/tools (vec tools))

          tool-choice
          (assoc :svar/tool-choice tool-choice))

        preflight-accounting
        (when check-context?
          (responses-accounting in-msgs
                                model
                                (assoc opts
                                  :api-style api-style
                                  :base-url base-url
                                  :extra-body extra-body)))

        check-opts
        (cond-> {:context-limits context-limits
                 :input-limit (:input-limit opts)
                 :tokenizer (:tokenizer opts)
                 :message-token-counter (:message-token-counter opts)
                 :input-tokens (preflight-input-tokens model
                                                       in-msgs
                                                       (assoc opts :extra-body extra-body)
                                                       preflight-accounting)
                 :exact-count-fn (anthropic-exact-count-fn in-msgs
                                                           model
                                                           {:api-style api-style
                                                            :api-key api-key
                                                            :base-url base-url
                                                            :provider-id provider-id
                                                            :llm-headers llm-headers})}
          output-reserve
          (assoc :output-reserve output-reserve))

        context-check
        (when check-context?
          (let [check (router/check-context-limit model in-msgs check-opts)]
            (when-not (:ok? check)
              (anomaly/incorrect! (:error check)
                                  (cond-> {:type :svar.core/context-overflow
                                           :model model
                                           :input-tokens (:input-tokens check)
                                           :max-input-tokens (:max-input-tokens check)
                                           :overflow (:overflow check)
                                           :utilization (:utilization check)
                                           :suggestion
                                           (str "Reduce task content by ~"
                                                (int (* (double (:overflow check)) 0.75))
                                                " words, " "or use a larger context model.")}
                                    preflight-accounting
                                    (assoc :request-accounting preflight-accounting))))
            check))

        streaming-on-chunk
        (when on-chunk
          (fn [{:keys [content reasoning tool-input tool-call-preview provider-state api-usage
                       thinking-alive?]}]
            (let [tokens
                  (api-usage->tokens api-usage)

                  cost
                  (when api-usage
                    (router/estimate-cost model
                                          (or (:input-tokens api-usage) 0)
                                          (or (:output-tokens api-usage) 0)
                                          pricing
                                          {:api-usage api-usage :api-style api-style}))]

              ;; Native tool calling: the model's work arrives as
              ;; the tool call's arguments (`:tool-input`), often
              ;; with NO text content at all — fire on that too so
              ;; callers can render the call being written live.
              ;; Hidden thinking sends no text for minutes: forward its
              ;; keepalive, so callers can see that the model still works.
              (when (or (not (str/blank? (or reasoning "")))
                        (not (str/blank? (or content "")))
                        (not (str/blank? (or tool-input "")))
                        (some? tool-call-preview)
                        thinking-alive?)
                (on-chunk (cond-> {:content content
                                   :reasoning reasoning
                                   :tool-input tool-input
                                   :tool-call-preview tool-call-preview
                                   :provider-state provider-state
                                   :tokens tokens
                                   :cost (when cost
                                           (select-keys cost
                                                        [:input-cost :output-cost :total-cost]))
                                   :done? false}
                            thinking-alive?
                            (assoc :thinking-alive? true)))))))

        retry-opts
        (cond-> (merge network
                       {:timeout-ms timeout-ms
                        :api-style api-style
                        :ttft-timeout-ms ttft-timeout-ms
                        :first-byte-timeout-ms first-byte-timeout-ms
                        :idle-timeout-ms idle-timeout-ms
                        :semantic-timeout-ms semantic-timeout-ms})
          provider-id
          (assoc :provider-id provider-id)

          (some? (:stateless-items? opts))
          (assoc :stateless-items? (:stateless-items? opts))

          ;; A routed call owns ONE retry phase: the router's. Without this key the
          ;; low-level ladder retried a 429 before the router saw it, so `:fail-fast?`
          ;; never applied and the two ladders multiplied the requests.
          (:router-handles-transients? opts)
          (assoc :router-handles-transients? true)

          ;; The low-level HTTP ladder heals inside ONE call; route its
          ;; retries to the caller's RAW `on-chunk` (the same seam the
          ;; router emits routing events on) so a provider overload is
          ;; visible progress instead of a frozen bubble.
          on-chunk
          (assoc :on-retry
            on-chunk :model
            model)

          streaming-on-chunk
          (assoc :on-chunk streaming-on-chunk)

          (seq extra-body)
          (assoc :extra-body extra-body)

          responses-path
          (assoc :responses-path responses-path)

          llm-headers
          (assoc :llm-headers llm-headers)

          warm?
          (assoc :max-retries 0))

        ;; `output-budget` (nil on the first attempt) replaces the request's output
        ;; budget on a larger-budget re-send; each wire maps `:max_tokens` to its field.
        send-once!
        (fn [output-budget]
          (let [attempt-extra-body
                (cond-> extra-body
                  output-budget
                  (-> (dissoc :max_output_tokens)
                      (assoc :max_tokens output-budget)))

                [{:keys [content reasoning provider-state assistant-message tool-calls api-usage
                         http-response stream-finalization]
                  :as response} duration-ms]
                (util/with-elapsed (chat-completion in-msgs
                                                    model
                                                    api-key
                                                    chat-url
                                                    (cond-> retry-opts
                                                      output-budget
                                                      (assoc :extra-body attempt-extra-body))))

                stream-finalization
                (or stream-finalization (:stream-finalization http-response))]

            (trove/log! {:level :debug
                         :data (log-data {:model model
                                          :duration-ms duration-ms
                                          :input-tokens (:input-tokens api-usage)
                                          :output-tokens (:output-tokens api-usage)
                                          :tool-call-count (count tool-calls)
                                          :content-length (when content (count content))})
                         :msg "chat! HTTP response received"})
            ;; Empty ONLY when neither tool calls NOR text. A tool-call-only reply with
            ;; blank content is normal and terminates as :tool-calls. A blank reply with a
            ;; CLEAN stop reason is a legitimate empty completion (see
            ;; `empty-reply-anomaly-type`) and falls through to return normally; only a
            ;; token cap or a truncated/unknown finish reason is thrown. A blank reply
            ;; that billed output tokens without a known finish reason is a token cap
            ;; (Blockether/svar#2): the larger-budget ladder handles it, never an
            ;; identical re-send. The `:svar.llm/empty-content` throw is caught by
            ;; `call-with-empty-reply-resend` below and re-sent bounded times before
            ;; it ever reaches the caller.
            ;; A prompt-cache warm caps its output at a few tokens, so it skips this check.
            (when (or (= "refusal" (:finish-reason stream-finalization))
                      (and (not warm?) (empty? tool-calls) (str/blank? content)))
              (when-let [anomaly-type (empty-reply-anomaly-type (some-> stream-finalization
                                                                        :finish-reason
                                                                        str)
                                                                (:output-tokens api-usage))]
                (let [stop-details (:stop-details stream-finalization)
                      refusal? (= :svar.llm/refusal anomaly-type)
                      base-envelope (envelope-data {:model model
                                                    :api-style api-style
                                                    :chat-url chat-url
                                                    :duration-ms duration-ms
                                                    :api-usage api-usage
                                                    :reasoning reasoning
                                                    :content content
                                                    :provider-state provider-state
                                                    :assistant-message assistant-message
                                                    :http-response http-response
                                                    :stream-finalization stream-finalization
                                                    :provider-id provider-id})]

                  (throw (ex-info (cond (= :svar.llm/max-tokens-exceeded anomaly-type)
                                        (output-cap-message (:finish-reason stream-finalization)
                                                            (:output-tokens api-usage)
                                                            "content or tool call")
                                        refusal? (refusal-message stop-details)
                                        :else "The model produced neither text nor a tool call.")
                                  ;; Hoist stop_details to top-level ex-data so callers
                                  ;; read category/explanation without digging into
                                  ;; `:stream-finalization`.
                                  (cond-> (assoc base-envelope :type anomaly-type)
                                    (= :svar.llm/max-tokens-exceeded anomaly-type)
                                    (assoc :max-output-tokens
                                      (or (:max_tokens attempt-extra-body)
                                          (:max_output_tokens attempt-extra-body)))

                                    stop-details
                                    (assoc :stop-details stop-details)))))))
            (assoc response
              :duration-ms duration-ms
              :stream-finalization stream-finalization)))

        {:keys [content reasoning provider-state assistant-message tool-calls api-usage
                http-response rate-limits stream-finalization duration-ms empty-reply-resends
                empty-reply-resend-usage output-budget-resends output-budget-resend-usage
                request-accounting]}
        (if warm?
          ;; A warm is one capped attempt: it never re-sends.
          (send-once! (prompt-cache-warm-output-budget api-style))
          (call-with-output-budget-resend
            {:model model
             :provider-id provider-id
             :on-chunk on-chunk
             :output-ceiling (:output-ceiling opts)
             :context (:context opts)
             :output-budget-stripped? (codex-responses-path? responses-path)}
            (fn [output-budget]
              (call-with-empty-reply-resend
                {:model model :provider-id provider-id :on-resend (:on-empty-reply-resend opts)}
                #(send-once! output-budget)))))]

    (let [tool-calls
          (vec (or tool-calls []))

          response-model
          (when (= :anthropic api-style)
            (anthropic-response-model assistant-message api-usage http-response provider-state))

          cost-model
          (or response-model model)

          served-pricing
          (if (and provider-id (not= model cost-model))
            (assoc pricing cost-model (router/provider-model-pricing provider-id cost-model))
            pricing)

          token-stats
          (router/count-and-estimate cost-model
                                     in-msgs
                                     (or content "")
                                     {:pricing served-pricing
                                      :api-usage api-usage
                                      :api-style api-style
                                      :input-tokens (or (:input-tokens request-accounting)
                                                        (:input-tokens context-check))})

          ;; Burned empty-reply and output-budget re-sends are billed by the provider -
          ;; cost is recomputed over the SUMMED usage so :cost stays honest, while
          ;; :tokens / :api-usage stay last-attempt (context-accurate).
          cost-stats
          (if (or empty-reply-resend-usage output-budget-resend-usage)
            (router/count-and-estimate cost-model
                                       in-msgs
                                       (or content "")
                                       {:pricing served-pricing
                                        :api-usage (sum-api-usage [api-usage
                                                                   empty-reply-resend-usage
                                                                   output-budget-resend-usage])
                                        :api-style api-style})
            token-stats)

          tokens
          (token-stats->tokens token-stats)

          cost
          (select-keys (:cost cost-stats) [:input-cost :output-cost :total-cost])

          stop-reason
          (if (seq tool-calls) :tool-calls :end)

          rate-limit
          (ratelimit/parse api-style (:headers http-response))]

      (log-cache-outcome! {:api-style api-style
                           :model model
                           :provider-id provider-id
                           :cache-key (get-in opts [:extra-body :prompt_cache_key])
                           :api-usage api-usage
                           :duration-ms duration-ms})
      (when on-chunk
        (on-chunk (cond-> {:content content
                           :reasoning reasoning
                           :tool-calls tool-calls
                           :stop-reason stop-reason
                           :provider-state provider-state
                           :tokens tokens
                           :cost cost
                           :done? true}
                    request-accounting
                    (assoc :request-accounting request-accounting))))
      (cond-> {:stop-reason stop-reason
               :tool-calls tool-calls
               :content content
               :tokens tokens
               :cost cost
               :duration-ms duration-ms
               :prompt-cache-context cache-context}
        response-model
        (assoc :response-model response-model)

        request-accounting
        (assoc :request-accounting request-accounting)

        reasoning
        (assoc :reasoning reasoning)

        provider-state
        (assoc :provider-state provider-state)

        assistant-message
        (assoc :assistant-message assistant-message)

        api-usage
        (assoc :api-usage api-usage)

        http-response
        (assoc :http-response http-response)

        rate-limit
        (assoc :rate-limit rate-limit)

        rate-limits
        (assoc :rate-limits rate-limits)

        stream-finalization
        (assoc :stream-finalization stream-finalization)

        empty-reply-resends
        (assoc :empty-reply-resends empty-reply-resends)

        empty-reply-resend-usage
        (assoc :empty-reply-resend-usage empty-reply-resend-usage)

        output-budget-resends
        (assoc :output-budget-resends output-budget-resends)

        output-budget-resend-usage
        (assoc :output-budget-resend-usage output-budget-resend-usage)))))

(defn- server-refusal-recovery
  "`{:from :to :category :server-side? true}` when Anthropic's server-side fallback
   served `result`, else nil. A `fallback` content block marks a handoff in this
   reply. A `fallback_message` usage entry without that block marks a turn that
   sticky routing sent straight to the fallback model; it names no category."
  [result]
  (let [blocks
        (filter fallback-block? (get-in result [:assistant-message :content]))

        served
        (some #(when (= "fallback_message" (get % "type")) %)
              (get-in result [:api-usage :raw "iterations"]))]

    (cond (seq blocks) {:from (get-in (first blocks) [:from "model"])
                        :to (get-in (last blocks) [:to "model"])
                        :category (get-in (last blocks) [:trigger "category"])
                        :server-side? true}
          served {:from (:routed/model result)
                  :to (or (get served "model") (:response-model result))
                  :category nil
                  :server-side? true}
          :else nil)))

(defn ask-code!
  "Native tool-calling completion. Routed sibling of `ask!` (which is for
   structured `:spec` output). The model takes ACTION by calling a tool; when
   it calls no tool, its text IS the final answer (`:stop-reason :end` — the
   maki / Claude-Code model). No fences, no lenient extraction.

   Params: same routing/network/streaming opts as `ask!`, minus the spec-only
   keys (`:spec`, `:format-retries`, `:format-retry-on`, `:json-object-mode?`).
   Adds:
     :tools       - Canonical tool defs `[{:name :description :schema}]`, where
                     `:schema` is a JSON-Schema map for the tool input. Shaped
                     per wire (anthropic `tools`/`input_schema`; OpenAI chat
                     `function`/`parameters`; responses flat `function`). Svar
                     does not support strict-tool sampling and always removes
                     the `strict` field before sending.
     :tool-choice - :auto (default) | :required | :none | {:name \"x\"} |
                    \"x\" (force a specific tool).

   Returns:
   {:stop-reason :tool-calls | :end   ; :end (no tool call) IS the answer
    :tool-calls  [{:id <str> :name <str> :input <map>} ...]  ; [] when :end
    :content     <final/answer text, or nil on a tool-call-only turn>
    :reasoning   <provider reasoning channel, when present>
    :assistant-message svar's canonical assistant turn — `{:role \"assistant\"
                       :content [...]}` carrying any `tool_use` blocks (and
                       preserved `{:type \"thinking\"}` blocks). MUST be
                       appended to `:messages` on the next call so the tool
                       calls round-trip; append matching `tool_result` user
                       blocks for each call's result.
    :provider-state <opaque provider continuation state, when present>
    :tokens      {:input :output :reasoning :cached :total}
    :cost        {:input-cost :output-cost :total-cost}
    :duration-ms <ms>
    :rate-limit  {:resets-at-ms <epoch-ms> :remaining N :limit N :windows {...}}
                 ; provider quota-reset clock, when the response carried
                 ; rate-limit headers (see internal.ratelimit)
    :stream-finalization {...} ; streaming calls only
    :http-response {:status :streaming? :stream-finalization ...}}

   Throws ex-info on transport-level failure, and `:svar.llm/empty-content`
   when the provider returns neither text nor a tool call. An empty reply is
   first transparently re-sent to the SAME model a bounded number of times
   with exponential backoff (2s/4s/8s) before it propagates; the terminal
   ex-data then carries `:empty-reply-resends` with the re-send count and
   `:empty-reply-resend-usage` with the summed api-usage of the discarded
   attempts. A HEALED call surfaces the same two keys on the result map, and
   its `:cost` includes the usage billed for the discarded attempts. Pass
   `:on-empty-reply-resend` (fn of 1 arg) to observe each re-send live:
   {:model :provider-id :attempt :max-resends :delay-ms :error}.

   OUTPUT BUDGET: every wire reports an exhausted output budget as
   `:svar.llm/max-tokens-exceeded` (Chat `length`, Anthropic `max_tokens`,
   Responses `max_output_tokens`). When that happens, the SAME request is re-sent
   once with a larger budget: the model's output ceiling when known, else double
   the exhausted budget, bounded by the remaining context window. `:on-chunk` first
   receives `{:event/type :llm.routing/provider-retry :reason :output-budget-exhausted
   :max-output-tokens N}`, so discard the reasoning and text already streamed. A
   HEALED call carries `:output-budget-resends` and `:output-budget-resend-usage`,
   and its `:cost` includes the discarded attempt. The terminal message names the
   output tokens used and the budget sent. Its ex-data carries `:max-output-tokens`
   (nil when the endpoint ignores the control), `:output-ceiling` when known,
   `:next-output-budget` when a next request can still ask for more,
   `:output-budget-resends` and `:api-usage`.

   SELF-HEALING TOOL SCHEMAS: `strict` is always removed before the first
   request. When a provider rejects another advisory tool field that can be
   dropped, the call is re-sent ONCE without it and the model is remembered so
   later calls send the sanitized shape first. A gateway-generated `strict`
   error cannot be healed by repeating an already strict-free request; it
   propagates with `:tool-schema-field-source :gateway` next to
   `:tool-name`/`:tool-schema-field`."
  [router opts]
  ;; Bind the caller's cancellation hook for the whole routed call so every
  ;; provider-fallback attempt (and its backoff sleeps) honours it. See
  ;; `*cancel-fn*`. `or` preserves an outer binding when opts omits it.
  (binding [*cancel-fn* (or (:cancel-fn opts) *cancel-fn*)]
    (let
      [run (fn [opts]
             (let [resolved (router/resolve-routing router (routing-opts-with-reasoning opts))]
               (router/with-provider-fallback
                 router
                 (:prefs resolved)
                 (fn [provider model-map]
                   (ask-code!* router (inject-routed-params opts provider model-map))))))
       ;; ONE routed attempt on `opts`, with the gateway-tool-field self-heal
       ;; (drop a gateway-grafted field and re-send once) folded in. The
       ;; refusal-fallback loop below drives this per model, so the quirk
       ;; check runs fresh for whichever model is being tried.
       run-healed
       (fn [opts]
         (let [opts (apply-known-tool-quirk opts)
               quirk (tool-quirk-key opts)]

           (try
             (run opts)
             (catch Exception e
               (let [enriched (enrich-tool-schema-rejection e (:tools opts))
                     field (:tool-schema-field (ex-data enriched))
                     healable (contains? gateway-injected-tool-fields field)
                     tools (when healable (sanitize-tools-for-gateway (:tools opts)))]

                 (cond
                   ;; The upstream model rejects a field the gateway forwarded FROM our
                   ;; tools — drop it and re-send once instead of failing the turn.
                   tools
                   (do
                     (trove/log!
                       {:level :warn
                        :id ::gateway-tool-field-sanitized
                        :data {:model (:model opts)
                               :tool-name (:tool-name (ex-data enriched))
                               :tool-schema-field field}
                        :msg
                        "provider rejected a gateway-forwarded tool field — re-sent with it stripped"})
                     (swap! gateway-tool-field-quirks conj quirk)
                     (run (assoc opts :tools tools)))
                   ;; Same field, but our tools never carried it: the gateway invented
                   ;; it, so only a gateway/model change can fix this. Say so.
                   healable (throw (ex-info (ex-message enriched)
                                            (assoc (ex-data enriched)
                                              :tool-schema-field-source :gateway)
                                            enriched))
                   :else (throw enriched)))))))]

      ;; AUTOMATIC REFUSAL FALLBACK (client-side). Anthropic's Fable 5 / Opus 5
      ;; safety classifier can DECLINE a request (`stop_reason: refusal`, typed
      ;; `:svar.llm/refusal`). A same-model retry earns the same refusal, so the
      ;; documented recovery is a DIFFERENT model. `:refusal-fallbacks` is an
      ;; ordered list of model names to try in turn; the FIRST that answers wins
      ;; and its result is annotated `:refusal-recovered {:from :to :category
      ;; :explanation}` so the caller can say which model actually answered.
      ;; Exhausting the list re-throws the LAST refusal, enriched with
      ;; `:refusal-fallbacks-tried`. Absent/empty list = today's behaviour: the
      ;; refusal propagates immediately. This is the CLIENT-side sibling of
      ;; Anthropic's server-side fallback (the `fallbacks` body field +
      ;; `server-side-fallback` beta header, wired in `request-headers`); use
      ;; whichever the provider path supports.
      (let [on-fallback (:on-refusal-fallback opts)
            fallbacks (vec (:refusal-fallbacks opts))
            base-opts (dissoc opts :refusal-fallbacks :on-refusal-fallback)]

        (loop [opts base-opts
               remaining fallbacks
               tried []]

          (let [outcome (try {:ok (run-healed opts)}
                             (catch clojure.lang.ExceptionInfo e
                               (if (and (refusal-ex? e) (seq remaining))
                                 {:refusal e}
                                 (throw (cond-> e
                                          (and (refusal-ex? e) (seq tried))
                                          (as-> e (ex-info (ex-message e)
                                                           (assoc (ex-data e)
                                                             :refusal-fallbacks-tried tried)
                                                           e)))))))]
            (if-let [result (:ok outcome)]
              (cond-> result
                (seq tried)
                (assoc :refusal-recovered
                  {:from (:model (first tried))
                   :to (get-in opts [:routing :model])
                   :fallbacks-tried tried})

                (and (empty? tried) (server-refusal-recovery result))
                (assoc :refusal-recovered (server-refusal-recovery result)))
              (let [e (:refusal outcome)
                    details (:stop-details (ex-data e))
                    ;; the model that actually refused, straight from the typed
                    ;; error's envelope — not opts, which only carries a routing
                    ;; PREFERENCE the router may resolve differently.
                    from-model (:model (ex-data e))
                    next-model (first remaining)]

                (trove/log! {:level :warn
                             :id ::refusal-fallback
                             :data (log-data {:from-model from-model
                                              :to-model next-model
                                              :category (get details "category")})
                             :msg "model refused — switching to fallback model"})
                (when on-fallback
                  (try (on-fallback {:from-model from-model
                                     :to-model next-model
                                     :category (get details "category")
                                     :explanation (get details "explanation")
                                     :attempt (inc (count tried))})
                       (catch Throwable t
                         (trove/log! {:level :debug
                                      :id ::refusal-fallback-hook-failed
                                      :data (log-data {:error (ex-message t)})
                                      :msg ":on-refusal-fallback hook threw; ignored"}))))
                ;; Switch the ROUTED model via `:routing {:model …}` (the pref
                ;; `resolve-routing` reads and turns into `:force-model`), NOT
                ;; top-level `:model` (which routing ignores). Also drop any
                ;; server-side `:fallbacks` so the two fallback mechanisms never
                ;; stack on the retry.
                (recur (-> opts
                           (assoc :routing (assoc (or (:routing opts) {}) :model next-model))
                           (dissoc :server-fallbacks)
                           (update :extra-body dissoc :fallbacks))
                       (vec (rest remaining))
                       (conj tried {:model from-model :category (get details "category")}))))))))))

(defn- budget-thinking?
  "True when `extra-body` asks Anthropic for thinking with a token budget. That
   API then needs `max_tokens` above `budget_tokens`."
  [extra-body]
  (let [thinking
        (:thinking (router/keyword-body extra-body))

        field
        (fn [k]
          (when (map? thinking) (or (get thinking k) (get thinking (name k)))))]

    (boolean (and (= "enabled"
                     (some-> (field :type)
                             name))
                  (some? (field :budget_tokens))))))

(defn warm-prompt-cache!
  "Re-sends a routed `ask-code!` request with a minimal output budget, to keep
   its provider prompt cache warm. Pass the opts of the last real request, so
   that the prefix and the cache breakpoints match.

   Differences from `ask-code!`:
     - One attempt on the candidate that routing tries first, through
       `router/with-pinned-provider`: no fallback, retry or re-send.
     - The output budget is the smallest one that the wire accepts.
     - No `:on-chunk` streaming and no context preflight.

   Throws `:svar.llm/prompt-cache-warm-unsupported` when the routed request
   uses Anthropic budget thinking, because that API needs `max_tokens` above
   `budget_tokens`. Returns the `ask-code!*` result; read `:api-usage`, `:cost`
   and `:duration-ms`."
  [router opts]
  (binding [*cancel-fn* (or (:cancel-fn opts) *cancel-fn*)]
    (let [opts (apply-known-tool-quirk opts)
          resolved (router/resolve-routing router (routing-opts-with-reasoning opts))]

      (router/with-pinned-provider
        router
        (:prefs resolved)
        (fn [provider model-map]
          (let [routed (inject-routed-params opts provider model-map)]
            (when (budget-thinking? (:extra-body routed))
              (throw (ex-info "Prompt-cache warm does not support Anthropic budget thinking."
                              {:type :svar.llm/prompt-cache-warm-unsupported
                               :reason :budget-thinking
                               :provider-id (:id provider)
                               :model (:name model-map)})))
            (ask-code!* router
                        (-> routed
                            (dissoc :on-chunk :on-empty-reply-resend :check-context?)
                            (update :extra-body dissoc :thread)
                            (assoc :svar/prompt-cache-warm? true)))))))))

;; =============================================================================
;; Explicit stateful sessions
;; =============================================================================

(defn- tool-result-message?
  "True for one canonical user message containing only tool results."
  [{:keys [role content]}]
  (let [blocks (normalize-content content)]
    (and (= "user"
            (some-> role
                    name))
         (seq blocks)
         (every? #(= "tool_result" (:type %)) blocks))))

(defn- tool-follow-up-input?
  "True when every new canonical message continues the current tool turn."
  [messages]
  (and (seq messages) (every? tool-result-message? messages)))

(defn- session-turn
  [input]
  (cond (string? input) {:messages [(user input)] :opts {} :replace-history? false}
        (and (map? input) (:role input)) {:messages [input] :opts {} :replace-history? false}
        (sequential? input) {:messages (vec input) :opts {} :replace-history? false}
        (and (map? input) (contains? input :conversation))
        (do (when (some #(contains? input %) [:history :input :messages])
              (throw
                (ex-info
                  "A session turn cannot combine :conversation with :history, :input or :messages."
                  {:type :svar.session/invalid-input})))
            (when-not (sequential? (:conversation input))
              (throw (ex-info "A session :conversation must be a sequence of canonical messages."
                              {:type :svar.session/invalid-input})))
            {:conversation (vec (:conversation input)) :opts (dissoc input :conversation)})
        (map? input)
        (let [replace-history?
              (contains? input :history)

              _
              (when (and replace-history? (or (contains? input :input) (contains? input :messages)))
                (throw (ex-info "A session turn cannot combine :history with :input or :messages."
                                {:type :svar.session/invalid-input})))

              turn-input
              (if replace-history? (:history input) (or (:input input) (:messages input)))]

          (when (nil? turn-input)
            (throw (ex-info "A session turn requires :input, :messages, :history, or :conversation."
                            {:type :svar.session/invalid-input})))
          {:messages (cond (string? turn-input) [(user turn-input)]
                           (and (map? turn-input) (:role turn-input)) [turn-input]
                           (sequential? turn-input) (vec turn-input)
                           :else (throw (ex-info "Session input must be text or canonical messages."
                                                 {:type :svar.session/invalid-input})))
           :opts (dissoc input :input :messages :history)
           :replace-history? replace-history?})
        :else (throw (ex-info "Session input must be text, a canonical message, or turn options."
                              {:type :svar.session/invalid-input}))))

(defn- sync-session-turn
  "Resolve a `:conversation` turn against the canonical `history`. When `history` is
   a prefix of the conversation, only the unsent suffix goes out. Otherwise, for
   example after compaction rewrote earlier messages, the conversation replaces the
   history and starts a fresh logical chain on the same socket."
  [turn history]
  (if-let [conversation (:conversation turn)]
    (let [history (vec history)
          n (count history)
          prefix? (and (<= n (count conversation)) (= history (subvec conversation 0 n)))]

      (-> (dissoc turn :conversation)
          (assoc :messages (if prefix? (subvec conversation n) conversation)
                 :replace-history? (not prefix?))))
    turn))

(defn- messages->responses-input
  "The input entries a session sends for the last `n` of `messages`. `explicit-cache?` is the
   endpoint's own answer, never a guess from the model name: a delta must carry
   exactly what the full request body for that same turn would have carried. The roles
   come from the whole history, so the delta keeps the `instructions` split of that body."
  [messages n model explicit-cache?]
  (let [messages
        (-> (vec (take-last n (responses-message-roles messages model)))
            (sanitize-replayed-messages model true))

        explicit-cache?
        (and explicit-cache? (gpt-5-6-or-later? model))]

    (->> messages
         (remove #(= "system" (:role %)))
         (mapcat #(responses-message-input-entries % explicit-cache?))
         vec)))

(defn- session-backend
  [provider model-map]
  (let [api-style (or (:api-style model-map) (:api-style provider))]
    (cond (and (= :openai-codex (:id provider)) (= :openai-compatible-responses api-style))
          :responses-websocket
          (and (= :anthropic api-style)
               (= :anthropic (:id provider))
               (not (anthropic-oauth-token? (:api-key provider))))
          :anthropic-message-threads)))

(defn session-capability
  "Return session support for the effective route. Supported routes auto-open by default.
   Set extra-body.thread to nil to disable Anthropic auto-open. Threads are not ZDR eligible."
  [router opts]
  (let [resolved
        (router/resolve-routing router (routing-opts-with-reasoning opts))

        [provider model-map]
        (router/select-provider router (:prefs resolved))

        backend
        (session-backend provider model-map)]

    (when backend
      {:provider-id (:id provider)
       :model (:name model-map)
       :backend backend
       :auto-open? (or (= :responses-websocket backend)
                       (= "create"
                          (:type (get-in (inject-routed-params opts provider model-map)
                                         [:extra-body :thread]
                                         {:type "create"}))))})))

(defn- session-call-route
  [router base-opts turn-opts provider-id backend]
  (let [turn-routing
        (:routing turn-opts)

        requested-provider
        (:provider turn-routing)]

    (when (and requested-provider (not= provider-id requested-provider))
      (throw (ex-info "An explicit session cannot switch providers."
                      {:type :svar.session/provider-switch
                       :provider provider-id
                       :requested-provider requested-provider})))
    (let [routing
          (assoc (merge (:routing base-opts) turn-routing) :provider provider-id)

          ;; Turn headers add to the session headers, so a turn cannot drop the
          ;; `session-id` cache-affinity header that `open-session` set.
          call-opts
          (cond-> (-> base-opts
                      (merge turn-opts)
                      (assoc :routing routing))
            (or (:llm-headers base-opts) (:llm-headers turn-opts))
            (assoc :llm-headers (merge (:llm-headers base-opts) (:llm-headers turn-opts))))

          resolved
          (router/resolve-routing router (routing-opts-with-reasoning call-opts))

          [provider model-map]
          (or (router/select-provider router (:prefs resolved))
              (throw (ex-info "No provider is available for this session turn."
                              {:type :svar.session/no-provider :provider provider-id})))

          selected-provider
          (:id provider)

          api-style
          (or (:api-style model-map) (:api-style provider))]

      (when-not (and (= provider-id selected-provider)
                     (= backend (session-backend provider model-map)))
        (throw (ex-info "A session turn must remain on its provider and transport."
                        {:type :svar.session/provider-switch
                         :provider provider-id
                         :requested-provider selected-provider
                         :api-style api-style})))
      [(:name model-map) (assoc call-opts :routing (assoc routing :model (:name model-map)))])))

(defrecord ProviderSession [router base-opts provider-id backend history transport-state closed?
                            lock]
  StatefulSession
    (-ask-session! [_ input]
      (locking lock
        (when @closed? (throw (ex-info "The LLM session is closed." {:type :svar.session/closed})))
        (let [{new-messages :messages turn-opts :opts replace-history? :replace-history?}
              (sync-session-turn (session-turn input) @history)

              [active-model call-opts]
              (session-call-route router base-opts turn-opts provider-id backend)

              prior-transport
              @transport-state

              logical-turn-continuation?
              (and (not replace-history?)
                   (= active-model (:turn-model prior-transport))
                   (:awaiting-tool-results? prior-transport)
                   (tool-follow-up-input? new-messages))

              full-messages
              (do (when replace-history? (bump-session-counter! transport-state :history-resets))
                  (when (and (:turn-model prior-transport)
                             (not= active-model (:turn-model prior-transport)))
                    (bump-session-counter! transport-state :model-resets))
                  (when-not logical-turn-continuation? (swap! transport-state dissoc :turn-state))
                  (swap! transport-state assoc :turn-model active-model)
                  (if replace-history? new-messages (into @history new-messages)))

              caller-cancel-fn
              (:cancel-fn call-opts)

              call-opts
              (assoc call-opts
                :messages (if (and (= :anthropic-message-threads backend)
                                   (:prompt-cache-options call-opts))
                            (place-prompt-cache-breakpoints full-messages
                                                            provider-id
                                                            (:prompt-cache-options call-opts))
                            full-messages)
                ;; Session close is cancellation for an in-flight request. Combine
                ;; that lifecycle signal with the caller hook rather than creating
                ;; a second retry/cancellation loop.
                :cancel-fn (fn []
                             (or @closed?
                                 (boolean (and caller-cancel-fn
                                               (try (caller-cancel-fn)
                                                    (catch Throwable _ false)))))))

              ;; ONE progress flag per turn: every attempt inside it - a socket
              ;; reconnect, the degradation to HTTP, the router's own ladder -
              ;; tells the caller its stream restarted before re-emitting from zero.
              progress
              (atom false)

              session-opts
              (cond-> (assoc (select-keys call-opts
                                          [:websocket-max-retries :websocket-retry-delay-ms
                                           :websocket-max-age-ms :websocket-prewarm?
                                           :websocket-warmup-first-token-timeout-ms
                                           :websocket-max-full-request-bytes])
                        :session-progress progress
                        ;; Control events go to the caller's OWN callback, not the
                        ;; accumulating text wrapper built by the streaming path.
                        :session-on-restart (:on-chunk call-opts)
                        :session-on-rate-limits (:on-chunk call-opts))
                replace-history?
                (assoc :session-reset? true))

              result
              (do
                (swap! transport-state assoc :request-active? true)
                (try
                  (binding [*responses-session-transport*
                            (fn [request-body completion-opts fallback!]
                              (responses-session-completion! transport-state
                                                             request-body
                                                             ;; The endpoint this body was just built for
                                                             ;; decides the delta's cache markers too, and a
                                                             ;; self-heal retry rebuilds the delta with it.
                                                             (messages->responses-input
                                                               full-messages
                                                               (count new-messages)
                                                               active-model
                                                               (responses-explicit-cache?
                                                                 provider-id
                                                                 (:base-url completion-opts)))
                                                             (merge completion-opts session-opts)
                                                             fallback!))

                            *anthropic-session-transport*
                            (when (= :anthropic-message-threads backend)
                              (fn [body headers send!]
                                (threads/complete! transport-state
                                                   body
                                                   headers
                                                   send!
                                                   {:delta-count (count (remove #(= "system"
                                                                                    (some-> (:role
                                                                                              %)
                                                                                            name))
                                                                          new-messages))
                                                    :reset? replace-history?})))]

                    (let [result (try (ask-code! router call-opts)
                                      (catch clojure.lang.ExceptionInfo error
                                        (if (and (= :anthropic-message-threads backend)
                                                 (refusal-ex? error))
                                          (let [data (ex-data error)]
                                            (assoc (select-keys data
                                                                [:content :api-usage :http-response
                                                                 :stream-finalization :stop-details
                                                                 :duration-ms])
                                              :stop-reason :refusal
                                              :tool-calls []
                                              :assistant-message (assistant (or (:content data)
                                                                                ""))))
                                          (throw error))))]
                      (when (= :anthropic-message-threads backend)
                        (threads/accept! transport-state))
                      result))
                  (catch Throwable error
                    (when (= :anthropic-message-threads backend) (threads/discard! transport-state))
                    (throw error))
                  (finally (swap! transport-state dissoc :request-active?))))

              assistant-message
              (or (:assistant-message result)
                  (when-not (str/blank? (or (:content result) "")) (assistant (:content result))))]

          (swap! transport-state assoc
            :turn-model active-model
            :awaiting-tool-results? (boolean (or (= :tool-calls (:stop-reason result))
                                                 (seq (:tool-calls result)))))
          (reset! history (cond-> full-messages
                            assistant-message
                            (conj assistant-message)))
          result)))
    (-close-session! [_]
      (when (compare-and-set! closed? false true)
        ;; Idle shutdown is polite; an active response is cancellation and follows
        ;; Codex by aborting the stream immediately instead of awaiting a close ACK.
        (when (= :responses-websocket backend)
          (close-session-socket! transport-state
                                 (if (:request-active? @transport-state) :abort :graceful))))
      nil)
    (-session-history [_] @history)
    (-session-status [_]
      (let [current
            @transport-state

            cache-status
            (when-let [model (:turn-model current)]
              (router/prompt-cache-status router (:cache-key base-opts) provider-id model))]

        (cond-> {:provider-id provider-id
                 :transport (if (= :anthropic-message-threads backend)
                              (threads/status current @closed?)
                              (session-transport-status transport-state @closed?))}
          cache-status
          (assoc :prompt-cache cache-status))))
  Closeable
    (close [this] (-close-session! this)))

(defn open-session
  "Opens an explicit, sequential LLM session. The public contract is provider
   neutral. Direct Anthropic sessions use Message Threads over HTTP/SSE.
   Threads expire after five idle minutes and replay from local history. They are not
   ZDR eligible. Unsupported thread requests fall back to ordinary full-history calls.
   `:prompt-cache-options` places cache markers after canonical history synchronization.
   The `:openai-codex` backend uses one Responses
   WebSocket plus `previous_response_id`. Canonical history remains local and is
   replayed after reconnect. The ChatGPT backend routes cache affinity by the
   `session-id` header, not by `prompt_cache_key`, so the session sends its cache
   key in that header (a caller header wins) and a new session with the same key
   reaches the warm prefix of earlier sessions. Prewarm is off by default: its
   `generate=false` request runs directly before the first inference, saves no time
   and makes that inference report no cached tokens. `:websocket-prewarm? true`
   enables it. An idle socket is proactively rotated after
   `:websocket-max-age-ms` (default 3,300,000, or 55 minutes) before Codex's hard
   60-minute limit; the new socket receives canonical history under the same cache
   key. Svar captures the opaque `x-codex-turn-state` token and replays it across
   tool-result follow-ups in the same logical turn, then clears it before the next
   user turn. Informational `codex.rate_limits` snapshots are normalized into the
   result's `:rate-limits` and emitted to `:on-chunk` as `:llm.session/rate-limits`. A
   socket that keeps failing is left for the rest of
    the session, which then runs on HTTP/SSE; `:websocket-max-retries` (default 5)
    and `:websocket-retry-delay-ms` (default 250, 0 to reconnect at once) tune that
    ladder. A prewarmed continuation that emits no model event within
    `:websocket-warmup-first-token-timeout-ms` (default 30,000) is abandoned once and
    the full request replayed on a fresh socket. `opts` are ordinary `ask-code!` options and may include initial
   `:messages`. A turn may pass `{:history [...]}` to atomically replace the
   canonical replay history and start a fresh logical chain without replacing the
   socket. A turn may instead pass `{:conversation [...]}`, the full canonical
   conversation: when the history is its prefix, only the unsent suffix goes out;
   otherwise the conversation replaces the history as with `:history`. A per-turn
   `:routing :model` likewise resets the logical chain and replays canonical
   history through that socket. A turn cannot change providers.
   The returned value implements `Closeable`."
  [router opts]
  (let [resolved
        (router/resolve-routing router (routing-opts-with-reasoning opts))

        [provider model-map]
        (or (router/select-provider router (:prefs resolved))
            (throw (ex-info "No provider is available for this session."
                            {:type :svar.session/no-provider})))

        provider-id
        (:id provider)

        api-style
        (or (:api-style model-map) (:api-style provider))

        cache-key
        (or (:cache-key opts) (str "svar-session-" (java.util.UUID/randomUUID)))

        backend
        (session-backend provider model-map)

        base-opts
        (cond-> (assoc (dissoc opts :messages) :cache-key cache-key)
          (= :responses-websocket backend)
          (assoc :websocket-prewarm?
            (true? (:websocket-prewarm? opts)) :llm-headers
            (merge {"session-id" cache-key} (:llm-headers opts))))]

    (when-not backend
      (throw (ex-info "Stateful sessions require Codex Responses or an Anthropic provider."
                      {:type :svar.session/unsupported-provider
                       :provider provider-id
                       :api-style api-style})))
    (->ProviderSession router
                       base-opts
                       provider-id
                       backend
                       (atom (vec (:messages opts)))
                       (atom {})
                       (atom false)
                       (Object.))))

(defn close-session!
  "Closes an explicit session. Idle transports close gracefully; active turns abort. Idempotent."
  [session]
  (when-not (satisfies? StatefulSession session)
    (throw (ex-info "Value is not an LLM session." {:type :svar.session/invalid-session})))
  (-close-session! session))

(defn session-history
  "Returns the session's canonical replay history."
  [session]
  (when-not (satisfies? StatefulSession session)
    (throw (ex-info "Value is not an LLM session." {:type :svar.session/invalid-session})))
  (-session-history session))

(defn session-status
  "Returns provider-safe transport telemetry for an explicit session."
  [session]
  (when-not (satisfies? StatefulSession session)
    (throw (ex-info "Value is not an LLM session." {:type :svar.session/invalid-session})))
  (-session-status session))

;; =============================================================================
;; models! - Fetch available models
;; =============================================================================

(defn- provider-model-id
  [model]
  (cond (string? model) model
        (map? model) (or (:id model) (:name model))
        :else (str model)))

(defn- filter-provider-models
  [provider-id models]
  (if provider-id
    (filterv #(router/provider-model-visible? provider-id (provider-model-id %)) models)
    (vec models)))

(defn- models-endpoint-url
  "Build the models-listing URL for a provider. With `:models-base :host` the
   `:models-path` hangs off the host root (LM Studio's native REST); otherwise
   it appends to the chat base-url (OpenAI/Anthropic/Codex convention)."
  [base-url models-base models-path]
  (if (= :host models-base) (str (host-root base-url) models-path) (str base-url models-path)))

(defn- enrich-lmstudio-model
  "Map LM Studio native `/api/v0/models` fields onto svar model keys.
   Prefers `loaded_context_length` (the window the runtime ACTUALLY loaded -
   LM Studio can load a 262k model at 16k to fit RAM, and advertising the max
   would make the server truncate) over `max_context_length`. Surfaces the
   `tool_use` and `vision` capabilities and load state. A locally served model is
   invisible to models.dev, so this array is the ONLY evidence that the runtime in
   front of the user can read an image — `router/with-vision-capability` reads
   `:vision?` back out. Non-native shapes pass through.

   `m` is a RAW wire entry: provider-chosen keys stay strings and are read
   with `get`. Only svar's own model keys are keywords."
  [m]
  (let [ctx (or (get m "loaded_context_length") (get m "max_context_length"))]
    (cond-> m
      ctx
      (assoc :context (long ctx))

      (some #{"tool_use"} (get m "capabilities"))
      (assoc :tool-call? true)

      (some #{"vision"} (get m "capabilities"))
      (assoc :vision? true)

      (some? (get m "state"))
      (assoc :loaded? (= "loaded" (get m "state"))))))

(def ^:private GATEWAY_CAPABILITY_KEYS
  "LiteLLM `model_info` capability flags -> svar model keys.

   An OpenAI-compatible gateway (LiteLLM in particular) already publishes
   everything svar needs to drive a model it has never seen: context window,
   output cap, tool support, vision, reasoning. Reading it means a user config
   needs nothing but base-url + api-key + model name. The wire flags are
   strings because a `/models` body is never interned."
  {"supports_function_calling" :tool-call?
   "supports_tool_choice" :tool-choice?
   "supports_parallel_function_calling" :parallel-tool-calls?
   "supports_vision" :vision?
   "supports_reasoning" :reasoning?
   "supports_response_schema" :structured-output?
   "supports_prompt_caching" :prompt-caching?})

(defn- enrich-gateway-model
  "Normalize published model budgets without confusing input caps with total windows.
   Reads OpenAI-compatible/LiteLLM, Copilot, Codex, OpenRouter and Gemini fields.
   Missing or malformed fields remain absent; no provider inherits another account's
   limits. Codex max_context_window is an opt-in maximum, not its active window."
  [m]
  (if-not (map? m)
    m
    (let [info
          (merge m (when (map? (get m "model_info")) (get m "model_info")))

          limits
          (get-in m ["capabilities" "limits"])

          ctx
          (some positive-token-limit
                [(get info "context_window") (get info "context_length")
                 (get limits "max_context_window_tokens")])

          input
          (some positive-token-limit
                [(get info "max_input_tokens") (get info "inputTokenLimit")
                 (get limits "max_prompt_tokens")])

          output
          (some positive-token-limit
                [(get info "max_output_tokens") (get info "outputTokenLimit")
                 (get limits "max_output_tokens")
                 (get-in m ["top_provider" "max_completion_tokens"]) (get info "max_tokens")])

          tokenizer
          (or (get-in m ["capabilities" "tokenizer"]) (get info "tokenizer"))

          caps
          (reduce-kv (fn [acc wire-k svar-k]
                       (if (boolean? (get info wire-k)) (assoc acc svar-k (get info wire-k)) acc))
                     {}
                     GATEWAY_CAPABILITY_KEYS)]

      (merge caps
             (cond-> {}
               ctx
               (assoc :context ctx)

               input
               (assoc :input-limit input)

               output
               (assoc :output-limit output)

               (and (string? tokenizer) (not (str/blank? tokenizer)))
               (assoc :tokenizer tokenizer)

               (string? (get info "litellm_provider"))
               (assoc :upstream-provider (get info "litellm_provider")))
             m))))

(defn- enrich-copilot-model
  "Use Copilot's advertised wire and capability flags for models absent from the static catalog."
  [m]
  (if-not (map? m)
    m
    (let [endpoints
          (set (get m "supported_endpoints"))

          api-style
          (cond (some endpoints ["/v1/messages" "/messages"]) :anthropic
                (some endpoints ["/responses" "/v1/responses"]) :openai-compatible-responses
                (some endpoints ["/chat/completions" "/v1/chat/completions"])
                :openai-compatible-chat)

          supports
          (get-in m ["capabilities" "supports"])]

      (cond-> (reduce-kv (fn [model wire-key model-key]
                           (if (boolean? (get supports wire-key))
                             (assoc model model-key (get supports wire-key))
                             model))
                         m
                         {"vision" :vision?
                          "tool_calls" :tool-call?
                          "parallel_tool_calls" :parallel-tool-calls?
                          "reasoning" :reasoning?})
        api-style
        (assoc :api-style api-style)))))

(defn- enrich-cloud-code-model
  "Map Cloud Code `fetchAvailableModels` fields onto svar model keys. Its model ids
   carry a level suffix (`-high`, `-medium`), so the catalog does not know them and
   this entry is the only source of their limits."
  [m]
  (if-not (map? m)
    m
    (cond-> m
      (positive-token-limit (get m "maxTokens"))
      (assoc :context (positive-token-limit (get m "maxTokens")))

      (positive-token-limit (get m "maxOutputTokens"))
      (assoc :output-limit (positive-token-limit (get m "maxOutputTokens")))

      (boolean? (get m "supportsImages"))
      (assoc :vision? (get m "supportsImages"))

      (boolean? (get m "supportsThinking"))
      (assoc :reasoning? (get m "supportsThinking"))

      (string? (get m "displayName"))
      (assoc :name (get m "displayName")))))

(defn- shape-models
  "Apply provider-specific model normalization keyed by `:models-shape`, then the
   provider-agnostic gateway enrichment."
  [models-shape models]
  (mapv enrich-gateway-model
        (case models-shape
          :lmstudio
          (mapv enrich-lmstudio-model models)

          :cloud-code
          (mapv enrich-cloud-code-model models)

          :github-copilot
          (mapv enrich-copilot-model models)

          models)))

(defn- wire-model->svar
  "Lifts a raw `/models` entry's identity fields onto svar's model keys.

   The body is provider JSON, so its keys stay verbatim strings - a chatty or
   hostile gateway can never grow this process's keyword table. `:id` and
   `:name` ARE svar's public model-map contract, so they are assoc'd from
   whichever wire field carries them (`id` or Codex's `slug`; `name` or
   `display_name`), leaving the original entry intact underneath."
  [m]
  (if-not (map? m)
    m
    (let [id
          (or (get m "id") (get m "slug"))

          title
          (or (get m "name") (get m "display_name"))]

      (cond-> m
        (string? id)
        (assoc :id id)

        (string? title)
        (assoc :name title)))))

(defn- normalize-models-response
  "Normalize a `/models` response body to a vector of model maps with
   at least `{:id ...}`.

   Recognized shapes:
     - OpenAI/Anthropic standard:  `{\"data\" [{\"id\" ... \"name\" ...} ...]}`
     - ChatGPT backend (Codex):    `{\"models\" [{\"slug\" ... \"display_name\" ...} ...]}`
     - Plain vector:               `[{\"id\" ...} ...]`

   Codex `slug` maps to `:id` so downstream `provider-model-id` works
   without special-casing. The original wire keys are preserved as strings."
  [body]
  (mapv wire-model->svar
        (cond (sequential? body) (vec body)
              (and (map? body) (sequential? (get body "data"))) (vec (get body "data"))
              (and (map? body) (sequential? (get body "models"))) (vec (get body "models"))
              :else [])))

(defn model-catalog-identity
  "Opaque identity for live model metadata: provider, endpoint and credential/account.
   Safe to persist with a normalized catalog. Tokens and account headers never leave
   this SHA-256 digest; changes invalidate learned metadata instead of crossing accounts."
  [provider]
  (let [known (router/known-provider (:id provider))]
    (sha256-hex (canonical-cache-str
                  {:provider-id (:id provider)
                   :base-url (or (:base-url provider) (:base-url known))
                   :api-style (or (:api-style provider) (:api-style known) :openai-compatible-chat)
                   :api-key (:api-key provider)
                   :account-headers (prompt-cache-namespace-headers (:llm-headers provider))}))))

(def ^:private MODELS_CACHE_TTL_MS
  "How long a successful `/models` catalog is reused before re-fetching. The
   catalog changes on the scale of deploys, not requests, so caching it keeps a
   busy shared gateway from being polled on every query."
  60000)

(def ^:private models-cache
  "`{cache-key {:at epoch-ms :models [...]}}` - the last SUCCESSFUL catalog per
   endpoint. A stale entry is still served when a fetch fails, so a transient
   gateway outage degrades to 'slightly old model list' instead of '[]'."
  (atom {}))

(defn clear-models-cache!
  "Drops every cached `/models` catalog. For tests and after a config reload."
  []
  (reset! models-cache {}))

(defn models!
  "Fetches available models from the LLM API. Provider-scoped model exclusions
   are applied to the returned `/models` list.

   Header dispatch (`make-llm-headers` via `http-get!`) covers:
     - Anthropic OAuth tokens (subscription / Claude Code) → full set
       of Anthropic OAuth headers including `anthropic-version`,
       `anthropic-beta`, `user-agent`, `x-app`.
     - Anthropic API keys → `x-api-key` + `anthropic-version`.
     - Everything else → `Authorization: Bearer <token>`.

   Provider-supplied `:llm-headers` are merged on top so providers
   like OpenAI Codex can attach `chatgpt-account-id`.

   Returns `[]` on HTTP failure rather than throwing - callers fall
   back to a catalog default. Set `:opts {:strict? true}` to surface
   the underlying `ex-info` instead."
  ([router] (models! router {}))
  ([router opts]
   ;; NOTE: `resolve-opts` defaults `:api-style` to
   ;; `:openai-compatible-chat` when the caller didn't pass one, so we
   ;; can't trust `(:api-style resolved)` to detect "unset". Fall back
   ;; to the selected provider whenever the caller didn't explicitly
   ;; pin `:api-style` / `:provider-id` / `:llm-headers` in opts.
   (let [resolved
         (resolve-opts router opts)

         [selected-provider _]
         (when-not (:base-url resolved) (router/select-provider router {:strategy :root}))

         api-key
         (or (:api-key resolved) (:api-key selected-provider))

         base-url
         (or (:base-url resolved) (:base-url selected-provider))

         provider-id
         (or (:provider-id opts) (:id selected-provider))

         api-style
         (or (:api-style opts) (:api-style selected-provider) :openai-compatible-chat)

         llm-headers
         (or (:llm-headers opts) (:llm-headers selected-provider))

         ;; Per-provider hooks live in svar's `KNOWN_PROVIDERS` so the
         ;; whole stack stays platform-agnostic: callers pass a
         ;; provider-id and svar knows which endpoint, query params,
         ;; and response shape to expect (Anthropic `/v1/models`,
         ;; OpenAI `/models`, Codex `/codex/models?client_version=...`,
         ;; Z.ai `/models`, ...). Caller-supplied opts override.
         known-provider
         (when provider-id (router/known-provider provider-id))

         models-path
         (or (:models-path opts) (:models-path known-provider) "/models")

         models-query-params
         (or (:models-query-params opts) (:models-query-params known-provider))

         models-base
         (or (:models-base opts) (:models-base known-provider))

         models-shape
         (or (:models-shape opts) (:models-shape known-provider))

         models-url
         (models-endpoint-url base-url models-base models-path)

         strict?
         (boolean (:strict? opts))

         http-opts
         (cond-> {:api-style api-style :provider-id provider-id :llm-headers llm-headers}
           (seq models-query-params)
           (assoc :query-params models-query-params))

         ;; The api-key is part of the identity: a LiteLLM virtual key sees
         ;; only the models its team is entitled to, so two keys against the
         ;; SAME url legitimately return different catalogs. Hashed, never
         ;; stored raw.
         cache-key
         [models-url provider-id api-style models-shape models-query-params
          (sha256-hex (canonical-cache-str {:api-key api-key
                                            :account-headers (prompt-cache-namespace-headers
                                                               llm-headers)}))]

         cached
         (get @models-cache cache-key)

         fresh?
         (and (some? cached)
              (< (- (System/currentTimeMillis) (long (:at cached))) (long MODELS_CACHE_TTL_MS)))

         body
         (when-not fresh?
           (try
             ;; Retried: a shared gateway's 502/timeout must not be
             ;; reported to the caller as \"this endpoint has no models\".
             (with-retry #(if (= api-style :cloud-code)
                            (cloud-code-models! base-url api-key llm-headers)
                            (http-get! models-url api-key http-opts))
                         {:max-retries 3 :initial-delay-ms 500 :max-delay-ms 5000})
             (catch clojure.lang.ExceptionInfo ex
               (when strict? (throw ex))
               (trove/log! {:level :warn
                            :id ::models-fetch-failed
                            :data (log-data {:url models-url
                                             :status (:status (ex-data ex))
                                             :stale? (some? cached)
                                             :error (ex-message ex)})
                            :msg "models fetch failed; serving cached catalog"})
               nil)))

         models
         (if fresh?
           (:models cached)
           (let [fetched (shape-models models-shape (normalize-models-response body))]
             (if (seq fetched)
               (do (swap! models-cache assoc
                     cache-key
                     {:at (System/currentTimeMillis) :models fetched})
                   fetched)
               ;; Empty = the fetch failed or the gateway hiccuped.
               (or (:models cached) fetched))))]

     (filter-provider-models provider-id models))))
