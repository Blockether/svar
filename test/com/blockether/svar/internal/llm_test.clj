(ns com.blockether.svar.internal.llm-test
  "Tests for router model selection, preferences, and fallback logic."
  (:require [babashka.http-client :as http]
            [charred.api :as json]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe describe expect it]]
            [com.blockether.svar.core :as svar]
            [com.blockether.svar.internal.llm :as sut]
            [com.blockether.svar.internal.router :as router])
  (:import (java.io ByteArrayInputStream)))

(defdescribe
  copilot-endpoints
  (it
    "uses host-root endpoints for any github-copilot id and configured base path"
    (doseq [provider-id
            [:github-copilot :github-copilot-business]

            base
            ["https://gateway.example.com" "https://gateway.example.com/v1"]]

      (let [calls
            (atom [])

            router
            (svar/make-router
              [{:id provider-id :base-url base :api-key "test" :models [{:name "gpt-6.2-astra"}]}])]

        (sut/clear-models-cache!)
        (with-redefs-fn {#'sut/http-post-stream!
                         (fn [url _body _headers & _args]
                           (swap! calls conj url)
                           {:content "ok"
                            :api-usage {:input-tokens 1 :output-tokens 1 :total-tokens 2}
                            :http-response {:status 200}})
                         #'sut/http-get! (fn [url & _args]
                                           (swap! calls conj url)
                                           {"data" [{"id" "gpt-6.2-astra"}]})}
          (fn []
            (doseq [[style model endpoint] [[:openai-compatible-responses "gpt-6.2-astra"
                                             "/responses"]
                                            [:openai-compatible-chat "gpt-5.3" "/chat/completions"]
                                            [:anthropic "claude-sonnet-5" "/v1/messages"]]]
              (sut/chat-completion
                [{:role "user" :content "ok"}]
                model
                "test"
                base
                {:provider-id provider-id :api-style style :on-chunk (constantly nil)})
              (expect (= (str "https://gateway.example.com" endpoint) (last @calls))))
            (when (= :github-copilot provider-id)
              ;; `:models-base :host` ships on `:github-copilot` itself. An id a
              ;; config declares gets Copilot auth and the host-root chat wires,
              ;; but keeps its own configured base path for the catalog call.
              (expect (= ["gpt-6.2-astra"] (mapv :id (svar/models! router))))
              (expect (= "https://gateway.example.com/models" (last @calls))))))))))

;;; ── Test fixtures ──────────────────────────────────────────────────────

(def test-providers
  [{:id :provider-a
    :api-key "test"
    :base-url "http://localhost:1"
    :models
    [{:name "tiny" :intelligence :low :speed :fast :cost :low :capabilities #{:chat}}
     {:name "medium"
      :intelligence :medium
      :speed :medium
      :cost :medium
      :capabilities #{:chat :vision}}
     {:name "big" :intelligence :high :speed :slow :cost :high :capabilities #{:chat :vision}}]}
   {:id :provider-b
    :api-key "test"
    :base-url "http://localhost:2"
    :models
    [{:name "genius"
      :intelligence :frontier
      :speed :slow
      :cost :high
      :capabilities #{:chat :vision}}
     {:name "balanced" :intelligence :high :speed :medium :cost :medium :capabilities #{:chat}}]}])

(defn- make-router [] (sut/make-router test-providers))

(defn- selected-model
  [router prefs]
  (when-let [[_ model-map] (sut/select-provider router prefs)]
    (:name model-map)))

(def ^:private resolved-network-timeout @#'sut/resolved-network-timeout)

(defdescribe canonical-cache-sort-test
             (it "renders each canonical map entry or set member only once while sorting"
                 ;; JVM gateway profiling found repeated serialization in the sort comparator.
                 (let [entries
                       (mapv (fn [n]
                               [(str "key-" n) n])
                             (range 32))

                       values
                       [(into {} entries) (set (range 32))]]

                   (doseq [value values]
                     (let [members (if (map? value) (mapv vec value) value)
                           expected [(if (map? value) :map :set) (vec (sort-by pr-str members))]
                           renders (atom 0)
                           original-pr-str pr-str
                           actual (with-redefs [pr-str (fn [& args]
                                                         (swap! renders inc)
                                                         (apply original-pr-str args))]
                                    (@#'sut/canonical-cache-value value))]

                       (expect (= expected actual))
                       (expect (= (count value) @renders))))))
             (it "preserves canonical bytes for empty, singleton and nested mixed data"
                 (doseq [value [{} #{} {:only "value"} #{"only"}
                                {nil #{:b :a "z" 1 [1 2]}
                                 :tools [{:name "compute" :schema {"type" "object"}}]
                                 "nested" {'symbol '(true false nil) :text "Zażółć"}}]]
                   (let [expected (with-redefs-fn {#'sut/sort-cache-values
                                                   (fn [values]
                                                     (vec (sort-by pr-str values)))}
                                    #(@#'sut/canonical-cache-str value))]
                     (expect (= expected (@#'sut/canonical-cache-str value)))))))

(defdescribe
  prompt-cache-context-test
  (it
    "fingerprints the resolved fixed prefix without exposing its cache namespace"
    (let [secret-a
          "sk-ant-oat01-private-a"

          secret-b
          "sk-ant-oat01-private-b"

          provider
          (fn [secret account]
            {:id :anthropic-coding-plan
             :api-key secret
             :base-url "https://api.anthropic.com/v1"
             :api-style :anthropic
             :llm-headers {"x-account-namespace" account}
             :models [{:name "claude-a"} {:name "claude-b"}]})

          provider-router
          (fn [secret account]
            (svar/make-router [(provider secret account)]))

          opts
          {:routing {:provider :anthropic-coding-plan :model "claude-a"}
           :tools [{:name "python_execution"
                    :description "Run Python"
                    :schema
                    {:type "object" :properties {"code" {:type "string"}} :required ["code"]}}]
           :tool-choice :auto
           :prompt-cache-policy {:system-anchor :last :transcript-anchors 3 :ttl :1h}}

          context
          (svar/prompt-cache-context (provider-router secret-a "acct-a") opts)

          reordered
          (svar/prompt-cache-context (provider-router secret-a "acct-a")
                                     (assoc-in opts
                                       [:tools 0 :schema]
                                       (array-map :required ["code"]
                                                  :properties (array-map "code"
                                                                         (array-map :type "string"))
                                                  :type "object")))

          transport-header-context
          (svar/prompt-cache-context
            (provider-router secret-a "acct-a")
            (assoc opts :llm-headers {"X-Initiator" "agent" "User-Agent" "VisCopilot/0.1"}))

          other-tool
          (svar/prompt-cache-context
            (provider-router secret-a "acct-a")
            (assoc-in opts [:tools 0 :description] "Run one Python program"))

          other-policy
          (svar/prompt-cache-context (provider-router secret-a "acct-a")
                                     (assoc-in opts [:prompt-cache-policy :ttl] :5m))

          other-credential
          (svar/prompt-cache-context (provider-router secret-b "acct-a") opts)

          other-account
          (svar/prompt-cache-context (provider-router secret-a "acct-b") opts)

          other-model
          (svar/prompt-cache-context
            (provider-router secret-a "acct-a")
            (assoc opts :routing {:provider :anthropic-coding-plan :model "claude-b"}))

          account-router
          (fn [secret account]
            (svar/make-router [(assoc (provider secret "acct-a") :cache-account account)]))

          renewed-token
          [(svar/prompt-cache-context (account-router secret-a "user-1") opts)
           (svar/prompt-cache-context (account-router secret-b "user-1") opts)]

          switched-account
          (svar/prompt-cache-context (account-router secret-b "user-2") opts)]

      (expect (= #{:id :fixed-prefix-weight} (set (keys context))))
      (expect (boolean (re-matches #"pcctx-v1-[0-9a-f]{64}" (:id context))))
      (expect (pos? (:fixed-prefix-weight context)))
      (expect (= context reordered transport-header-context))
      (expect (not= (:id context) (:id other-tool)))
      (expect (not= (:id context) (:id other-policy)))
      (expect (not= (:id context) (:id other-credential)))
      (expect (not= (:id context) (:id other-account)))
      (expect (not= (:id context) (:id other-model)))
      (expect (apply = renewed-token))
      (expect (not= (:id (first renewed-token)) (:id switched-account)))
      (expect (not= (:id context) (:id (first renewed-token))))
      (expect (not (str/includes? (pr-str renewed-token) "user-1")))
      (expect (not (str/includes? (pr-str context) secret-a)))
      (expect (not (str/includes? (pr-str context) "acct-a")))))
  (it
    "ignores caller printer limits when fingerprinting a cache context"
    (let [router
          (svar/make-router [{:id :openai-codex
                              :api-key "secret"
                              :base-url "https://chatgpt.com/backend-api/codex"
                              :api-style :openai-compatible-responses
                              :models [{:name "gpt-5.6-sol"}]}])

          opts
          {:routing {:provider :openai-codex :model "gpt-5.6-sol"}
           :tools [{:name "python_execution"
                    :description "Run Python"
                    :schema
                    {:type "object" :properties {"code" {:type "string"}} :required ["code"]}}]
           :tool-choice :auto
           :cache-key "session-a"}

          unrestricted
          (binding [*print-length*
                    nil

                    *print-level*
                    nil]

            (svar/prompt-cache-context router opts))

          restricted
          (binding [*print-length*
                    1

                    *print-level*
                    1]

            (svar/prompt-cache-context router opts))]

      (expect (= unrestricted restricted))))
  ;; Regression: Vis asks for the cache identity before it loads the live model
  ;; list, so a provider whose limits come from that list failed every first turn.
  (it "identifies a live-limits model before its limits are known"
      (let [router
            (svar/make-router [{:id :antigravity
                                :api-key "secret"
                                :base-url "https://daily-cloudcode-pa.googleapis.com"
                                :api-style :cloud-code
                                :models [{:name "gemini-3.8-flash-medium"}]}])

            opts
            {:routing {:provider :antigravity :model "gemini-3.8-flash-medium"}}]

        (expect (string? (:id (svar/prompt-cache-context router opts))))
        (expect (= :svar.llm/model-metadata-unavailable
                   (:type (ex-data (try (svar/context-budget router opts)
                                        (catch clojure.lang.ExceptionInfo e e))))))))
  ;; Regression: Codex learned a tool-schema repair in one process, persisted
  ;; the repaired cache identity, then a fresh process preflighted the unrepaired
  ;; schema and refused an otherwise exact prompt prefix.
  (it
    "keeps Codex cache identity stable across a process restart"
    (let [router
          (svar/make-router [{:id :openai-codex
                              :api-key "secret"
                              :base-url "https://chatgpt.com/backend-api/codex"
                              :api-style :openai-compatible-responses
                              :models [{:name "gpt-5.6-sol"}]}])

          opts
          {:routing {:provider :openai-codex :model "gpt-5.6-sol"}
           :tools [{:name "python_execution"
                    :description "Run Python"
                    :schema {:type "object"
                             :properties {"code" {:type "string"}}
                             :required ["code"]
                             :additionalProperties false}}]
           :tool-choice :auto
           :prompt-cache-policy {:system-anchor :last-system :transcript-anchors 3 :ttl :5m}}

          sent
          (atom nil)]

      (with-redefs-fn {#'sut/gateway-tool-field-quirks (atom #{})
                       #'sut/ask-code!* (fn [_router routed-opts]
                                          (reset! sent routed-opts)
                                          {:prompt-cache-context
                                           ((deref #'sut/prompt-cache-context-for-opts)
                                             routed-opts)})}
        (fn []
          (let [fresh
                (svar/prompt-cache-context router opts)

                actual
                (:prompt-cache-context (svar/ask-code! router opts))

                _
                (swap! @#'sut/gateway-tool-field-quirks conj "gpt-5.6-sol")

                repaired
                (svar/prompt-cache-context router opts)

                _
                (reset! @#'sut/gateway-tool-field-quirks #{})

                restarted
                (svar/prompt-cache-context router opts)]

            (expect (= repaired fresh actual restarted))
            (expect (nil? (get-in @sent [:tools 0 :schema :additionalProperties]))))))))
  (it "returns the helper identity from the tool-calling request that was actually sent"
      (let [router
            (svar/make-router [{:id :provider-a
                                :api-key "secret"
                                :base-url "https://example.invalid/v1"
                                :api-style :openai-compatible-chat
                                :models [{:name "model-a"}]}])

            opts
            {:routing {:provider :provider-a :model "model-a"}
             :messages [(svar/user "hi")]
             :tools [{:name "python_execution"
                      :description "Run Python"
                      :schema {:type "object" :properties {"code" {:type "string"}}}}]
             :tool-choice :auto
             :cache-key "session-a"
             :prompt-cache-policy {:system-anchor :last-system :transcript-anchors 3 :ttl :5m}
             :check-context? false}

            expected
            (svar/prompt-cache-context router opts)]

        (with-redefs [sut/chat-completion (fn [_messages _model _api-key _chat-url _retry-opts]
                                            {:content "done"
                                             :tool-calls []
                                             :api-usage
                                             {:input-tokens 10 :output-tokens 1 :total-tokens 11}
                                             :http-response {:headers {}}
                                             :stream-finalization {:finish-reason "stop"}})]
          (expect (= expected (:prompt-cache-context (svar/ask-code! router opts)))))))
  (it "keeps the identity of a sent request when only the OAuth token of one account renews"
      (let [account-router
            (fn [secret]
              (svar/make-router [{:id :provider-a
                                  :api-key secret
                                  :cache-account "account-1"
                                  :base-url "https://example.invalid/v1"
                                  :api-style :openai-compatible-chat
                                  :models [{:name "model-a"}]}]))

            opts
            {:routing {:provider :provider-a :model "model-a"}
             :messages [(svar/user "hi")]
             :tools [{:name "python_execution"
                      :description "Run Python"
                      :schema {:type "object" :properties {"code" {:type "string"}}}}]
             :tool-choice :auto
             :check-context? false}

            expected
            (svar/prompt-cache-context (account-router "token-before") opts)]

        (with-redefs [sut/chat-completion (fn [_messages _model _api-key _chat-url _retry-opts]
                                            {:content "done"
                                             :tool-calls []
                                             :api-usage
                                             {:input-tokens 10 :output-tokens 1 :total-tokens 11}
                                             :http-response {:headers {}}
                                             :stream-finalization {:finish-reason "stop"}})]
          (expect (= expected
                     (:prompt-cache-context (svar/ask-code! (account-router "token-after")
                                                            opts))))))))

(defdescribe first-byte-timeout-resolution-test
             (it "resolves call, router, and package values in precedence order"
                 (expect (= 900000
                            (resolved-network-timeout {:first-byte-timeout-ms 900000}
                                                      {:first-byte-timeout-ms 600000}
                                                      :first-byte-timeout-ms
                                                      120000)))
                 (expect (= 600000
                            (resolved-network-timeout {}
                                                      {:first-byte-timeout-ms 600000}
                                                      :first-byte-timeout-ms
                                                      120000)))
                 (expect (= 120000 (resolved-network-timeout {} {} :first-byte-timeout-ms 120000)))
                 (expect (nil? (resolved-network-timeout {:first-byte-timeout-ms nil}
                                                         {:first-byte-timeout-ms 600000}
                                                         :first-byte-timeout-ms
                                                         120000))))
             (it "uses the same precedence in ask! and ask-code! option resolution"
                 (let [resolve-opts
                       @#'sut/resolve-opts

                       router
                       {:network {:first-byte-timeout-ms 600000}}]

                   (expect (= 900000
                              (:first-byte-timeout-ms
                                (resolve-opts router {:first-byte-timeout-ms 900000}))))
                   (expect (= 600000 (:first-byte-timeout-ms (resolve-opts router {}))))
                   (expect (nil? (:first-byte-timeout-ms
                                   (resolve-opts router {:first-byte-timeout-ms nil}))))))
             (it "rejects invalid values clearly"
                 (let [error (try (resolved-network-timeout {:first-byte-timeout-ms "slow"}
                                                            {}
                                                            :first-byte-timeout-ms
                                                            120000)
                                  nil
                                  (catch clojure.lang.ExceptionInfo e e))]
                   (expect (= :svar/invalid-network-timeout (:type (ex-data error))))
                   (expect (= :first-byte-timeout-ms (:key (ex-data error)))))))

;;; ── Tests ──────────────────────────────────────────────────────────────

(defdescribe root-strategy-test
             (it "selects first model of highest-priority provider"
                 (expect (= "tiny" (selected-model (make-router) {:strategy :root})))))

(defdescribe single-prefer-test
             (describe "prefer :cost"
                       (it "selects cheapest model"
                           (expect (= "tiny" (selected-model (make-router) {:prefer :cost})))))
             (describe "prefer :intelligence"
                       (it "selects the most intelligent model across the whole fleet"
                           ;; Cross-provider ranking: provider-b's `genius` (:frontier) outranks
                           ;; provider-a's `big` (:high) even though provider-a has higher priority.
                           ;; Priority is a tiebreaker WITHIN the same model tier, not a dominant
                           ;; sort key. See `candidate-sort-key` in router.clj.
                           (expect (= "genius"
                                      (selected-model (make-router) {:prefer :intelligence})))))
             (describe "prefer :speed"
                       (it "selects fastest model"
                           (expect (= "tiny" (selected-model (make-router) {:prefer :speed}))))))

(defdescribe vector-prefer-test
             (describe "[:intelligence :cost]"
                       (it "smartest across the fleet, cheapest as tiebreaker within tier"
                           ;; :frontier beats :high regardless of provider priority.
                           (expect (= "genius"
                                      (selected-model (make-router)
                                                      {:prefer [:intelligence :cost]})))))
             (describe "single-element vector matches keyword"
                       (it "[:cost] same as :cost"
                           (let [r (make-router)]
                             (expect (= (selected-model r {:prefer :cost})
                                        (selected-model r {:prefer [:cost]})))))))

(defdescribe capabilities-filter-test
             (describe "requiring :vision"
                       (it "cheapest with vision is medium"
                           (expect (= "medium"
                                      (selected-model (make-router)
                                                      {:prefer :cost :capabilities #{:vision}}))))
                       (it "smartest vision-capable model across the fleet"
                           ;; `genius` (frontier + vision) in provider-b beats `big` (high + vision)
                           ;; in provider-a despite priority ordering.
                           (expect (= "genius"
                                      (selected-model (make-router)
                                                      {:prefer :intelligence
                                                       :capabilities #{:vision}}))))))

(defdescribe exclude-model-test
             (it "skips excluded model"
                 (expect (= "medium"
                            (selected-model (make-router) {:prefer :cost :exclude-model "tiny"})))))

(defdescribe
  provider-models-list-test
  (it "filters OpenAI Codex /models below GPT-6.2"
      (let [router (svar/make-router
                     [{:id :openai-codex :api-key "sk-test" :models [{:name "gpt-6.2-sol"}]}])]
        ;; `http-get!` now takes an optional opts map (api-style /
        ;; provider-id / llm-headers / query-params) so callers don't
        ;; have to special-case OAuth headers per-provider. Use a
        ;; variadic stub here so the test contract follows the
        ;; production signature.
        ;; `models!` memoizes a successful catalog per endpoint, so a test
        ;; that stubs `http-get!` must start from an empty cache.
        (sut/clear-models-cache!)
        (with-redefs-fn {#'sut/http-get! (fn [_url _api-key & _opts]
                                           {"data" [{"id" "gpt-4o"} {"id" "gpt-5"}
                                                    {"id" "gpt-5.1-codex"} {"id" "gpt-5.3-codex"}
                                                    {"id" "gpt-6-luna"} {"id" "gpt-6.1-sol"}
                                                    {"id" "gpt-6.2-sol"} {"id" "gpt-6.2-astra"}]})}
          (fn []
            (expect (= ["gpt-6.2-sol" "gpt-6.2-astra"] (mapv :id (svar/models! router))))))))
  (it "filters GitHub Copilot /models below GPT-5.3 while keeping non-GPT families"
      (let [router (svar/make-router
                     [{:id :github-copilot :api-key "sk-test" :models [{:name "gpt-6-sol"}]}])]
        (sut/clear-models-cache!)
        (with-redefs-fn {#'sut/http-get! (fn [_url _api-key & _opts]
                                           {"data" [{"id" "claude-sonnet-5.5"} {"id" "gpt-4o"}
                                                    {"id" "gpt-5.1-codex"} {"id" "gpt-5.3-codex"}
                                                    {"id" "gpt-6.2-astra"} {"id" "gpt-6.2-sol"}
                                                    {"id" "gemini-3-pro-preview"}]})}
          (fn []
            (expect (= ["claude-sonnet-5.5" "gpt-5.3-codex" "gpt-6.2-astra" "gpt-6.2-sol"]
                       (mapv :id (svar/models! router))))))))
  (it "leaves stealth, preview and old MiMo models out of /models output"
      (let [router (svar/make-router [{:id :openrouter
                                       :api-key "sk-test"
                                       :models [{:name "xiaomi/mimo-v2.6-pro"}]}])]
        (sut/clear-models-cache!)
        (with-redefs-fn {#'sut/http-get! (fn [_url _api-key & _opts]
                                           {"data" [{"id" "xiaomi/mimo-v2.6-pro"}
                                                    {"id" "xiaomi/mimo-v2.5-pro"}
                                                    {"id" "google/gemini-3.1-pro-preview"}
                                                    {"id" "anthropic/claude-sonnet-5.5"}
                                                    {"id" "opencode/big-pickle"}]})}
          (fn []
            (expect (= ["xiaomi/mimo-v2.6-pro" "anthropic/claude-sonnet-5.5"]
                       (mapv :id (svar/models! router))))))))
  (it "keeps z.ai Coding Plan glm-5v-turbo and drops outdated GLM in /models output"
      (let [router (svar/make-router
                     [{:id :zai-coding :api-key "sk-test" :models [{:name "glm-4.7"}]}])]
        (sut/clear-models-cache!)
        (with-redefs-fn {#'sut/http-get! (fn [_url _api-key & _opts]
                                           {"data" [{"id" "glm-4.7"} {"id" "glm-5-turbo"}
                                                    {"id" "glm-5v-turbo"}]})}
          (fn []
            (expect (= ["glm-5-turbo" "glm-5v-turbo"] (mapv :id (svar/models! router))))))))
  (it "forwards api-style + provider-id + llm-headers + query-params to http-get!"
      (let [router
            (svar/make-router [{:id :openai-codex
                                :api-key "sk-test"
                                :llm-headers {"chatgpt-account-id" "acct_123"}
                                :models [{:name "gpt-6.2-sol"}]}])

            captured
            (atom nil)]

        (sut/clear-models-cache!)
        (with-redefs-fn {#'sut/http-get! (fn [url _api-key & [opts]]
                                           (reset! captured (assoc opts :url url))
                                           {"models" [{"slug" "gpt-6.2-sol" "id" "gpt-6.2-sol"}]})}
          (fn []
            (svar/models! router)
            (let [c @captured]
              ;; Codex `KNOWN_PROVIDERS` pins the per-provider models
              ;; endpoint and `client_version` query param. svar must
              ;; surface both on the http-get call without callers
              ;; ever poking at provider internals.
              (expect (= :openai-compatible-responses (:api-style c)))
              (expect (= :openai-codex (:provider-id c)))
              (expect (= {"chatgpt-account-id" "acct_123"} (:llm-headers c)))
              (expect (= {"client_version" "1.0.0"} (:query-params c)))
              (expect (.endsWith ^String (:url c) "/codex/models")))))))
  (it "normalizes ChatGPT-backend `{:models [{:slug ...}]}` shape to {:id ...}"
      (let [router (svar/make-router
                     [{:id :openai-codex :api-key "sk-test" :models [{:name "gpt-6.2-sol"}]}])]
        (sut/clear-models-cache!)
        (with-redefs-fn {#'sut/http-get! (fn [_url _api-key & _opts]
                                           {"models" [{"slug" "gpt-6.2-sol"
                                                       "display_name" "GPT-6.2-Sol"}
                                                      {"slug" "gpt-6.2-astra"}]})}
          (fn []
            (expect (= ["gpt-6.2-astra" "gpt-6.2-sol"] (sort (mapv :id (svar/models! router)))))))))
  ;; A `/models` body is provider DATA. svar parses it with `:key-fn identity`
  ;; so a gateway can never grow this process's keyword table, and only svar's
  ;; OWN model contract (`:id`, `:name`, `:context`, capability flags) is
  ;; keyword-keyed on the way out.
  (it "never interns a /models body: wire keys stay strings, svar keys are lifted"
      (let [router (svar/make-router
                     [{:id :openai-codex :api-key "sk-test" :models [{:name "gpt-6.3-sol"}]}])]
        (sut/clear-models-cache!)
        (with-redefs-fn {#'sut/http-get! (fn [_url _api-key & _opts]
                                           {"data" [{"id" "gpt-6.3-sol"
                                                     "display_name" "GPT-6.3 Sol"
                                                     "model_info" {"max_input_tokens" 400000
                                                                   "supports_function_calling" true}
                                                     "a weird gateway key" 1}]})}
          (fn []
            (let [m (first (svar/models! router))]
              (expect (= "gpt-6.3-sol" (:id m)))
              (expect (= "GPT-6.3 Sol" (:name m)))
              (expect (= 400000 (:input-limit m)))
              (expect (true? (:tool-call? m)))
              (expect (= 1 (get m "a weird gateway key")))
              (expect (every? string? (keys (get m "model_info"))))
              (expect (nil? (:display_name m)))
              (expect (nil? (:model_info m)))))))))

(defdescribe
  transparent-openai-responses-routing-test
  (describe
    "ask! transparency"
    (it
      "ask! uses provider-level responses-path, headers, pricing, context, and dynamic verbosity"
      (let [calls
            (atom [])

            router
            (svar/make-router [{:id :openai-codex
                                :api-key "sk-test"
                                :llm-headers {"chatgpt-account-id" "acct_123"}
                                :models [{:name "gpt-6.2-astra"}]}])

            answer-spec
            (svar/spec (svar/field svar/NAME
                                   :answer
                                   svar/TYPE
                                   svar/TYPE_STRING
                                   svar/CARDINALITY
                                   svar/CARDINALITY_ONE
                                   svar/DESCRIPTION
                                   "answer"))

            [provider model]
            (sut/select-provider router {:strategy :root})]

        (expect (= :openai-compatible-responses (:api-style provider)))
        (expect (= "/codex/responses" (:responses-path provider)))
        ;; Pricing now flows from models.dev catalog ⊕ overlay; catalog
        ;; contributes `:cache-read` so we assert overlay keys with select-keys.
        (expect (= {:input 8.00
                    :cached-input 0.40
                    :output 40.00
                    :input-over-272k 16.00
                    :cached-input-over-272k 0.80
                    :output-over-272k 60.00}
                   (select-keys (:pricing model)
                                [:input :cached-input :output :input-over-272k
                                 :cached-input-over-272k :output-over-272k])))
        (expect (= 272000 (:context model)))
        (with-redefs-fn {#'sut/http-post-stream!
                         (fn [url body headers _timeout-ms _ttft-timeout-ms _idle-timeout-ms
                              _delta-fn on-delta]
                           (swap! calls conj
                             {:url url :body body :headers headers :on-delta on-delta})
                           {:content "{\"answer\":\"ok\"}"
                            :reasoning nil
                            :api-usage {:input-tokens 10
                                        :output-tokens 5
                                        :total-tokens 15
                                        :input-tokens-details {:cache-read 7}}
                            :http-response {:url url :streaming? true :status 200}})}
          (fn []
            (let [result
                  (svar/ask! router
                             {:spec answer-spec
                              :messages [(svar/system "Return JSON.") (svar/user "Reply ok")]
                              :json-object-mode? true
                              :verbosity :high})

                  {:keys [url body headers]}
                  (first @calls)]

              (expect (= "ok" (get-in result [:result :answer])))
              (expect (= 7 (get-in result [:tokens :cached])))
              (expect (= "https://chatgpt.com/backend-api/codex/responses" url))
              (expect (= "acct_123" (get headers "chatgpt-account-id")))
              (expect (= "text/event-stream" (get headers "Accept")))
              (expect (= true (:stream body)))
              (expect (nil? (:max_tokens body)))
              (expect (= false (:store body)))
              (expect (= ["reasoning.encrypted_content"] (:include body)))
              ;; The model row adds the GPT-6 default effort to the provider's summary.
              (expect (= {:effort "medium" :summary "auto"} (:reasoning body)))
              ;; Codex accepts the Responses `text` envelope like Codex CLI.
              ;; The caller's `:verbosity :high` replaces the provider's `low`.
              (expect (= "high" (get-in body [:text :verbosity]))))))))
    (it
      "Copilot Responses requests reuse OpenAI reasoning and honor Copilot header overrides"
      (let [calls
            (atom [])

            router
            (svar/make-router
              [{:id :github-copilot
                :base-url "https://api.individual.githubcopilot.com/v1"
                :api-key "sk-test"
                ;; Transport fixture: independent limits from a live catalog.
                :models
                [{:name "gpt-5.5" :context 1050000 :input-limit 922000 :output-limit 128000}]}])

            answer-spec
            (svar/spec (svar/field svar/NAME
                                   :answer
                                   svar/TYPE
                                   svar/TYPE_STRING
                                   svar/CARDINALITY
                                   svar/CARDINALITY_ONE
                                   svar/DESCRIPTION
                                   "answer"))]

        (with-redefs-fn {#'sut/http-post-stream!
                         (fn [url body headers _timeout-ms _ttft-timeout-ms _idle-timeout-ms
                              _delta-fn _on-delta]
                           (swap! calls conj {:url url :body body :headers headers})
                           {:content "{\"answer\":\"ok\"}"
                            :reasoning nil
                            :api-usage {:input-tokens 10 :output-tokens 5 :total-tokens 15}
                            :http-response {:url url :streaming? true :status 200}})}
          (fn []
            (let [result
                  (svar/ask! router
                             {:spec answer-spec
                              :messages [(svar/system "Return JSON.") (svar/user "Reply ok")]
                              :reasoning :deep
                              :json-object-mode? true
                              :llm-headers {"X-Initiator" "agent"}})

                  {:keys [url body headers]}
                  (first @calls)]

              (expect (= "ok" (get-in result [:result :answer])))
              (expect (= "https://api.individual.githubcopilot.com/responses" url))
              (expect (= "vscode/1.100.0" (get headers "Editor-Version")))
              (expect (= "copilot-chat/0.26.7" (get headers "Editor-Plugin-Version")))
              (expect (= "vscode-chat" (get headers "Copilot-Integration-Id")))
              (expect (= "GitHubCopilotChat/0.26.7" (get headers "User-Agent")))
              (expect (= "agent" (get headers "X-Initiator")))
              (expect (= "conversation-edits" (get headers "Openai-Intent")))
              (expect (= "text/event-stream" (get headers "Accept")))
              (expect (= true (:stream body)))
              ;; `:deep` is the CEILING models.dev advertises for the model, not a
              ;; fixed rung: Copilot's gpt-5.5 row sells none/low/medium/high/xhigh,
              ;; so deep thinking asks for "xhigh". Pinning "high" here meant the
              ;; strongest level anyone could request was two rungs short.
              (expect (= {:effort "xhigh" :summary "detailed"} (:reasoning body)))
              (expect (= ["reasoning.encrypted_content"] (:include body))))))))
    (it
      "chat-completion sends Anthropic OAuth tokens with Claude Code headers and system identity"
      (let [seen
            (atom nil)

            messages
            [(svar/system "Follow project rules.") (svar/user "hi")]]

        (with-redefs-fn {#'sut/http-post! (fn [_url body headers _timeout-ms]
                                            (reset! seen {:body body :headers headers})
                                            {:parsed {:content [{:type "text" :text "ok"}]
                                                      :usage {:input_tokens 10 :output_tokens 1}}
                                             :raw-body "{}"
                                             :url "https://api.anthropic.com/v1/messages"
                                             :status 200})}
          (fn []
            (sut/chat-completion messages
                                 "claude-sonnet-4-5" "sk-ant-oat01-test"
                                 "https://api.anthropic.com/v1" {:api-style :anthropic})
            (let [{:keys [body headers]} @seen]
              (expect (= "Bearer sk-ant-oat01-test" (get headers "Authorization")))
              (expect (nil? (get headers "x-api-key")))
              (expect (str/includes? (get headers "anthropic-beta") "claude-code-20250219"))
              (expect (str/includes? (get headers "anthropic-beta") "oauth-2025-04-20"))
              ;; Anthropic rejects earlier CLI versions for coding-plan models.
              (expect (= "claude-cli/2.1.322" (get headers "user-agent")))
              (expect (= "cli" (get headers "x-app")))
              ;; Clean Claude Code identity — must NOT self-label as the
              ;; third-party SDK. An `(external, sdk-cli)` user-agent suffix and
              ;; an `x-anthropic-billing-header: cc_entrypoint=sdk-cli` were a
              ;; disproven "billing attribution" theory: a 2x2 header probe
              ;; against api.anthropic.com returned HTTP 200 with AND without
              ;; them, so they are unrecognised — and `sdk-cli` only advertises
              ;; the request AS the extra-usage-gated third-party path. Match
              ;; the official CLI / pi verbatim: neither header is sent.
              (expect (not (str/includes? (get headers "user-agent") "sdk-cli")))
              (expect (nil? (get headers "x-anthropic-billing-header")))
              (expect (= "You are Claude Code, Anthropic's official CLI for Claude."
                         (get-in body [:system 0 :text])))
              ;; Nothing else here is marked, so the identity block keeps the
              ;; auto-marker. A caller that places its OWN breakpoints gets this
              ;; block left bare — see the 4-slot / TTL-order regression below.
              (expect (= {:type "ephemeral"} (get-in body [:system 0 :cache_control])))
              (expect (= "Follow project rules." (get-in body [:system 1 :text])))
              (expect (= [{:role "user" :content "hi"}] (:messages body))))))))
    ;; Regression: two live Anthropic 400s, both caused by the injected Claude
    ;; Code identity block carrying a `cache_control` of its own —
    ;; "system.5.cache_control.ttl: a ttl='1h' cache_control block must not come
    ;; after a ttl='5m' cache_control block" and "A maximum of 4 blocks with
    ;; cache_control may be provided. Found 5."
    (it "chat-completion leaves the injected identity block unmarked when the caller marks"
        (let [seen
              (atom nil)

              messages
              [{:role "system"
                :content
                [{:type "text" :text "Follow project rules." :svar/cache true :svar/cache-ttl :1h}]}
               (svar/user "hi")]]

          (with-redefs-fn {#'sut/http-post! (fn [_url body headers _timeout-ms]
                                              (reset! seen {:body body :headers headers})
                                              {:parsed {:content [{:type "text" :text "ok"}]
                                                        :usage {:input_tokens 10 :output_tokens 1}}
                                               :raw-body "{}"
                                               :url "https://api.anthropic.com/v1/messages"
                                               :status 200})}
            (fn []
              (sut/chat-completion messages
                                   "claude-sonnet-4-5" "sk-ant-oat01-test"
                                   "https://api.anthropic.com/v1" {:api-style :anthropic})
              (let [{:keys [body headers]} @seen]
                (expect (= "You are Claude Code, Anthropic's official CLI for Claude."
                           (get-in body [:system 0 :text])))
                (expect (nil? (get-in body [:system 0 :cache_control])))
                (expect (= {:type "ephemeral" :ttl "1h"} (get-in body [:system 1 :cache_control])))
                (expect (= 1 (count (keep :cache_control (:system body)))))
                (expect (str/includes? (get headers "anthropic-beta")
                                       "extended-cache-ttl-2025-04-11")))))))
    (it "chat-completion adds GitHub Copilot dynamic headers without replacing static headers"
        (let [seen
              (atom nil)

              messages
              [(svar/user "hi")]]

          (with-redefs-fn {#'sut/http-post! (fn [_url _body headers _timeout-ms]
                                              (reset! seen headers)
                                              {:parsed {:choices [{:message {:content "ok"}}]}
                                               :raw-body "{}"
                                               :url "https://example.invalid/v1/chat/completions"
                                               :status 200})}
            (fn []
              (sut/chat-completion messages
                                   "gpt-4o" "sk-test"
                                   "https://example.invalid/v1" {:provider-id :github-copilot
                                                                 :llm-headers {"User-Agent"
                                                                               "VisCopilot/0.1"}})
              (expect (= "VisCopilot/0.1" (get @seen "User-Agent")))
              (expect (= "vscode/1.100.0" (get @seen "Editor-Version")))
              (expect (= "copilot-chat/0.26.7" (get @seen "Editor-Plugin-Version")))
              (expect (= "vscode-chat" (get @seen "Copilot-Integration-Id")))
              (expect (= "user" (get @seen "X-Initiator")))
              (expect (= "conversation-edits" (get @seen "Openai-Intent")))))))
    (it "chat-completion lets llm-headers override inferred Copilot X-Initiator"
        (let [seen
              (atom nil)

              messages
              [(svar/user "internal call")]]

          (with-redefs-fn {#'sut/http-post! (fn [_url _body headers _timeout-ms]
                                              (reset! seen headers)
                                              {:parsed {:choices [{:message {:content "ok"}}]}
                                               :raw-body "{}"
                                               :url "https://example.invalid/v1/chat/completions"
                                               :status 200})}
            (fn []
              (sut/chat-completion messages
                                   "gpt-4o" "sk-test"
                                   "https://example.invalid/v1" {:provider-id :github-copilot
                                                                 :llm-headers {"X-Initiator"
                                                                               "agent"}})
              (expect (= "agent" (get @seen "X-Initiator")))
              (expect (= "conversation-edits" (get @seen "Openai-Intent")))))))
    (it "chat-completion marks Copilot requests with prior assistant turns as agent initiated"
        (let [seen
              (atom nil)

              messages
              [(svar/user "first") {:role "assistant" :content "previous"} (svar/user "continue")]]

          (with-redefs-fn {#'sut/http-post! (fn [_url _body headers _timeout-ms]
                                              (reset! seen headers)
                                              {:parsed {:choices [{:message {:content "ok"}}]}
                                               :raw-body "{}"
                                               :url "https://example.invalid/v1/chat/completions"
                                               :status 200})}
            (fn []
              (sut/chat-completion messages
                                   "gpt-4o" "sk-test"
                                   "https://example.invalid/v1" {:provider-id :github-copilot})
              (expect (= "agent" (get @seen "X-Initiator")))))))
    (it "GitHub Copilot chat forces SSE streaming"
        (let [calls
              (atom [])

              messages
              [(svar/user "hi")]]

          (with-redefs-fn {#'sut/http-post-stream!
                           (fn [url body headers _timeout-ms _ttft-timeout-ms _idle-timeout-ms
                                _delta-fn on-delta]
                             (swap! calls conj
                               {:url url :body body :headers headers :on-delta on-delta})
                             {:content "ok"
                              :reasoning nil
                              :api-usage {}
                              :http-response {:url url :streaming? true :status 200}})}
            (fn []
              (let [result
                    (sut/chat-completion messages
                                         "gpt-4o" "sk-test"
                                         "https://api.individual.githubcopilot.com"
                                         {:provider-id :github-copilot
                                          :llm-headers {"User-Agent" "VisCopilot/0.1"}})

                    {:keys [url body headers on-delta]}
                    (first @calls)]

                (expect (= "ok" (:content result)))
                (expect (= "https://api.individual.githubcopilot.com/chat/completions" url))
                (expect (= true (:stream body)))
                (expect (ifn? on-delta))
                (expect (= "text/event-stream" (get headers "Accept"))))))))))

(defdescribe
  response-output-fallback-test
  (describe "responses-url"
            (it "rewrites chat-completions URLs and preserves existing responses URLs"
                (expect (= "https://example.invalid/v1/responses"
                           (sut/responses-url "https://example.invalid/v1/chat/completions")))
                (expect (= "https://chatgpt.com/backend-api/codex/responses"
                           (sut/responses-url "https://chatgpt.com/backend-api/codex"
                                              "/codex/responses")))
                (expect (= "https://chatgpt.com/backend-api/codex/responses"
                           (sut/responses-url "https://chatgpt.com/backend-api/codex/responses"
                                              "/codex/responses")))))
  (describe
    "non-stream response fallback"
    (it "responses transport extracts content + reasoning from terminal :output payload"
        (with-redefs-fn {#'sut/http-post!
                         (fn [_url _body _headers _timeout-ms]
                           {:parsed
                            {"output" [{"type" "reasoning" "summary" [{"text" "plan first"}]}
                                       {"type" "message"
                                        "content" [{"type" "output_text"
                                                    "text" "{\"answer\":\"ok\"}"}]}]
                             "usage" {"prompt_tokens" 11 "completion_tokens" 7 "total_tokens" 18}}
                            :raw-body "{}"
                            :url "https://example.invalid/v1/responses"
                            :status 200})}
          (fn []
            (let [result (sut/openai-responses-completion
                           {:model "test-model"
                            :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                           {:api-key "sk-test" :base-url "https://example.invalid/v1"})]
              (expect (= "{\"answer\":\"ok\"}" (:content result)))
              (expect (= "plan first" (:reasoning result)))
              (expect (= "plan first"
                         (get-in result [:provider-state :reasoning-items 0 :summary-text])))
              (expect (= 11 (get-in result [:api-usage :input-tokens])))
              (expect (= 200 (get-in result [:http-response :status]))))))))
  (describe
    "stream response fallback"
    (it
      "responses transport does not duplicate output_text.done after deltas"
      (let
        [stream
         (str
           "data: {\"type\":\"response.output_text.delta\",\"delta\":\"```clojure\\n\"}\n\n"
           "data: {\"type\":\"response.output_text.delta\",\"delta\":\"(answer \\\"4\\\")\\n```\"}\n\n"
           "data: {\"type\":\"response.output_text.done\",\"text\":\"```clojure\\n(answer \\\"4\\\")\\n```\"}\n\n"
           "data: [DONE]\n\n")]
        (with-redefs [http/post (fn [_url _opts]
                                  {:status 200
                                   :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
          (let [result (sut/openai-responses-completion
                         {:model "test-model"
                          :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                         {:api-key "sk-test"
                          :base-url "https://example.invalid/v1"
                          :responses-path "/codex/responses"})]
            (expect (= "```clojure\n(answer \"4\")\n```" (:content result)))))))
    (it "responses transport arms the caller's stream watchdogs"
        (let [seen
              (atom {})

              stream
              (str "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n"
                   "data: [DONE]\n\n")]

          (with-redefs [http/post (fn [_url _opts]
                                    (reset! seen {:semantic sut/*stream-semantic-timeout-ms*
                                                  :first-byte sut/*stream-first-byte-timeout-ms*})
                                    {:status 200
                                     :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
            (let [request {:model "test-model"
                           :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                  result (sut/openai-responses-completion request
                                                          {:api-key "sk-test"
                                                           :base-url "https://example.invalid/v1"
                                                           :responses-path "/codex/responses"
                                                           :first-byte-timeout-ms 75
                                                           :semantic-timeout-ms 50})]

              (expect (= "ok" (:content result)))
              (expect (= {:semantic 50 :first-byte 75} @seen))
              (sut/openai-responses-completion request
                                               {:api-key "sk-test"
                                                :base-url "https://example.invalid/v1"
                                                :responses-path "/codex/responses"
                                                :first-byte-timeout-ms nil})
              (expect (nil? (:first-byte @seen)))))))
    (it
      "profiles stream progress without counting heartbeats as progress"
      ;; The semantic deadline is a HEURISTIC constant and nothing in the logs
      ;; carried the distribution to tune it against. Record time-to-first
      ;; progress, the longest silence and the phase it fell in - and never let
      ;; a keepalive count as progress, or this telemetry lies exactly the way
      ;; the transport idle timeout it supplements did.
      (let
        [stream
         (str
           "data: {\"type\":\"response.in_progress\",\"response\":{\"status\":\"in_progress\"}}\n\n"
           "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"plan\"}\n\n"
           "data: {\"type\":\"response.in_progress\",\"response\":{\"status\":\"in_progress\"}}\n\n"
           "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n"
           "data: [DONE]\n\n")]
        (with-redefs [http/post (fn [_url _opts]
                                  {:status 200
                                   :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
          (let [result (sut/openai-responses-completion
                         {:model "test-model"
                          :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                         {:api-key "sk-test"
                          :base-url "https://example.invalid/v1"
                          :responses-path "/codex/responses"})
                progress (get-in result [:stream-finalization :progress])]

            (expect (= "ok" (:content result)))
            (expect (= 2 (:semantic-events progress)))
            (expect (= 2 (:quiet-events progress)))
            (expect (contains? #{:pre-first-token :reasoning :text} (:max-gap-phase progress)))
            (expect (nat-int? (:ttft-ms progress)))
            (expect (nat-int? (:max-gap-ms progress)))))))
    ;; Regression, vis session 907a20a8-877c-4395-9cba-1450317dbd38: the silence that FIRED
    ;; the watchdog was still open, so a stream killed after 240 000 ms of quiet
    ;; reported `:max-gap-ms 6175` — its last HEALTHY pause. The telemetry that exists
    ;; to tune the deadline was structurally blind to the deadline being hit.
    (it "counts the silence still open when the profile is read"
        (let [monitor ((ns-resolve 'com.blockether.svar.internal.llm 'stream-progress-monitor)
                        {:content-acc (StringBuilder.)
                         :reasoning-acc (StringBuilder.)
                         :tool-args-acc (StringBuilder.)})]
          ((:observe! monitor) true)
          (Thread/sleep 40)
          (let [profile ((:profile monitor))]
            (expect (<= 30 (long (:max-gap-ms profile))))
            (expect (= 1 (:semantic-events profile)))
            (expect (= :pre-first-token (:max-gap-phase profile))))))
    ;; Regression, vis session 0e8070d8: a turn waited 89 s for its first token and the
    ;; profile could not tell an upstream that held the request before its headers from
    ;; an open stream that sent nothing, and it carried no upstream id to report.
    (it
      "tells a wait for response headers from a silent open stream"
      (let [stream
            "data: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\ndata: [DONE]\n\n"

            run
            (fn [{:keys [headers-delay-ms body-delay-ms]}]
              (with-redefs [http/post (fn [_url _opts]
                                        (Thread/sleep (long headers-delay-ms))
                                        {:status 200
                                         :headers {"request-id" "req_test"}
                                         :body (let [delayed? (atom false)
                                                     in (ByteArrayInputStream.
                                                          (.getBytes ^String stream "UTF-8"))]

                                                 (proxy [java.io.InputStream] []
                                                   (read
                                                     ([] (.read in))
                                                     ([^bytes buf off len]
                                                      (when (compare-and-set! delayed? false true)
                                                        (Thread/sleep (long body-delay-ms)))
                                                      (.read in buf (int off) (int len))))))})]
                (get-in (sut/openai-responses-completion
                          {:model "test-model"
                           :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                          {:api-key "sk-test"
                           :base-url "https://example.invalid/v1"
                           :responses-path "/codex/responses"})
                        [:stream-finalization :progress])))

            held-upstream
            (run {:headers-delay-ms 300 :body-delay-ms 0})

            silent-stream
            (run {:headers-delay-ms 0 :body-delay-ms 300})]

        (expect (= "req_test" (:request-id held-upstream)))
        (expect (<= 300 (long (:headers-ms held-upstream))))
        (expect (> 150 (long (:headers-ms silent-stream))))
        (expect (<= 300 (long (:ttft-ms silent-stream))))))
    (it
      "responses heartbeats cannot postpone the semantic deadline"
      (let
        [heartbeat
         (.getBytes
           "data: {\"type\":\"response.in_progress\",\"response\":{\"status\":\"in_progress\"}}\n\n"
           "UTF-8")

         closed?
         (atom false)

         body
         (proxy [java.io.InputStream] []
           (read
             ([] -1)
             ([^bytes buf off len]
              (if @closed?
                -1
                (do (Thread/sleep 10)
                    (let [n (min (int len) (alength heartbeat))]
                      (System/arraycopy heartbeat 0 buf off n)
                      n)))))
           (close [] (reset! closed? true)))]

        (with-redefs [http/post (fn [_url _opts]
                                  {:status 200 :body body})]
          (let [error (try (sut/openai-responses-completion
                             {:model "test-model"
                              :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                             {:api-key "sk-test"
                              :base-url "https://example.invalid/v1"
                              :responses-path "/codex/responses"
                              :idle-timeout-ms 1000
                              :semantic-timeout-ms 50})
                           nil
                           (catch Exception e e))]
            (expect (= :svar.core/stream-semantic-timeout (:type (ex-data error))))
            (expect (true? (:safe-to-restart? (ex-data error))))
            (expect (zero? (:tool-args-acc-len (ex-data error))))
            (expect (true? @closed?))))))
    (it
      "responses transport backfills terminal reasoning without duplicating prior content"
      (let
        [events
         (atom [])

         stream
         (str
           "data: {\"type\":\"response.output_text.delta\",\"delta\":\"(def x 1)\"}\n\n"
           "data: {\"type\":\"response.completed\",\"response\":{\"output\":[{\"type\":\"reasoning\",\"summary\":[{\"text\":\"plan first\"}]},{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"(def x 1)\"}]}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":4,\"total_tokens\":9}}}\n\n"
           "data: [DONE]\n\n")]

        (with-redefs [http/post (fn [_url _opts]
                                  {:status 200
                                   :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
          (let [result (sut/openai-responses-completion
                         {:model "test-model"
                          :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                         {:api-key "sk-test"
                          :base-url "https://example.invalid/v1"
                          :on-chunk #(swap! events conj %)})]
            (expect (= "(def x 1)" (:content result)))
            (expect (= "plan first" (:reasoning result)))
            (expect (= 5 (get-in result [:api-usage :input-tokens])))
            (expect (= "(def x 1)" (:content (first @events))))
            (expect (nil? (:reasoning (first @events))))
            (expect (= "plan first" (:reasoning (second @events))))
            (expect (= "(def x 1)" (:content (second @events))))))))
    (it
      "responses transport backfills reasoning from output_item.done summaries"
      (let
        [events
         (atom [])

         stream
         (str
           "data: {\"type\":\"response.output_item.added\",\"item\":{\"type\":\"reasoning\",\"summary\":[]}}\n\n"
           "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"reasoning\",\"summary\":[{\"type\":\"summary_text\",\"text\":\"plan first\"}]}}\n\n"
           "data: {\"type\":\"response.output_text.delta\",\"delta\":\"(def x 1)\"}\n\n"
           "data: [DONE]\n\n")]

        (with-redefs [http/post (fn [_url _opts]
                                  {:status 200
                                   :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
          (let [result (sut/openai-responses-completion
                         {:model "test-model"
                          :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                         {:api-key "sk-test"
                          :base-url "https://example.invalid/v1"
                          :on-chunk #(swap! events conj %)})]
            (expect (= "(def x 1)" (:content result)))
            (expect (= "plan first" (:reasoning result)))
            (expect (= "plan first"
                       (get-in result [:provider-state :reasoning-items 0 :summary-text])))
            (expect (= "plan first" (:reasoning (second @events))))))))
    (it "responses transport preserves Pi-style raw reasoning item signature for replay"
        (let [raw-item
              {"type" "reasoning"
               "id" "rs_123"
               "status" "completed"
               "summary" [{"type" "summary_text" "text" "plan first"}]
               "encrypted_content" "ciphertext"
               "phase" "commentary"}

              stream
              (str "data: "
                   (json/write-json-str {:type "response.output_item.done" :item raw-item})
                   "\n\n"
                   "data: {\"type\":\"response.output_text.delta\",\"delta\":\"(def x 1)\"}\n\n"
                   "data: [DONE]\n\n")]

          (with-redefs [http/post (fn [_url _opts]
                                    {:status 200
                                     :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
            (let [result (sut/openai-responses-completion
                           {:model "test-model"
                            :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                           {:api-key "sk-test"
                            :base-url "https://example.invalid/v1"
                            :on-chunk (constantly nil)})]
              (expect (= raw-item
                         (get-in result [:provider-state :reasoning-items 0 :raw-item])))))))
    (it
      "responses transport reconstructs streamed summary into raw reasoning item when done omits it"
      (let
        [stream
         (str
           "data: {\"type\":\"response.output_item.added\",\"item\":{\"type\":\"reasoning\",\"id\":\"rs_123\",\"summary\":[]}}\n\n"
           "data: {\"type\":\"response.reasoning_summary_part.added\",\"part\":{\"type\":\"summary_text\",\"text\":\"\"}}\n\n"
           "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"plan\"}\n\n"
           "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\" first\"}\n\n"
           "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"reasoning\",\"id\":\"rs_123\",\"encrypted_content\":\"ciphertext\"}}\n\n"
           "data: {\"type\":\"response.output_text.delta\",\"delta\":\"(def x 1)\"}\n\n"
           "data: [DONE]\n\n")]
        (with-redefs [http/post (fn [_url _opts]
                                  {:status 200
                                   :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
          (let [result (sut/openai-responses-completion
                         {:model "test-model"
                          :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                         {:api-key "sk-test"
                          :base-url "https://example.invalid/v1"
                          :on-chunk (constantly nil)})]
            (expect (= "plan first" (:reasoning result)))
            (expect (= "plan first"
                       (get-in result [:provider-state :reasoning-items 0 :summary-text])))
            (expect (= [{"type" "summary_text" "text" "plan first"}]
                       (get-in result
                               [:provider-state :reasoning-items 0 :raw-item "summary"])))))))
    (it
      "responses transport separates multiple streamed reasoning summary parts"
      (let
        [events
         (atom [])

         stream
         (str
           "data: {\"type\":\"response.output_item.added\",\"item\":{\"type\":\"reasoning\",\"id\":\"rs_123\",\"summary\":[]}}\n\n"
           "data: {\"type\":\"response.reasoning_summary_part.added\",\"part\":{\"type\":\"summary_text\",\"text\":\"\"}}\n\n"
           "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"**First**\"}\n\n"
           "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"\\n\\nOne.\"}\n\n"
           "data: {\"type\":\"response.reasoning_summary_part.added\",\"part\":{\"type\":\"summary_text\",\"text\":\"\"}}\n\n"
           "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"**Second**\"}\n\n"
           "data: {\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"\\n\\nTwo.\"}\n\n"
           "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"reasoning\",\"id\":\"rs_123\",\"encrypted_content\":\"ciphertext\"}}\n\n"
           "data: {\"type\":\"response.output_text.delta\",\"delta\":\"(def x 1)\"}\n\n"
           "data: [DONE]\n\n")]

        (with-redefs [http/post (fn [_url _opts]
                                  {:status 200
                                   :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
          (let [result (sut/openai-responses-completion
                         {:model "test-model"
                          :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                         {:api-key "sk-test"
                          :base-url "https://example.invalid/v1"
                          :on-chunk #(swap! events conj %)})]
            (expect (= "**First**\n\nOne.\n\n**Second**\n\nTwo." (:reasoning result)))
            (expect (= "**First**\n\nOne.\n\n**Second**\n\nTwo."
                       (get-in result [:provider-state :reasoning-items 0 :summary-text])))
            (expect (= (:reasoning result) (:reasoning (last @events))))))))
    (it
      "responses transport stores encrypted-only reasoning only in provider-state"
      (let
        [events
         (atom [])

         stream
         (str
           "data: {\"type\":\"response.output_item.done\",\"item\":{\"type\":\"reasoning\",\"summary\":[],\"encrypted_content\":\"ciphertext\"}}\n\n"
           "data: {\"type\":\"response.output_text.delta\",\"delta\":\"(def x 1)\"}\n\n"
           "data: [DONE]\n\n")]

        (with-redefs [http/post (fn [_url _opts]
                                  {:status 200
                                   :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
          (let [result (sut/openai-responses-completion
                         {:model "test-model"
                          :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                         {:api-key "sk-test"
                          :base-url "https://example.invalid/v1"
                          :on-chunk #(swap! events conj %)})]
            (expect (= "(def x 1)" (:content result)))
            (expect (nil? (:reasoning result)))
            (expect (= "ciphertext"
                       (get-in result [:provider-state :reasoning-items 0 :encrypted-content])))
            (expect (nil? (:reasoning (first @events))))))))
    (it "responses transport preserves whitespace-only reasoning deltas like content deltas"
        (let [events
              (atom [])

              stream
              (str "data: {\"type\":\"response.output_text.delta\",\"delta\":\"pass\"}\n\n"
                   "data: {\"type\":\"response.output_text.delta\",\"delta\":\" \"}\n\n"
                   "data: {\"type\":\"response.output_text.delta\",\"delta\":\"2\"}\n\n"
                   "data: {\"type\":\"response.reasoning.delta\",\"delta\":\"passes\"}\n\n"
                   "data: {\"type\":\"response.reasoning.delta\",\"delta\":\" \"}\n\n"
                   "data: {\"type\":\"response.reasoning.delta\",\"delta\":\"I continue\"}\n\n"
                   "data: [DONE]\n\n")]

          (with-redefs [http/post (fn [_url _opts]
                                    {:status 200
                                     :body (ByteArrayInputStream. (.getBytes stream "UTF-8"))})]
            (let [result (sut/openai-responses-completion
                           {:model "test-model"
                            :input [{:role "user" :content [{:type "input_text" :text "hi"}]}]}
                           {:api-key "sk-test"
                            :base-url "https://example.invalid/v1"
                            :on-chunk #(swap! events conj %)})]
              (expect (= "pass 2" (:content result)))
              (expect (= "passes I continue" (:reasoning result)))
              (expect (= "pass 2" (:content (last @events))))
              (expect (= "passes I continue" (:reasoning (last @events))))))))))

(defdescribe
  http-error-message-test
  ;; Vis conv c8dc39b1: babashka's HttpClient surfaced a low-level
  ;; exception with nil message, svar piped that straight into
  ;; anomaly/fault!, and downstream observers saw the unhelpful
  ;; `ExceptionInfo: null` trace with `:com.blockether.anomaly.core/message nil`.
  ;; `http-error-message` synthesises a usable message from whatever
  ;; signal IS available so the final ex-info message is never nil.
  (let [fmt @(ns-resolve 'com.blockether.svar.internal.llm 'http-error-message)]
    (describe "http-error-message"
              (it "prefers the direct ex-message when set"
                  (let [e (ex-info "real boom" {})]
                    (expect (= "real boom" (fmt e)))))
              (it "skips blank direct messages and falls back to ex-cause's message"
                  (let [cause (Exception. "cause says it")
                        e (ex-info "" {} cause)]

                    (expect (= "cause says it" (fmt e)))))
              (it "synthesises HTTP <status> at <url> from ex-data when neither message is set"
                  (let [e (ex-info nil {:status 503 :url "https://api.anthropic.com/v1/messages"})]
                    (expect (= "HTTP 503 at https://api.anthropic.com/v1/messages" (fmt e)))))
              (it "uses just the status when url is absent"
                  (let [e (ex-info nil {:status 429})]
                    (expect (= "HTTP 429" (fmt e)))))
              (it "uses just the url when status is absent"
                  (let [e (ex-info nil {:url "https://x.invalid/y"})]
                    (expect (= "request to https://x.invalid/y failed" (fmt e)))))
              (it "falls back to the exception class name when nothing else helps"
                  (let [e (Exception.)]
                    (expect (= "java.lang.Exception" (fmt e))))))))

(defdescribe
  lmstudio-models-shape-test
  "Local-provider context detection: LM Studio's native /api/v0/models
   reports context length the OpenAI-compatible /v1/models omits."
  (describe
    "models-endpoint-url"
    (it ":models-base :host hangs path off host root, not the /v1 chat base"
        (expect (= "http://localhost:1234/api/v0/models"
                   ((var-get #'sut/models-endpoint-url)
                     "http://localhost:1234/v1"
                     :host
                     "/api/v0/models"))))
    (it "default base appends path to chat base-url (unchanged behavior)"
        (expect
          (= "https://api.openai.com/v1/models"
             ((var-get #'sut/models-endpoint-url) "https://api.openai.com/v1" nil "/models")))))
  (describe "enrich-lmstudio-model"
            (it "prefers loaded_context_length over max_context_length"
                (let [m ((var-get #'sut/enrich-lmstudio-model)
                          {"id" "m"
                           "max_context_length" 262144
                           "loaded_context_length" 16384
                           "state" "loaded"})]
                  (expect (= 16384 (:context m)))
                  (expect (true? (:loaded? m)))))
            (it "falls back to max_context_length when not loaded"
                (let [m ((var-get #'sut/enrich-lmstudio-model)
                          {"id" "m" "max_context_length" 131072 "state" "not-loaded"})]
                  (expect (= 131072 (:context m)))
                  (expect (false? (:loaded? m)))))
            (it "surfaces tool_use capability"
                (expect (true? (:tool-call? ((var-get #'sut/enrich-lmstudio-model)
                                              {"id" "m" "capabilities" ["tool_use"]})))))
            (it "surfaces the vision capability a locally served model advertises"
                ;; A local runtime is invisible to models.dev, so this array is the only
                ;; evidence the model in front of the user can read an image.
                (expect (true? (:vision? ((var-get #'sut/enrich-lmstudio-model)
                                           {"id" "m" "capabilities" ["tool_use" "vision"]}))))
                (expect (nil? (:vision? ((var-get #'sut/enrich-lmstudio-model)
                                          {"id" "m" "capabilities" ["tool_use"]})))))
            (it "leaves models without context fields untouched"
                (let [m ((var-get #'sut/enrich-lmstudio-model) {"id" "m"})]
                  (expect (nil? (:context m)))
                  (expect (nil? (:tool-call? m))))))
  (describe "shape-models"
            (it "applies :lmstudio shaping"
                (expect (= 8192
                           (-> ((var-get #'sut/shape-models)
                                 :lmstudio
                                 [{"id" "m" "max_context_length" 8192}])
                               first
                               :context))))))

(defdescribe
  routed-context-limit-flow-test
  "Routed model's real :context must reach the pre-flight context check, not
   just the output-budget path. Regression: LM Studio models overflowed at the
   8192 default because check-context-limit re-derived from the static catalog."
  (let [inject
        (var-get #'sut/inject-routed-params)

        resolve-opts
        (var-get #'sut/resolve-opts)

        sut-router-default
        @(requiring-resolve 'com.blockether.svar.internal.router/DEFAULT_CONTEXT_LIMIT)]

    (describe "inject-routed-params forwards :context"
              (it "carries the model-map's :context into opts"
                  (expect (= 262144
                             (:context (inject {} {:id :lmstudio} {:name "m" :context 262144}))))))
    (describe "resolve-opts context-limits"
              (it "prefers an explicit :context over the static catalog default"
                  (let [resolved (resolve-opts {}
                                               {:model "m" :provider-id :lmstudio :context 262144})]
                    (expect (= 262144 (get (:context-limits resolved) "m")))))
              (it "falls back to DEFAULT_CONTEXT_LIMIT for an unknown local model"
                  (let [resolved (resolve-opts {} {:model "m" :provider-id :lmstudio})]
                    (expect (= sut-router-default (get (:context-limits resolved) "m"))))))))

(defdescribe
  astra-catalog-budgets-test
  ;; Regression: the pre-catalog Astra overlay pinned Copilot to 272K input,
  ;; omitted the output ceiling and advertised an unsupported ultra effort.
  (it "resolves provider-specific Astra limits through routed pre-flight and output budgets"
      (doseq [[provider-id model-name input-budget output-budget pricing]
              [[:github-copilot "gpt-6-astra" 922000 128000
                {:input 10.0 :output 50.0 :cached-input 1.0}]
               [:openai-codex "gpt-6.2-astra" 272000 68000
                {:input 8.0 :output 40.0 :cached-input 0.4}]]]
        (let [provider (router/normalize-provider
                         0
                         {:id provider-id :api-key "test" :models [{:name model-name}]})
              model (first (:models provider))
              opts (#'sut/inject-routed-params {} provider model)
              resolved (#'sut/resolve-opts {} opts)
              check-opts {:context-limits (:context-limits resolved) :input-tokens input-budget}]

          (expect (= input-budget (:context model) (:input-limit model) (:context opts)))
          (expect (= 128000 (:output-limit model)))
          (expect (= output-budget (get-in opts [:extra-body :max_tokens])))
          (expect (= [{:type "effort" :values ["low" "medium" "high" "xhigh" "max"]}]
                     (:reasoning-options model)))
          (expect (= pricing (select-keys (:pricing model) [:input :output :cached-input])))
          (expect (:ok? (router/check-context-limit model-name [] check-opts)))
          (expect (not (:ok? (router/check-context-limit model-name
                                                         []
                                                         (update check-opts :input-tokens inc)))))
          (when (= :github-copilot provider-id)
            (expect (= :openai-compatible-responses (:api-style opts)))
            (expect (= {:store false
                        :include ["reasoning.encrypted_content"]
                        :reasoning {:effort "medium" :summary "detailed"}}
                       (select-keys (:extra-body opts) [:store :include :reasoning]))))))))

(defdescribe
  gpt6-sol-luna-budgets-test
  (it
    "routes Sol and Luna with explicit input/output budgets and Responses replay"
    (doseq [model-name
            ["gpt-6-sol" "gpt-6-luna" "gpt-6.1-sol" "gpt-6.2-sol"]

            [provider-id input-budget output-budget]
            [[:openai 922000 128000] [:openai-codex 500000 125000] [:github-copilot 922000 128000]]

            ;; ChatGPT (Codex) serves GPT-6.2 and later only.
            :when (or (not= :openai-codex provider-id) (= "gpt-6.2-sol" model-name))]

      (let [provider
            (router/normalize-provider
              0
              {:id provider-id :api-key "test" :models [{:name model-name}]})

            model
            (first (:models provider))

            opts
            (#'sut/inject-routed-params {} provider model)

            resolved
            (#'sut/resolve-opts {} opts)

            check-opts
            {:context-limits (:context-limits resolved) :input-tokens input-budget}

            efforts
            (cond-> ["low" "medium" "high" "xhigh" "max"]
              ;; GPT-6.1 Sol and later drop `none` on every surface.
              (not (contains? #{"gpt-6.1-sol" "gpt-6.2-sol"} model-name))
              (->> (into ["none"])))]

        (expect (= input-budget (:context model) (:input-limit model) (:context opts)))
        (expect (= 128000 (:output-limit model)))
        (expect (= output-budget (get-in opts [:extra-body :max_tokens])))
        (expect (= :openai-compatible-responses (:api-style opts)))
        (expect (= :openai-effort (:reasoning-style model)))
        (expect (= [{:type "effort" :values efforts}] (:reasoning-options model)))
        (expect (= #{:chat :vision} (:capabilities model)))
        (expect (:tool-call? model))
        (expect (= {:store false
                    :include ["reasoning.encrypted_content"]
                    :reasoning {:effort "medium" :summary "auto"}}
                   (select-keys (:extra-body opts) [:store :include :reasoning])))
        (expect (:ok? (router/check-context-limit model-name [] check-opts)))
        (expect (not (:ok? (router/check-context-limit model-name
                                                       []
                                                       (update check-opts :input-tokens inc)))))
        (doseq [effort ["low" "high" "max"]]
          (expect (= effort
                     (get-in (#'sut/inject-routed-params {:reasoning-effort effort} provider model)
                             [:extra-body :reasoning_effort]))))
        (doseq [effort efforts]
          (expect (= effort
                     (get-in (#'sut/inject-routed-params
                              {:extra-body {:reasoning {:effort effort}}}
                              provider
                              model)
                             [:extra-body :reasoning :effort]))))))))

(defdescribe routed-provider-native-reasoning-effort-test
             (let [inject
                   (var-get #'sut/inject-routed-params)

                   provider
                   {:id :zai-coding-plan :api-style :anthropic}

                   model
                   {:name "glm-5.2"
                    :context 1000000
                    :reasoning? true
                    :reasoning-style :zai-effort
                    :reasoning-options [{:type "effort" :values ["high" "max"]}]}]

               (it "injects exact high/max bodies"
                   (doseq [effort ["high" "max"]]
                     (let [body (:extra-body (inject {:reasoning-effort effort} provider model))]
                       (expect (= effort (:reasoning_effort body)))
                       (expect (= {:type "enabled"} (:thinking body))))))
               (it "raw effort bypasses abstract translation when both are supplied"
                   (let [body (:extra-body
                                (inject {:reasoning :low :reasoning-effort "max"} provider model))]
                     (expect (= "max" (:reasoning_effort body)))
                     (expect (= {:type "enabled"} (:thinking body)))))
               (it "consumes both public reasoning controls before the wire primitive"
                   (let [opts (inject {:reasoning :deep :reasoning-effort "high"} provider model)]
                     (expect (not (contains? opts :reasoning)))
                     (expect (not (contains? opts :reasoning-effort)))))))

(defdescribe
  routed-preferred-reasoning-effort-test
  (let [inject
        (var-get #'sut/inject-routed-params)

        provider
        {:id :zai-coding-plan :api-style :anthropic}

        model
        {:name "glm-5.2"
         :context 1000000
         :reasoning? true
         :reasoning-style :zai-effort
         :reasoning-options [{:type "effort" :values ["high" "max"]}]}

        binary
        {:name "glm-5.1" :context 200000 :reasoning? true :reasoning-style :zai-thinking}

        effort
        (fn [opts m]
          (get-in (inject opts provider m) [:extra-body :reasoning_effort]))]

    (it "sends a rung that the model offers unchanged"
        (expect (= "max" (effort {:preferred-reasoning-effort "max"} model))))
    (it "sends the nearest offered rung for a rung that the model lacks"
        (expect (= "high" (effort {:preferred-reasoning-effort "xhigh"} model)))
        (expect (= "high" (effort {:preferred-reasoning-effort "low"} model))))
    (it "keeps the abstract level on a model that offers no rung"
        (let [body (:extra-body
                     (inject {:reasoning :deep :preferred-reasoning-effort "max"} provider binary))]
          (expect (nil? (:reasoning_effort body)))
          (expect (= {:type "enabled"} (:thinking body)))))
    (it "lets an exact effort win"
        (expect (= "high"
                   (effort {:reasoning-effort "high" :preferred-reasoning-effort "max"} model))))
    (it "consumes the preference before the wire primitive"
        (expect (not (contains? (inject {:preferred-reasoning-effort "max"} provider model)
                                :preferred-reasoning-effort))))))

(defdescribe
  routed-thinking-display-test
  (let [inject
        (var-get #'sut/inject-routed-params)

        provider
        {:id :anthropic :api-style :anthropic}

        model
        {:name "claude-opus-5"
         :context 1000000
         :reasoning? true
         :reasoning-style :anthropic-thinking
         :reasoning-options [{:type "effort" :values ["low" "medium" "high" "max"]}]}

        display
        (fn [opts]
          (get-in (inject opts provider model) [:extra-body :thinking :display]))]

    (it "sends the summary unless the caller turns it off"
        (expect (= "summarized" (display {})))
        (expect (= "summarized" (display {:reasoning :deep})))
        (expect (= "omitted" (display {:thinking-display "omitted"})))
        (expect (= "omitted" (display {:reasoning :deep :thinking-display :omitted}))))
    (it "applies to the exact provider-native effort too"
        (let [body (:extra-body
                     (inject {:reasoning-effort "max" :thinking-display "omitted"} provider model))]
          (expect (= {:type "adaptive" :display "omitted"} (:thinking body)))
          (expect (= {:effort "max"} (:output_config body)))))
    (it "lets an explicit :thinking in :extra-body win"
        (expect (= "summarized"
                   (display {:thinking-display "omitted"
                             :extra-body {:thinking {:type "adaptive" :display "summarized"}}}))))
    (it "consumes the opt before the wire primitive"
        (expect (not (contains? (inject {:thinking-display "omitted"} provider model)
                                :thinking-display))))))

(defdescribe
  reasoning-content-echo-provenance-test
  "openai-chat reasoning_content echo: the :thinking-signature slot rides
   the wire ONLY when it IS the reasoning text (z.ai capture shape,
   signature == thinking). Foreign-born signatures are opaque payloads —
   Anthropic's HMAC base64 leaked as visible 'reasoning' when a provider
   fallback re-routed Anthropic blocks to GLM (the blob echoed back as
   reasoning_content and rendered as thinking in the client)."
  (let [build
        (var-get #'sut/build-request-body)

        msg
        (fn [blocks]
          [{:role "assistant" :content blocks} {:role "user" :content "next"}])

        rc-of
        (fn [body]
          (-> body
              :messages
              first
              :reasoning_content))]

    (it "z.ai-born block (signature == thinking) echoes verbatim"
        (let [body (build (msg [{:type "thinking"
                                 :thinking "step by step"
                                 :thinking-signature "step by step"
                                 :redacted? false} {:type "text" :text "answer"}])
                          "glm-5")]
          (expect (= "step by step" (rc-of body)))))
    (it "Anthropic-born block (opaque HMAC signature) echoes the THINKING text, never the signature"
        (let [hmac
              "CAIS9AkKYggOGAIqQFAKE-not-prose-claude-fable-5-thinking-hmac"

              body
              (build (msg [{:type "thinking"
                            :thinking "real visible reasoning"
                            :thinking-signature hmac
                            :redacted? false} {:type "text" :text "answer"}])
                     "glm-5")

              rc
              (rc-of body)]

          (expect (= "real visible reasoning" rc))
          (expect (not (str/includes? (str body) hmac)))))
    (it "Anthropic redacted block (encrypted data) is dropped from a foreign wire entirely"
        (let [body (build (msg [{:type "thinking"
                                 :thinking ""
                                 :thinking-signature "ENCRYPTED-REDACTED-PAYLOAD"
                                 :redacted? true} {:type "text" :text "answer"}])
                          "glm-5")]
          (expect (nil? (rc-of body)))
          (expect (not (str/includes? (str body) "ENCRYPTED-REDACTED-PAYLOAD")))))
    (it "empty-thinking Anthropic block (redact-thinking shape) contributes nothing"
        (let [body (build (msg [{:type "thinking"
                                 :thinking ""
                                 :thinking-signature "CAISfakeHMAC"
                                 :redacted? false} {:type "text" :text "answer"}])
                          "glm-5")]
          (expect (nil? (rc-of body)))))))

(defdescribe
  anthropic-stream-finish-reason-test
  "Anthropic message_delta carries the stop reason under [:delta :stop_reason];
   before this, every Anthropic stream finalized with finish-reason nil and a
   max_tokens truncation looked identical to a clean end_turn."
  (let [finish (var-get #'sut/stream-finish-reason)]
    (it "reads stop_reason from an Anthropic message_delta"
        (expect (= "end_turn"
                   (finish {"type" "message_delta"
                            "delta" {"stop_reason" "end_turn" "stop_sequence" nil}
                            "usage" {"output_tokens" 42}})))
        (expect (= "max_tokens"
                   (finish {"type" "message_delta" "delta" {"stop_reason" "max_tokens"}}))))
    (it "OpenAI chat shape still wins its own field"
        (expect (= "stop" (finish {"choices" [{"finish_reason" "stop"}]}))))))

(defdescribe
  stream-semantic-event-test
  "Status-only Responses events prove transport liveness, not model progress.
   They must not postpone the semantic watchdog indefinitely."
  (let [semantic?
        (var-get #'sut/stream-semantic-event?)

        extract
        (var-get #'sut/extract-stream-delta)

        classify
        (fn [event]
          (let [{:keys [content-delta reasoning-delta] :as extracted} (extract event)]
            (semantic? event extracted content-delta reasoning-delta)))]

    (it "ignores transport and nonterminal lifecycle events"
        (expect (= {"ping" false
                    "heartbeat" false
                    "response.created" false
                    "response.in_progress" false
                    "response.queued" false
                    "provider.status" false}
                   (into {}
                         (map (fn [event]
                                [(get event "type") (classify event)]))
                         [{"type" "ping"} {"type" "heartbeat"}
                          {"type" "response.created" "response" {"status" "in_progress"}}
                          {"type" "response.in_progress" "response" {"status" "in_progress"}}
                          {"type" "response.queued" "response" {"status" "queued"}}
                          {"type" "provider.status" "status" "running"}]))))
    (it "still recognizes model output and terminal progress"
        (expect (= {"response.output_text.delta" true
                    "response.reasoning_summary_text.delta" true
                    "response.output_item.added" true
                    "response.completed" true
                    "message_start" true}
                   (into {}
                         (map (fn [event]
                                [(get event "type") (classify event)]))
                         [{"type" "response.output_text.delta" "delta" "x"}
                          {"type" "response.reasoning_summary_text.delta" "delta" "plan"}
                          {"type" "response.output_item.added"
                           "item" {"type" "reasoning" "summary" []}}
                          {"type" "response.completed" "response" {"status" "completed"}}
                          {"type" "message_start"}]))))))

(defn- paced-sse-body
  "SSE body that serves one event every `pace-ms`, as a live provider does."
  [events pace-ms]
  (let [pending
        (atom (seq events))

        current
        (atom nil)

        closed?
        (atom false)]

    (proxy [java.io.InputStream] []
      (read
        ([] -1)
        ([^bytes buf off len]
         (if @closed?
           -1
           (let [^ByteArrayInputStream in
                 (or (when-let [^ByteArrayInputStream open @current]
                       (when (pos? (.available open)) open))
                     (when-let [[event & more] @pending]
                       (Thread/sleep (long pace-ms))
                       (reset! pending more)
                       (reset! current (ByteArrayInputStream. (.getBytes ^String event "UTF-8")))))]
             (if in (.read in buf (int off) (int len)) -1)))))
      (close [] (reset! closed? true)))))

(defn- anthropic-sse
  [data]
  (str "event: " (get data "type") "\ndata: " (json/write-json-str data) "\n\n"))

(defdescribe
  anthropic-hidden-thinking-test
  "With the thinking display omitted, Anthropic streams no thinking text for
   minutes, and its pings are the only proof that the model works. A ping inside
   an open thinking block holds the semantic deadline; a ping anywhere else does not."
  (let [open?
        (var-get #'sut/stream-thinking-open?)

        keepalive?
        (var-get #'sut/stream-thinking-keepalive?)

        ping
        {"type" "ping"}

        message-start
        {"type" "message_start"
         "message" {"id" "msg_1"
                    "type" "message"
                    "role" "assistant"
                    "content" []
                    "usage" {"input_tokens" 5 "output_tokens" 1}}}

        thinking-start
        {"type" "content_block_start"
         "index" 0
         "content_block" {"type" "thinking" "thinking" "" "signature" ""}}

        thinking-end
        [{"type" "content_block_delta"
          "index" 0
          "delta" {"type" "signature_delta" "signature" "sig"}}
         {"type" "content_block_stop" "index" 0}]

        text-start
        {"type" "content_block_start" "index" 1 "content_block" {"type" "text" "text" ""}}

        text-answer
        [text-start
         {"type" "content_block_delta" "index" 1 "delta" {"type" "text_delta" "text" "ok"}}
         {"type" "content_block_stop" "index" 1}
         {"type" "message_delta" "delta" {"stop_reason" "end_turn"} "usage" {"output_tokens" 3}}
         {"type" "message_stop"}]

        complete!
        (fn [events on-chunk]
          (with-redefs [http/post (fn [_url _opts]
                                    {:status 200
                                     :body (paced-sse-body (map anthropic-sse events) 15)})]
            (sut/chat-completion [(svar/user "hi")]
                                 "claude-test" "sk-ant-test"
                                 "https://example.invalid/v1" {:api-style :anthropic
                                                               :max-retries 0
                                                               :idle-timeout-ms 1000
                                                               :semantic-timeout-ms 150
                                                               :on-chunk on-chunk})))]

    (it "opens on a thinking block start and closes on any other block start or stop"
        (expect (true? (open? false thinking-start)))
        (expect (true? (open? true ping)))
        (expect (false? (open? true {"type" "content_block_stop" "index" 0})))
        (expect (false? (open? true text-start)))
        (expect (false? (open? false ping))))
    (it "counts only a ping inside an open thinking block as a keepalive"
        (expect (true? (keepalive? true ping)))
        (expect (false? (keepalive? false ping)))
        (expect (false? (keepalive? true thinking-start))))
    (it "keeps hidden thinking alive past the semantic deadline and reports each keepalive"
        (let [chunks
              (atom [])

              result
              (complete!
                (concat [message-start thinking-start] (repeat 30 ping) thinking-end text-answer)
                #(swap! chunks conj %))]

          (expect (= "ok" (:content result)))
          ;; Each ping, plus `message_start`: it also moves the semantic deadline.
          (expect (= 31 (count (filter :thinking-alive? @chunks))))))
    (it "forwards each hidden-thinking keepalive to the ask-code! caller"
        (let [chunks
              (atom [])

              events
              (concat [message-start thinking-start] (repeat 3 ping) thinking-end text-answer)

              result
              (with-redefs [http/post (fn [_url _opts]
                                        {:status 200
                                         :body (paced-sse-body (map anthropic-sse events) 1)})]
                (@#'sut/ask-code!*
                 {}
                 {:model "claude-test"
                  :provider-id :custom
                  :api-key "sk-ant-test"
                  :base-url "https://example.invalid/v1"
                  :api-style :anthropic
                  :check-context? false
                  :messages [(svar/user "hi")]
                  :on-chunk #(swap! chunks conj %)}))]

          (expect (= "ok" (:content result)))
          ;; Each ping, plus `message_start`: it also moves the semantic deadline.
          (expect (= 4 (count (filter :thinking-alive? @chunks))))
          (expect (every? #(= "" (:content %)) (filter :thinking-alive? @chunks)))))
    (it "counts hidden thinking as reasoning: the output tokens that no visible text holds"
        ;; Anthropic usage has no thinking count. 500 output tokens minus 1 for "ok" (o200k).
        (let [result (complete! (concat [message-start thinking-start]
                                        thinking-end
                                        (butlast (butlast text-answer))
                                        [{"type" "message_delta"
                                          "delta" {"stop_reason" "end_turn"}
                                          "usage" {"output_tokens" 500}} {"type" "message_stop"}])
                                (fn [_]))]
          (expect (= {:reasoning 499 :estimated? true}
                     (get-in result [:api-usage :output-tokens-details])))))
    (it "counts hidden thinking as reasoning in a reply that is not streamed"
        (let [extract
              (var-get #'sut/extract-anthropic-response-data)

              data
              (extract {:parsed {"content" [{"type" "thinking" "thinking" "" "signature" "sig"}
                                            {"type" "text" "text" "ok"}]
                                 "stop_reason" "end_turn"
                                 "usage" {"input_tokens" 5 "output_tokens" 100}}})]

          (expect (= {:reasoning 99 :estimated? true}
                     (get-in data [:api-usage :output-tokens-details])))))
    (it "uses the thinking tokens that Anthropic reports, not an estimate"
        (let [extract
              (var-get #'sut/extract-anthropic-response-data)

              data
              (extract {:parsed {"content" [{"type" "thinking" "thinking" "" "signature" "sig"}
                                            {"type" "text" "text" "ok"}]
                                 "stop_reason" "end_turn"
                                 "usage" {"input_tokens" 5
                                          "output_tokens" 337
                                          "output_tokens_details" {"thinking_tokens" 334}}}})]

          (expect (= {:reasoning 334} (get-in data [:api-usage :output-tokens-details])))))
    (it "still closes a stream that only pings outside a thinking block"
        (let [error (try (complete! (concat [message-start] (repeat 30 ping) text-answer)
                                    (fn [_]))
                         nil
                         (catch Exception e e))]
          (expect (= :svar.core/stream-semantic-timeout (:type (ex-data error))))))))

(defdescribe
  empty-reply-anomaly-type-test
  "A blank reply (no tool call, no text) is only an ERROR when the finish reason
   says so. A clean stop is a legitimate empty completion (thinking-only turn),
   not an anomaly — mature agent loops treat a no-tool-call turn as done."
  (let [classify (var-get #'sut/empty-reply-anomaly-type)]
    (it "a CLEAN stop is a legit empty completion (nil = fall through, no throw)"
        (expect (nil? (classify "end_turn")))      ;; Anthropic
        (expect (nil? (classify "stop")))          ;; OpenAI chat
        (expect (nil? (classify "stop_sequence"))) ;; Anthropic stop sequence
        ;; OpenAI Responses terminal status ([:response :status] via
        ;; stream-finish-reason). Pre-fix a reasoning-only Responses turn
        ;; (gpt-5 via Codex) was misread as :empty-content -> retried into
        ;; a bogus "Provider unavailable".
        (expect (nil? (classify "completed"))))
    (it "a token cap is :max-tokens-exceeded for BOTH OpenAI (length) and Anthropic (max_tokens)"
        (expect (= :svar.llm/max-tokens-exceeded (classify "length")))
        (expect (= :svar.llm/max-tokens-exceeded (classify "max_tokens"))))
    (it
      "an unknown / missing finish reason (mid-stream truncation) stays a retryable empty-content blip"
      (expect (= :svar.llm/empty-content (classify nil)))
      (expect (= :svar.llm/empty-content (classify "")))
      (expect (= :svar.llm/empty-content (classify "content_filter"))))
    ;; Blockether/svar#2: a gateway lost the finish reason of a reply that used its budget.
    (it "an unknown finish reason with billed output tokens is a token cap"
        (expect (= :svar.llm/max-tokens-exceeded (classify nil 2048)))
        (expect (= :svar.llm/max-tokens-exceeded (classify "" 2048)))
        (expect (= :svar.llm/empty-content (classify nil 0)))
        (expect (= :svar.llm/empty-content (classify "content_filter" 2048)))
        (expect (nil? (classify "end_turn" 2048))))))

(defdescribe
  live-model-budget-metadata-test
  (it "preserves separate Copilot window, input/output caps and tokenizer"
      (let [m (first (@#'sut/shape-models
                      :github-copilot
                      [{"id" "gpt-test"
                        "capabilities" {"tokenizer" "cl100k_base"
                                        "limits" {"max_context_window_tokens" 100000
                                                  "max_prompt_tokens" 70000
                                                  "max_output_tokens" 20000}}}]))]
        (expect (= {:context 100000 :input-limit 70000 :output-limit 20000 :tokenizer "cl100k_base"}
                   (select-keys m [:context :input-limit :output-limit :tokenizer])))))
  (it "keeps input-only gateway limits separate from a total window"
      (let [m (first (@#'sut/shape-models
                      nil
                      [{"id" "m"
                        "model_info" {"max_input_tokens" 60000 "max_output_tokens" 8000}}]))]
        (expect (= 60000 (:input-limit m)))
        (expect (= 8000 (:output-limit m)))
        (expect (nil? (:context m)))))
  (it
    "reads OpenRouter and native Gemini fields without guessing a tokenizer"
    (let [[openrouter gemini]
          (@#'sut/shape-models
           nil
           [{"id" "vendor/m" "context_length" 100000 "top_provider" {"max_completion_tokens" 10000}}
            {"name" "models/gemini-test" "inputTokenLimit" 200000 "outputTokenLimit" 32000}])]
      (expect (= 100000 (:context openrouter)))
      (expect (= 10000 (:output-limit openrouter)))
      (expect (= 200000 (:input-limit gemini)))
      (expect (= 32000 (:output-limit gemini)))
      (expect (nil? (:tokenizer openrouter)))))
  (it "ignores malformed limits instead of poisoning the fallback catalog"
      (let [m (first (@#'sut/shape-models
                      :github-copilot
                      [{"id" "m"
                        "capabilities" {"tokenizer" 9
                                        "limits" {"max_prompt_tokens" -1
                                                  "max_output_tokens" "8192"
                                                  "max_context_window_tokens" 0}}}]))]
        (expect (empty? (select-keys m [:context :input-limit :output-limit :tokenizer])))))
  (it "does not reuse a cached catalog for another account header"
      (let [calls
            (atom 0)

            provider
            {:id :openai-codex :api-key "test-shared-token" :models [{:name "gpt-5.5"}]}

            fetch
            (fn [account]
              (sut/models! (svar/make-router [(assoc provider
                                                :llm-headers {"chatgpt-account-id" account})])))]

        (sut/clear-models-cache!)
        (with-redefs-fn {#'sut/http-get! (fn [& _]
                                           {"data" [{"id" (str "account-model-"
                                                               (swap! calls inc))}]})}
          #(do (fetch "account-a") (fetch "account-b") (expect (= 2 @calls)))))))

(defdescribe
  routed-live-budget-test
  (it "keeps explicit and detected model budgets above the static catalog"
      (let [provider
            (router/normalize-provider 0
                                       {:id :github-copilot
                                        :api-key "test"
                                        :models [{:name "gpt-6-astra"
                                                  :context 100000
                                                  :input-limit 70000
                                                  :output-limit 20000
                                                  :tokenizer "cl100k_base"}]})

            model
            (first (:models provider))]

        (expect (= 70000 (:input-limit model)))
        (expect (= 100000 (:context model)))))
  (it "does not replace a published input-only budget with an unknown-model default"
      (let [r (svar/make-router [{:id :custom
                                  :base-url "https://gateway.example.com/v1"
                                  :api-key "test"
                                  :models
                                  [{:name "new-model" :input-limit 60000 :output-limit 8000}]}])]
        (expect (= 60000 (:max-input-tokens (svar/context-budget r {}))))))
  (it "reports the largest max_tokens the provider accepts above a deliberate output cap"
      (let [zai
            (svar/make-router
              [{:id :zai-coding-plan :api-key "test" :models [{:name "glm-5.3-flash"}]}])

            custom
            (svar/make-router [{:id :custom
                                :base-url "https://gateway.example.com/v1"
                                :api-key "test"
                                :models [{:name "new-model" :output-limit 8000}]}])]

        (expect (= 32768 (:output-limit (svar/context-budget zai {}))))
        (expect (= 131072 (:output-ceiling (svar/context-budget zai {}))))
        (expect (= 8000 (:output-ceiling (svar/context-budget custom {}))))))
  (it "calibrated preflight reaches transport across dialects without rewriting provider usage"
      (doseq [style [:openai-compatible-chat :openai-compatible-responses :anthropic :gemini]]
        (let [captured (atom nil)
              opts {:model "new-model"
                    :provider-id :custom
                    :api-key "test"
                    :base-url "https://gateway.example.com/v1"
                    :api-style style
                    :context 1000
                    :input-limit 900
                    :output-reserve 100
                    :messages [{:role "user" :content (apply str (repeat 2000 "word "))}]
                    :input-token-estimator (fn [request]
                                             (reset! captured request)
                                             800)}]

          (with-redefs-fn {#'sut/chat-completion
                           (fn [& _]
                             {:content "ok"
                              :api-usage {:input-tokens 801 :output-tokens 1 :total-tokens 802}})}
            #(let [result (@#'sut/ask-code!* {} opts)] (expect (= 801
                                                                  (get-in result
                                                                          [:api-usage
                                                                           :input-tokens])))
               (expect (= :custom (:provider-id @captured))) (expect (= "new-model"
                                                                        (:model @captured)))
               (expect (string? (get-in @captured [:prompt-cache-context :id])))
               (expect (nil? (:api-key @captured))))))))
  ;; Vis report 2026-11-01: after a context fold, preflight re-tokenized the whole
  ;; conversation (36 ms per request on the JVM) that the host had already counted.
  (it "prices preflight with the host message counter when no estimate applies"
      (let [calls
            (atom [])

            opts
            {:model "new-model"
             :provider-id :custom
             :api-key "test"
             :base-url "https://gateway.example.com/v1"
             :api-style :openai-compatible-chat
             :tokenizer "o200k_base"
             :context 1000
             :input-limit 900
             :output-reserve 100
             :messages [{:role "user" :content "short"}]
             :message-token-counter (fn [model messages counter-opts]
                                      (swap! calls conj [model (count messages) counter-opts])
                                      950)}

            result
            (with-redefs-fn {#'sut/chat-completion
                             (fn [& _]
                               {:content "ok"
                                :api-usage {:input-tokens 3 :output-tokens 1 :total-tokens 4}})}
              #(try (@#'sut/ask-code!* {} opts) (catch Exception e (ex-data e))))]

        (expect (= :svar.core/context-overflow (:type result)))
        (expect (= 950 (:input-tokens result)))
        (expect (= [["new-model" 1 {:tokenizer "o200k_base"}]] @calls)))))
