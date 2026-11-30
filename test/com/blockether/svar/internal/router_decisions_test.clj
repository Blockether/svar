(ns com.blockether.svar.internal.router-decisions-test
  "End-to-end router decision tests: `resolve-routing` branches, circuit
   breaker state machine, provider fallback, and correctness of the three
   selection dials — `:cost` by real pricing, `:intelligence` across the
   fleet, and `:reasoning` as a selection filter.

   All tests use a deterministic clock (`:clock (fn [] @clock-atom)`) and
   capture-style mocks for the `f` passed to `with-provider-fallback`, so
   we never hit real networks."
  (:require [lazytest.core :refer [defdescribe describe expect it throws?]]
            [com.blockether.svar.internal.failure :as failure]
            [com.blockether.svar.internal.llm :as llm]
            [com.blockether.svar.internal.modelsdev :as modelsdev]
            [com.blockether.svar.internal.router :as router]))

;; =============================================================================
;; Helpers
;; =============================================================================

(defn- mock-clock
  "Returns [clock-fn clock-atom]. `@clock-atom` is the current ms reading."
  []
  (let [a (atom 0)]
    [(fn []
       @a) a]))

(defn- advance! [clock-atom ms] (swap! clock-atom + ms))

(defn- success-result
  "Canned LLM response that `with-provider-fallback`'s `f` can return."
  [token-count]
  {:result {:answer "ok"}
   :api-usage {:input-tokens 10 :output-tokens 20 :total_tokens token-count}
   :tokens {:total token-count}})

(defn- transient-error
  "Throws an ex-info that `router-transient-error?` will classify as retryable."
  [status]
  (throw (ex-info (str "HTTP " status) {:type :svar.core/http-error :status status})))

(defn- model-unsupported-error
  "Throws the shape `with-provider-fallback` sees when an endpoint rejects the
   selected model: a 400 carrying the upstream body on `:body`."
  ([] (model-unsupported-error "The model `grok-code-fast-1` is not supported."))
  ([body]
   (throw (ex-info "Exceptional status code: 400"
                   {:type :svar.core/http-error :status 400 :body body}))))

(defn- auth-400-error
  "A 400 that is NOT a model problem (bad credentials). Must NOT be treated as
   model-unsupported, otherwise a credential bug churns the whole fleet."
  []
  (throw (ex-info "Exceptional status code: 400"
                  {:type :svar.core/http-error
                   :status 400
                   :body "bad request: Authorization header is badly formatted"})))

(defn- stream-truncated-error
  "Throws the zero-content SSE EOF failure seen when a provider closes
   stream after an error event but before a terminal marker."
  ([] (stream-truncated-error 0))
  ([content-len]
   (throw (ex-info
            "Stream ended before terminal marker."
            (cond-> {:type :svar.core/stream-truncated :stream? true :content-acc-len content-len}
              (pos? (long content-len))
              (assoc :partial-content "x"))))))

;; =============================================================================
;; Tier 1 — resolve-routing branches
;; =============================================================================

(defdescribe
  resolve-routing-branches-test
  "Every `cond` branch of `resolve-routing` must produce the right prefs. This
   is the public entrypoint for `:routing` opts, so every public call depends
   on this translation being correct."
  (let [router
        (llm/make-router
          [{:id :prov-a :api-key "k" :base-url "http://a" :models [{:name "m-a1"} {:name "m-a2"}]}
           {:id :prov-b :api-key "k" :base-url "http://b" :models [{:name "m-b1"}]}])]
    (it "no opts → `:strategy :root`"
        (let [{:keys [prefs error-strategy]} (router/resolve-routing router {})]
          (expect (= :root (:strategy prefs)))
          (expect (= :hybrid error-strategy))))
    (it "`:optimize :intelligence` only → `{:prefer :intelligence}`"
        (let [{:keys [prefs]} (router/resolve-routing router {:optimize :intelligence})]
          (expect (= :intelligence (:prefer prefs)))
          (expect (nil? (:strategy prefs)))))
    (it "`:model` only → `:force-model` + strategy :root"
        (let [{:keys [prefs]} (router/resolve-routing router {:model "m-b1"})]
          (expect (= "m-b1" (:force-model prefs)))
          (expect (= :root (:strategy prefs)))))
    (it "`:provider` only → `:force-provider` + default `:prefer :cost`"
        (let [{:keys [prefs]} (router/resolve-routing router {:provider :prov-b})]
          (expect (= :prov-b (:force-provider prefs)))
          (expect (= :cost (:prefer prefs)))))
    (it "`:provider` + `:optimize` → `:force-provider` + `:prefer` from optimize"
        (let [{:keys [prefs]} (router/resolve-routing router {:provider :prov-a :optimize :speed})]
          (expect (= :prov-a (:force-provider prefs)))
          (expect (= :speed (:prefer prefs)))))
    (it "`:provider` + `:model` exact → both force-* set"
        (let [{:keys [prefs]} (router/resolve-routing router {:provider :prov-a :model "m-a2"})]
          (expect (= :prov-a (:force-provider prefs)))
          (expect (= "m-a2" (:force-model prefs)))))
    (it "`:provider` + unknown-provider throws :svar/routing-resolution-failed"
        (expect (throws? clojure.lang.ExceptionInfo
                         #(router/resolve-routing router {:provider :nonexistent :model "m-a1"}))))
    (it "`:provider` + model-not-in-provider throws"
        (expect (throws? clojure.lang.ExceptionInfo
                         #(router/resolve-routing router {:provider :prov-a :model "m-b1"})))) ;; m-b1 is in :prov-b
    (it "`:on-transient-error` overrides default :hybrid"
        (let [{:keys [error-strategy]} (router/resolve-routing router {:on-transient-error :fail})]
          (expect (= :fail error-strategy))))
    (it "`:reasoning` sets `:require-reasoning? true` in prefs"
        (let [{:keys [prefs]} (router/resolve-routing router {:optimize :cost :reasoning :deep})]
          (expect (true? (:require-reasoning? prefs)))
          (expect (= :cost (:prefer prefs)))))
    (it "`:reasoning :off` leaves `:require-reasoning?` unset: any model can skip thinking"
        (let [{:keys [prefs]} (router/resolve-routing router {:optimize :cost :reasoning :off})]
          (expect (nil? (:require-reasoning? prefs)))
          (expect (= :cost (:prefer prefs)))))
    (it "`:reasoning-effort` is retained as an exact routing constraint"
        (let [{:keys [prefs]} (router/resolve-routing router
                                                      {:optimize :cost :reasoning-effort "max"})]
          (expect (= "max" (:reasoning-effort prefs)))
          (expect (nil? (:require-reasoning? prefs)))))
    (it "`:on-chunk` is threaded into prefs so live routing events surface"
        ;; Caller's `:on-chunk` (set by every routed entrypoint like
        ;; `ask-code!`) must reach `with-provider-fallback`'s prefs map
        ;; verbatim; otherwise routing events fire only in the final
        ;; `:routed/trace` and the TUI sees no progress during 429 retry
        ;; sleeps. Regression guard for LLM_SPEC "emitted live to caller".
        (let [cb (fn [_e])
              {:keys [prefs]} (router/resolve-routing router {:optimize :cost :on-chunk cb})]

          (expect (identical? cb (:on-chunk prefs)))))))

;; =============================================================================
;; Tier 1 — with-provider-fallback happy/sad paths
;; =============================================================================

(defdescribe
  force-provider-pinning-test
  "Regression: `:force-provider` must actually RESTRICT selection to the
   pinned provider, even when another (higher-priority) provider exposes the
   same model name. Pre-fix the key was set in prefs but read nowhere, so the
   pin was silently ignored and the first-priority provider won — meaning
   `{:routing {:provider :openai}}` could be served by a different provider."
  ;; Both providers expose the SAME model name; :first has higher priority
  ;; (vector order), so without honoring the pin it always wins selection.
  (let [router (llm/make-router
                 [{:id :first :api-key "k" :base-url "http://1" :models [{:name "shared"}]}
                  {:id :second :api-key "k" :base-url "http://2" :models [{:name "shared"}]}])]
    (it "provider + model pin routes to the pinned (lower-priority) provider"
        (let [{:keys [prefs]} (router/resolve-routing router {:provider :second :model "shared"})
              [prov _] (router/select-provider router prefs)]

          (expect (= :second (:id prov)))))
    (it "provider-only pin (no model) routes to the pinned provider"
        (let [{:keys [prefs]} (router/resolve-routing router {:provider :second})
              [prov _] (router/select-provider router prefs)]

          (expect (= :second (:id prov)))))
    (it "unpinned selection still allows the higher-priority provider"
        (let [{:keys [prefs]} (router/resolve-routing router {:model "shared"})
              [prov _] (router/select-provider router prefs)]

          (expect (= :first (:id prov)))))))

(defdescribe
  provider-pin-honors-optimize-test
  "`{:provider X :optimize Y}` must select the OPTIMIZED model WITHIN the pinned
   provider — not silently fall back to the provider's root model. Used by
   per-provider 'smallest model' preferences (e.g. auto-titling on a flat-fee
   coding plan: pin the plan, pick its cheapest/fastest model)."
  (let [router (llm/make-router [{:id :plan
                                  :api-key "k"
                                  :base-url "http://p"
                                  :models [{:name "big" :cost :high} {:name "small" :cost :low}]}])]
    (it "provider + :optimize :cost picks the cheapest model, not the root"
        (let [{:keys [prefs]} (router/resolve-routing router {:provider :plan :optimize :cost})
              [_ model] (router/select-provider router prefs)]

          (expect (nil? (:strategy prefs)))
          (expect (= "small" (:name model)))))
    (it "provider alone still resolves to the root (first) model"
        (let [{:keys [prefs]} (router/resolve-routing router {:provider :plan})
              [_ model] (router/select-provider router prefs)]

          (expect (= :root (:strategy prefs)))
          (expect (= "big" (:name model)))))))

(defdescribe
  prefer-providers-ordered-chain-test
  "`{:prefer-providers [...]}` walks a declared provider order, picking each
   provider's `:optimize`-best model, and falls through natively on failure.
   Framework primitive that replaces caller-side per-provider retry loops."
  (let [router
        (llm/make-router
          ;; Vector order (priority) is DELIBERATELY the reverse of the
          ;; preference below, to prove provider-order beats priority.
          [{:id :copilot
            :api-key "k"
            :base-url "http://c"
            :models [{:name "cop-big" :cost :high} {:name "cop-small" :cost :low}]}
           {:id :anthropic
            :api-key "k"
            :base-url "http://a"
            :models [{:name "opus" :cost :high} {:name "haiku" :cost :low}]}
           {:id :zai :api-key "k" :base-url "http://z" :models [{:name "glm-turbo" :cost :low}]}])]
    (it "resolve-routing translates :prefer-providers → :provider-order + :prefer"
        (let [{:keys [prefs]} (router/resolve-routing router
                                                      {:prefer-providers [:zai :anthropic]
                                                       :optimize [:cost :speed]})]
          (expect (= [:zai :anthropic] (:provider-order prefs)))
          (expect (= [:cost :speed] (:prefer prefs)))
          (expect (nil? (:strategy prefs)))))
    (it "selects the first preferred provider's cheapest model, ignoring priority"
        (let [{:keys [prefs]} (router/resolve-routing router
                                                      {:prefer-providers [:zai :anthropic :copilot]
                                                       :optimize :cost})
              [prov model] (router/select-provider router prefs)]

          (expect (= :zai (:id prov)))
          (expect (= "glm-turbo" (:name model)))))
    (it "walks the chain in order on model-unsupported failures, smallest per plan"
        (let [calls (atom [])
              result (router/with-provider-fallback
                       router
                       (:prefs (router/resolve-routing router
                                                       {:prefer-providers [:zai :anthropic :copilot]
                                                        :optimize :cost}))
                       (fn [provider model]
                         (swap! calls conj [(:id provider) (:name model)])
                         (if (#{:zai :anthropic} (:id provider))
                           (model-unsupported-error "model_not_supported")
                           (success-result 100))))]

          ;; zai (only model) → anthropic cheapest→dearest (haiku, opus) → copilot
          ;; (cheapest surviving = cop-small). Provider order dominates; within a
          ;; provider the cheapest model is tried first, then its siblings.
          (expect (= [[:zai "glm-turbo"] [:anthropic "haiku"] [:anthropic "opus"]
                      [:copilot "cop-small"]]
                     @calls))
          (expect (= :copilot (:routed/provider-id result)))
          (expect (= "cop-small" (:routed/model result)))))
    (it "providers absent from the preference list are tried last"
        (let [{:keys [prefs]}
              (router/resolve-routing router {:prefer-providers [:anthropic] :optimize :cost})
              [prov _] (router/select-provider router prefs)]

          (expect (= :anthropic (:id prov)))))))

(defdescribe
  with-provider-fallback-happy-path-test
  "Successful call: result is annotated with `:routed/provider-id`,
   `:routed/model`, `:routed/base-url`, and the router's stats record the
   request + tokens. Router-stats shape: `{:total {...} :providers {pid {...}}}`."
  (it "annotates result and updates router-stats"
      (let [[clock clock-atom]
            (mock-clock)

            r
            (llm/make-router
              [{:id :solo :api-key "k" :base-url "http://solo" :models [{:name "m1"}]}]
              {:clock clock})

            _
            (advance! clock-atom 100)

            result
            (router/with-provider-fallback r
                                           {:strategy :root}
                                           (fn [_provider _model]
                                             (advance! clock-atom 50) ;; simulate work
                                             (success-result 150)))

            stats
            (router/router-stats r)]

        (expect (= :solo (:routed/provider-id result)))
        (expect (= "m1" (:routed/model result)))
        (expect (= "http://solo" (:routed/base-url result)))
        (expect (nil? (:routed/trace result)))
        ;; Top-level totals
        (expect (= 1 (get-in stats [:total :requests])))
        (expect (= 150 (get-in stats [:total :tokens])))
        ;; Per-provider avg latency — work took 50ms on our mock clock
        (expect (pos? (get-in stats [:providers :solo :cumulative :avg-latency-ms]))))))

(defdescribe
  with-provider-fallback-transient-then-success-test
  "P1 returns a transient error (e.g. 503 / Anthropic 529 overload), router
   retries and eventually succeeds on P2 once P1's CB opens.

   Note: `with-provider-fallback` does NOT exclude previously-tried providers
   from subsequent `select-and-claim!` calls — it relies on the circuit
   breaker to take P1 out of rotation. So with `:failure-threshold 1` a
   single P1 failure opens the CB and P2 wins immediately."
  (it "falls through to P2 and trace includes P1's error"
      (doseq [status [503 529]]
        (let [[clock _] (mock-clock)
              r (llm/make-router
                  [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                   {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                  {:clock clock
                   :failure-threshold 1 ;; open CB on first failure
                   ;; [] schedule → transient falls over now; same-provider retry
                   ;; timing proven by the dedicated non-429 retry test below
                   :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})
              calls (atom 0)
              result (router/with-provider-fallback r
                                                    {}
                                                    (fn [provider _model]
                                                      (swap! calls inc)
                                                      (case (:id provider)
                                                        :p1
                                                        (transient-error status)

                                                        :p2
                                                        (success-result 100))))]

          (expect (= 2 @calls))
          (expect (= :p2 (:routed/provider-id result)))
          (let [trace (:routed/trace result)]
            (expect (vector? trace))
            (expect (= 1 (count trace)))
            (expect (= :llm.routing/provider-fallback (get-in trace [0 :event/type])))
            (expect (= "p1" (get-in trace [0 :from-provider])))
            (expect (= "p2" (get-in trace [0 :to-provider])))
            (expect (= status (get-in trace [0 :status]))))))))

(defdescribe
  with-provider-fallback-stream-truncated-test
  (it
    "falls through to P2 on zero-content stream truncation"
    (let [[clock _]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 1
                            :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})

          calls
          (atom [])

          result
          (router/with-provider-fallback r
                                         {}
                                         (fn [provider _model]
                                           (swap! calls conj (:id provider))
                                           (case (:id provider)
                                             :p1
                                             (stream-truncated-error)

                                             :p2
                                             (success-result 100))))]

      (expect (= [:p1 :p2] @calls))
      (expect (= :p2 (:routed/provider-id result)))
      (let [trace (:routed/trace result)]
        (expect (= 1 (count trace)))
        (expect (= :llm.routing/provider-fallback (get-in trace [0 :event/type])))
        (expect (= :transient-error (get-in trace [0 :reason])))
        (expect (= "p1" (get-in trace [0 :from-provider])))
        (expect (= "p2" (get-in trace [0 :to-provider])))))))

(defdescribe
  with-provider-fallback-stream-watchdog-test
  "Stream watchdogs already spent their wait budget. Route to the next provider
   immediately and visibly instead of multiplying the stall with hidden local retries."
  (it
    "falls back once for TTFT, idle, and semantic watchdogs"
    (doseq [timeout-type [:svar.core/stream-ttft-timeout :svar.core/stream-idle-timeout
                          :svar.core/stream-semantic-timeout]]
      (let [[clock _] (mock-clock)
            r (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                                {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                               {:clock clock
                                :failure-threshold 1
                                :rate-limit {:same-provider-delays-ms [0 0]
                                             :fallback-after-ms 1000}})
            calls (atom [])
            live (atom [])
            result (router/with-provider-fallback r
                                                  {:on-chunk #(swap! live conj %)}
                                                  (fn [provider _model]
                                                    (swap! calls conj (:id provider))
                                                    (case (:id provider)
                                                      :p1
                                                      (throw (ex-info "stream watchdog fired"
                                                                      {:type timeout-type
                                                                       :stream? true
                                                                       :content-acc-len 0
                                                                       :reasoning-acc-len 0}
                                                                      (InterruptedException.
                                                                        "watchdog")))

                                                      :p2
                                                      (success-result 100))))
            trace (:routed/trace result)]

        (expect (= [:p1 :p2] @calls))
        (expect (= :p2 (:routed/provider-id result)))
        (expect (= [:llm.routing/provider-fallback] (mapv :event/type trace)))
        (expect (= :stream-timeout (get-in trace [0 :reason])))
        (expect (= [:llm.routing/provider-fallback] (mapv :event/type @live))))))
  ;; Regression, vis session 907a20a8-877c-4395-9cba-1450317dbd38: a reasoning-phase stall
  ;; crossed straight to provider fallback, so the only provider able to serve the
  ;; request never got the replay the watchdog had just made safe. The turn died 816 s
  ;; in and the user had to re-ask it by hand.
  (it
    "re-issues a rewindable stall on the same provider before crossing"
    (let [[clock _]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]
                           {:clock clock
                            :failure-threshold 1
                            :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}
                            :stream-recovery-delays-ms [0 0]})

          calls
          (atom [])

          live
          (atom [])

          result
          (router/with-provider-fallback r
                                         {:on-chunk #(swap! live conj %)}
                                         (fn [provider _model]
                                           (swap! calls conj (:id provider))
                                           (if (= 1 (count @calls))
                                             (throw (ex-info "semantic stall after reasoning"
                                                             {:type
                                                              :svar.core/stream-semantic-timeout
                                                              :reasoning-acc-len 1760
                                                              :safe-to-restart? true}))
                                             (success-result 100))))

          trace
          (:routed/trace result)]

      (expect (= [:p1 :p1] @calls))
      (expect (= :p1 (:routed/provider-id result)))
      (expect (= [:llm.routing/provider-retry] (mapv :event/type trace)))
      (expect (= :stream-stalled (get-in trace [0 :reason])))
      (expect (zero? (long (get-in trace [0 :delay-ms]))))
      (expect (= [:llm.routing/provider-retry] (mapv :event/type @live)))))
  (it
    "spends exactly one restart on a stall that keeps stalling"
    (let [[clock _]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 1
                            :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}
                            :stream-recovery-delays-ms [0 0]})

          calls
          (atom [])

          result
          (router/with-provider-fallback r
                                         {}
                                         (fn [provider _model]
                                           (swap! calls conj (:id provider))
                                           (if (= :p1 (:id provider))
                                             (throw (ex-info "semantic stall after reasoning"
                                                             {:type
                                                              :svar.core/stream-semantic-timeout
                                                              :reasoning-acc-len 1760
                                                              :safe-to-restart? true}))
                                             (success-result 100))))

          trace
          (:routed/trace result)]

      (expect (= [:p1 :p1 :p2] @calls))
      (expect (= :p2 (:routed/provider-id result)))
      (expect (= [:llm.routing/provider-retry :llm.routing/provider-fallback]
                 (mapv :event/type trace)))
      (expect (= :stream-timeout (get-in trace [1 :reason])))))
  (it "does not replay after visible output started"
      (doseq [timeout-type [:svar.core/stream-ttft-timeout :svar.core/stream-idle-timeout
                            :svar.core/stream-semantic-timeout]]
        (let [[clock _] (mock-clock)
              r (llm/make-router
                  [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                   {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                  {:clock clock :rate-limit {:same-provider-delays-ms [0 0] :fallback-after-ms 0}})
              calls (atom [])
              failure (ex-info
                        "stream watchdog fired after output"
                        {:type timeout-type :stream? true :content-acc-len 1 :reasoning-acc-len 0}
                        (InterruptedException. "watchdog"))
              caught (try (router/with-provider-fallback r
                                                         {}
                                                         (fn [provider _model]
                                                           (swap! calls conj (:id provider))
                                                           (throw failure)))
                          nil
                          (catch Exception e e))]

          (expect (identical? failure caught))
          (expect (= [:p1] @calls))))))

(defn- pinned-router
  "One provider with one model: no other candidate can take the call."
  [delays]
  (let [[clock _] (mock-clock)]
    (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]
                     {:clock clock
                      :max-wait-ms 0
                      :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}
                      :stream-recovery-delays-ms delays})))

(defn- stream-failure
  [etype data]
  (ex-info "Stream connection error: closed" (merge {:type etype :stream? true} data)))

(defn- run-with-failures
  "Runs one routed call whose attempts throw `failures` in order, then succeed."
  [r failures]
  (let [calls
        (atom [])

        live
        (atom [])

        pending
        (atom failures)

        outcome
        (try (router/with-provider-fallback r
                                            {:on-chunk #(swap! live conj %)}
                                            (fn [provider _model]
                                              (swap! calls conj (:id provider))
                                              (if-let [failure (first @pending)]
                                                (do (swap! pending rest) (throw failure))
                                                (success-result 100))))
             (catch Exception e {:thrown e}))]

    {:calls @calls
     :retries (filterv #(= :llm.routing/provider-retry (:event/type %)) @live)
     :outcome outcome}))

(defdescribe
  with-provider-fallback-stream-recovery-test
  "A stream that broke before its answer is re-sent on the same provider when no other
   candidate can take the call. Pinned Vis turns used to depend on a Vis-side loop for this."
  (it "re-sends a pre-output failure after each scheduled wait"
      (let [{:keys [calls retries outcome]}
            (run-with-failures (pinned-router [5 7])
                               [(stream-failure :svar.core/stream-ttft-timeout {})
                                (stream-failure :svar.core/stream-semantic-timeout
                                                {:reasoning-acc-len 40 :safe-to-restart? true})])]
        (expect (= [:p1 :p1 :p1] calls))
        (expect (= :p1 (:routed/provider-id outcome)))
        (expect (= [:no-response :stream-stalled] (mapv :reason retries)))
        (expect (= [5 7] (mapv :delay-ms retries)))
        (expect (= [1 2] (mapv :attempt retries)))
        (expect (= [2 2] (mapv :max-retries retries)))))
  (it "re-sends a dropped or truncated stream that painted only reasoning"
      (doseq [[etype reason] [[:svar.core/http-error :stream-dropped]
                              [:svar.core/stream-truncated :stream-truncated]]]
        (let [{:keys [calls retries outcome]}
              (run-with-failures (pinned-router [0 0])
                                 [(stream-failure etype
                                                  {:reasoning-acc-len 30 :content-acc-len 0})])]
          (expect (= [:p1 :p1] calls))
          (expect (= :p1 (:routed/provider-id outcome)))
          (expect (= [reason] (mapv :reason retries))))))
  (it "stops after the schedule and keeps the stream failure as the cause"
      (let [failure
            (stream-failure :svar.core/stream-ttft-timeout {})

            {:keys [calls retries outcome]}
            (run-with-failures (pinned-router [0 0]) [failure failure failure])

            thrown
            (:thrown outcome)]

        (expect (= [:p1 :p1 :p1] calls))
        (expect (= 2 (count retries)))
        (expect (= :svar.llm/provider-unavailable (:type (ex-data thrown))))
        (expect (identical? failure (ex-cause thrown)))))
  (it "never re-sends a stream that already delivered a tool call"
      (let [{:keys [calls retries]} (run-with-failures (pinned-router [0 0])
                                                       [(stream-failure :svar.core/http-error
                                                                        {:tool-args-acc-len 12})])]
        (expect (= [:p1] calls))
        (expect (empty? retries))))
  (it "turns stream recovery off with an empty schedule"
      (let [{:keys [calls retries outcome]} (run-with-failures
                                              (pinned-router [])
                                              [(stream-failure :svar.core/stream-ttft-timeout {})])]
        (expect (= [:p1] calls))
        (expect (empty? retries))
        (expect (some? (:thrown outcome))))))

(defn- run-rate-limited-p1
  "Routes one call on `r`. p1 answers 429 twice and calls `on-p1-call` before each
   answer, p2 succeeds. Returns the providers called in order."
  [r on-p1-call]
  (let [calls
        (atom [])

        p1-calls
        (atom 0)]

    (router/with-provider-fallback
      r
      {}
      (fn [provider _model]
        (swap! calls conj (:id provider))
        (if (= :p1 (:id provider))
          (do (on-p1-call)
              (if (< (long (swap! p1-calls inc)) 3) (transient-error 429) (success-result 100)))
          (success-result 100))))
    @calls))

(def ^:private two-provider-rate-limit-opts
  {:rate-limit {:same-provider-delays-ms [0 0] :fallback-after-ms 60000 :fallback-provider? true}})

(def ^:private two-providers
  [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
   {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

;; Regression, vis#476: the same-provider rate-limit phase was measured on the wall
;; clock `:clock`, so a wait that spanned hours of macOS sleep spent its budget and
;; the call crossed providers or failed on wake.
(defdescribe
  rate-limit-budget-host-sleep-test
  (it "does not spend the phase when only the wall clock jumps"
      (let [[clock wall]
            (mock-clock)

            [elapsed-clock _]
            (mock-clock)

            r
            (llm/make-router two-providers
                             (assoc two-provider-rate-limit-opts
                               :clock clock
                               :elapsed-clock elapsed-clock))]

        ;; One hour of host sleep per attempt: the wall clock moves, the
        ;; monotonic clock does not.
        (expect (= [:p1 :p1 :p1] (run-rate-limited-p1 r #(advance! wall (* 60 60 1000)))))))
  (it "still falls back when awake time spends the phase"
      (let [[clock _]
            (mock-clock)

            [elapsed-clock elapsed]
            (mock-clock)

            r
            (llm/make-router two-providers
                             (assoc two-provider-rate-limit-opts
                               :clock clock
                               :elapsed-clock elapsed-clock))]

        (expect (= [:p1 :p2] (run-rate-limited-p1 r #(advance! elapsed 60001))))))
  (it "measures the phase on the monotonic clock when no clock is given"
      (let [now (atom 0)]
        (with-redefs [failure/monotonic-ms #(deref now)]
          (let [r (llm/make-router two-providers two-provider-rate-limit-opts)]
            (expect (= [:p1 :p2] (run-rate-limited-p1 r #(swap! now + 60001))))))))
  (it "measures the phase on `:clock` when only `:clock` is given"
      (let [[clock wall]
            (mock-clock)

            r
            (llm/make-router two-providers (assoc two-provider-rate-limit-opts :clock clock))]

        (expect (= [:p1 :p2] (run-rate-limited-p1 r #(advance! wall 60001)))))))

(defdescribe
  with-provider-fallback-rate-limit-trace-test
  "429 retries are router-owned trace events, not hidden llm/with-retry logs."
  (it
    "retries same provider, then falls back with one event shape"
    (let [[clock _]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 1
                            :rate-limit {:same-provider-delays-ms [0 0]
                                         ;; budget > 0 so the configured delays fire;
                                         ;; `:fallback-after-ms 0` means "fallback now"
                                         ;; per LLM_SPEC step 4 and is covered below.
                                         :fallback-after-ms 60000
                                         :respect-retry-after? true
                                         :fallback-provider? true}})

          calls
          (atom [])

          live-events
          (atom [])

          result
          (router/with-provider-fallback r
                                         {:on-chunk #(swap! live-events conj %)}
                                         (fn [provider _model]
                                           (swap! calls conj (:id provider))
                                           (case (:id provider)
                                             :p1
                                             (transient-error 429)

                                             :p2
                                             (success-result 100))))]

      (expect (= [:p1 :p1 :p1 :p2] @calls))
      (expect (= :p2 (:routed/provider-id result)))
      (let [trace (:routed/trace result)]
        (expect (= trace @live-events))
        (expect (= [:llm.routing/provider-retry :llm.routing/provider-retry
                    :llm.routing/provider-fallback]
                   (mapv :event/type trace)))
        (expect (= [1 2] (mapv :attempt (take 2 trace))))
        (expect (= "p1" (:from-provider (last trace))))
        (expect (= "p2" (:to-provider (last trace)))))))
  (it "`:fallback-after-ms 0` falls back immediately without same-provider retries"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                             {:clock clock
                              :failure-threshold 1
                              :rate-limit {:same-provider-delays-ms [0 0 0]
                                           :fallback-after-ms 0
                                           :fallback-provider? true}})

            calls
            (atom [])

            result
            (router/with-provider-fallback r
                                           {}
                                           (fn [provider _model]
                                             (swap! calls conj (:id provider))
                                             (case (:id provider)
                                               :p1
                                               (transient-error 429)

                                               :p2
                                               (success-result 100))))]

        (expect (= [:p1 :p2] @calls))
        (let [trace (:routed/trace result)]
          (expect (= [:llm.routing/provider-fallback] (mapv :event/type trace)))
          (expect (some? (:elapsed-ms (first trace)))))))
  (it
    "`:respect-retry-after?` lets `Retry-After` header override the configured delay"
    (let [[clock _]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 1
                            :rate-limit {:same-provider-delays-ms [10000 10000]
                                         :fallback-after-ms 60000
                                         :respect-retry-after? true
                                         :fallback-provider? true}})

          ;; `Retry-After: 0` from the server clamps the 10s configured
          ;; delay to 0ms; the test would hang for ~20s otherwise.
          retry-after-error
          #(throw (ex-info "HTTP 429"
                           {:type :svar.core/http-error :status 429 :headers {"retry-after" "0"}}))

          calls
          (atom [])

          result
          (router/with-provider-fallback r
                                         {}
                                         (fn [provider _model]
                                           (swap! calls conj (:id provider))
                                           (case (:id provider)
                                             :p1
                                             (retry-after-error)

                                             :p2
                                             (success-result 100))))]

      (expect (= [:p1 :p1 :p1 :p2] @calls))
      (let [trace
            (:routed/trace result)

            retries
            (filter #(= :llm.routing/provider-retry (:event/type %)) trace)]

        (expect (= 2 (count retries)))
        ;; Header-driven delay should clamp configured 10000ms to 0ms.
        (expect (every? #(zero? (long (:delay-ms %))) retries)))))
  ;; Regression, vis session 07d38cba (2026-08-07): the same-provider phase
  ;; clamped the server's own `Retry-After` down to whatever budget was left and
  ;; slept THAT, so the retry re-entered a window the provider had just declared
  ;; closed and was refused again. A cooldown the phase cannot outlast is the
  ;; next provider's problem, not another guaranteed 429.
  (it
    "falls back instead of sleeping less than the declared cooldown"
    (let [[clock _]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 1
                            :rate-limit {:same-provider-delays-ms [10 10]
                                         :fallback-after-ms 1000
                                         :respect-retry-after? true
                                         :fallback-provider? true}})

          calls
          (atom [])

          result
          (router/with-provider-fallback r
                                         {}
                                         (fn [provider _model]
                                           (swap! calls conj (:id provider))
                                           (case (:id provider)
                                             :p1
                                             (throw (ex-info "HTTP 429"
                                                             {:type :svar.core/http-error
                                                              :status 429
                                                              :headers {"retry-after" "9999"}}))

                                             :p2
                                             (success-result 100))))]

      (expect (= [:p1 :p2] @calls))
      (expect (empty? (filter #(= :llm.routing/provider-retry (:event/type %))
                              (:routed/trace result))))))
  (it
    "`:respect-retry-after? false` ignores `Retry-After` header"
    (let [[clock _]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 1
                            :rate-limit {:same-provider-delays-ms [0 0]
                                         :fallback-after-ms 60000
                                         ;; header ignored → configured 0ms delays win
                                         :respect-retry-after? false
                                         :fallback-provider? true}})

          retry-after-error
          #(throw (ex-info
                    "HTTP 429"
                    {:type :svar.core/http-error :status 429 :headers {"retry-after" "9999"}}))

          calls
          (atom [])

          result
          (router/with-provider-fallback r
                                         {}
                                         (fn [provider _model]
                                           (swap! calls conj (:id provider))
                                           (case (:id provider)
                                             :p1
                                             (retry-after-error)

                                             :p2
                                             (success-result 100))))]

      (expect (= [:p1 :p1 :p1 :p2] @calls))
      (let [retries (filter #(= :llm.routing/provider-retry (:event/type %))
                            (:routed/trace result))]
        (expect (every? #(zero? (long (:delay-ms %))) retries)))))
  (it "does not retry or fallback after streamed content starts"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                             {:clock clock
                              :rate-limit {:same-provider-delays-ms [0]
                                           :fallback-after-ms 60000
                                           :fallback-provider? true}})

            calls
            (atom [])

            thrown
            (try (router/with-provider-fallback r
                                                {}
                                                (fn [provider _model]
                                                  (swap! calls conj (:id provider))
                                                  (throw (ex-info "stream failed after content"
                                                                  {:type :svar.core/http-error
                                                                   :status 429
                                                                   :content-acc-len 1
                                                                   :partial-content "x"}))))
                 ::no-throw
                 (catch clojure.lang.ExceptionInfo e e))]

        (expect (not= ::no-throw thrown))
        (expect (= [:p1] @calls))
        (expect (= 1 (:content-acc-len (ex-data thrown))))))
  (it "`:fallback-after-ms` caps the same-provider phase — delays clamp, no padding"
      ;; LLM_SPEC step 4: hard cap on same-provider wall time. Configured
      ;; delay schedule has 100ms entries but budget is 50ms; the first
      ;; delay clamps to 50ms, then the next iteration sees remain=0 and
      ;; falls back — NO extra padding, even though delay[1] is configured.
      ;;
      ;; Uses a controllable clock that ticks forward by the requested
      ;; sleep so elapsed/remain track delays without burning real wall
      ;; time. (The router's `async/<!! timeout` still sleeps, but we
      ;; advance the clock manually before each retry attempt.)
      (let [clock-atom
            (atom 0)

            budget-ms
            50

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                             {:clock (fn []
                                       @clock-atom)
                              :failure-threshold 1
                              :rate-limit {:same-provider-delays-ms [100 100]
                                           :fallback-after-ms budget-ms
                                           :fallback-provider? true}})

            calls
            (atom [])

            result
            (router/with-provider-fallback r
                                           {}
                                           (fn [provider _model]
                                             (swap! calls conj (:id provider))
                                             ;; Simulate the configured delay having already
                                             ;; elapsed on subsequent retries by advancing the
                                             ;; mock clock from the SECOND p1 call onward. The
                                             ;; first call captures start-ms at clock=0 so the
                                             ;; first retry is in budget; the second call lands
                                             ;; with elapsed=budget so the retry loop falls back.
                                             (when (and (= (:id provider) :p1) (> (count @calls) 1))
                                               (swap! clock-atom + budget-ms))
                                             (case (:id provider)
                                               :p1
                                               (transient-error 429)

                                               :p2
                                               (success-result 100))))]

        (expect (= [:p1 :p1 :p2] @calls))
        ;; one retry fired with the clamped delay (≤ budget), then fallback.
        (let [retries
              (filter #(= :llm.routing/provider-retry (:event/type %)) (:routed/trace result))

              fb
              (first (filter #(= :llm.routing/provider-fallback (:event/type %))
                             (:routed/trace result)))]

          (expect (= 1 (count retries)))
          (expect (<= (long (:delay-ms (first retries))) budget-ms))
          ;; fallback event carries elapsed-ms measured against the router clock.
          (expect (some? (:elapsed-ms fb)))
          (expect (>= (long (:elapsed-ms fb)) budget-ms)))))
  (it "`:on-chunk` from caller opts surfaces routing events live through `ask-code!`"
      ;; Regression for LLM_SPEC "emitted live to caller/TUI when available".
      ;; Without `:on-chunk` passthrough in `resolve-routing` /
      ;; `routing-opts-with-reasoning`, retry/fallback events only land in
      ;; the final `:routed/trace` — the TUI sees a multi-second hang.
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                             {:clock clock
                              :failure-threshold 1
                              :rate-limit {:same-provider-delays-ms [0]
                                           :fallback-after-ms 60000
                                           :fallback-provider? true}})

            live-events
            (atom [])

            attempts
            (atom 0)]

        (with-redefs [llm/ask-code!* (fn [_r opts]
                                       (swap! attempts inc)
                                       (case (:provider-id opts)
                                         :p1
                                         (transient-error 429)

                                         :p2
                                         {:stop-reason :end
                                          :tool-calls []
                                          :content "ok"
                                          :api-usage
                                          {:input-tokens 1 :output-tokens 1 :total-tokens 2}}))]
          (llm/ask-code! r
                         {:messages [{:role "user" :content "hi"}]
                          :on-chunk #(swap! live-events conj %)}))
        (let [types (mapv :event/type @live-events)]
          (expect (= [:llm.routing/provider-retry :llm.routing/provider-fallback] types))
          (expect (= "p1" (:provider (first @live-events))))
          (expect (= "p2" (:to-provider (last @live-events))))))))

(defdescribe
  with-provider-fallback-rate-limit-fail-fast-test
  "`:fail-fast?` hands a 429 back to the caller at once, and keeps 5xx retries."
  (it "throws the first 429 without a same-provider retry or a provider fallback"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                             {:clock clock
                              :rate-limit {:same-provider-delays-ms [0 0]
                                           :fallback-after-ms 60000
                                           :fail-fast? true
                                           :fallback-provider? false}})

            calls
            (atom [])

            thrown
            (try (router/with-provider-fallback r
                                                {:force-provider :p1}
                                                (fn [provider _model]
                                                  (swap! calls conj (:id provider))
                                                  (transient-error 429)))
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]

        (expect (= [:p1] @calls))
        (expect (= 429 (:status (ex-data thrown))))))
  (it "still retries a 5xx on the same provider"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]
                             {:clock clock
                              :rate-limit {:same-provider-delays-ms [0 0]
                                           :fallback-after-ms 60000
                                           :fail-fast? true
                                           :fallback-provider? false}})

            calls
            (atom [])

            result
            (router/with-provider-fallback
              r
              {}
              (fn [provider _model]
                (swap! calls conj (:id provider))
                (if (< (count @calls) 3) (transient-error 503) (success-result 100))))]

        (expect (= [:p1 :p1 :p1] @calls))
        (expect (= :p1 (:routed/provider-id result))))))

(defdescribe
  with-provider-fallback-all-exhausted-test
  "Every provider returns a transient error → `:svar.llm/all-providers-exhausted`
   with `:tried` and `:routed/trace` populated."
  (it "throws when every provider fails transiently"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                             {:clock clock
                              :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})]

        (try (router/with-provider-fallback r
                                            {}
                                            (fn [_ _]
                                              (transient-error 503)))
             (expect false "should have thrown")
             (catch clojure.lang.ExceptionInfo e
               (expect (= :svar.llm/all-providers-exhausted (:type (ex-data e))))
               (expect (= #{:p1 :p2} (:tried (ex-data e))))
               ;; per-provider breakdown: one attempt per provider, each with the
               ;; provider/model/status/reason so the caller can name WHY each failed.
               (let [attempts (:attempts (ex-data e))]
                 (expect (= 2 (count attempts)))
                 (expect (= #{:p1 :p2} (set (map :provider attempts))))
                 (expect (= #{503} (set (map :status attempts))))
                 (expect (every? #{:transient-error} (map :reason attempts)))))))))

(defdescribe
  with-provider-fallback-single-provider-unavailable-test
  "A SINGLE provider (pinned / only-provider fleet) failing transiently is NOT a
   fleet exhaustion: it throws `:svar.llm/provider-unavailable` (not
   `:all-providers-exhausted`), carrying the upstream transient's status/body so
   the caller can classify + decide where to go next. Regression for the Vis
   'All providers unavailable' card lying about a one-provider turn."
  (it "throws :provider-unavailable with preserved status when the only provider fails"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router
              [{:id :solo :api-key "k" :base-url "http://solo" :models [{:name "m1"}]}]
              {:clock clock :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})]

        (try (router/with-provider-fallback r
                                            {}
                                            (fn [_ _]
                                              (transient-error 503)))
             (expect false "should have thrown")
             (catch clojure.lang.ExceptionInfo e
               (expect (= :svar.llm/provider-unavailable (:type (ex-data e))))
               (expect (= "Provider unavailable" (ex-message e)))
               (expect (= #{:solo} (:tried (ex-data e))))
               ;; upstream status preserved so downstream classification works
               (expect (= 503 (:status (ex-data e))))
               (let [attempts (:attempts (ex-data e))]
                 (expect (= 1 (count attempts)))
                 (expect (= :solo (:provider (first attempts))))))))))

(defdescribe
  with-provider-fallback-non-429-transient-same-provider-retry-test
  "Regression (Vis burst 'Provider unavailable'): 529 (Anthropic / OpenAI
   'Overloaded') and other 5xx transients now run the SAME same-provider backoff
   schedule as 429. Pre-fix only 429 retried, so a burst killed a tab on the
   first 529/503 with zero retries. Here P1 retries per schedule, then falls over."
  (doseq [status [529 503 500 502 504]]
    (it
      (str "status " status " retries same provider then falls over to P2")
      (let [[clock _] (mock-clock)
            r (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                                {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                               {:clock clock
                                :failure-threshold 1
                                :rate-limit {:same-provider-delays-ms [0 0] ;; 0ms → retry, no real sleep
                                             :fallback-after-ms 60000
                                             :respect-retry-after? true
                                             :fallback-provider? true}})
            calls (atom [])
            result (router/with-provider-fallback r
                                                  {}
                                                  (fn [provider _model]
                                                    (swap! calls conj (:id provider))
                                                    (case (:id provider)
                                                      :p1
                                                      (transient-error status)

                                                      :p2
                                                      (success-result 100))))]

        ;; P1 exercised 3× (initial + 2 scheduled retries) BEFORE fallover.
        (expect (= [:p1 :p1 :p1 :p2] @calls))
        (expect (= :p2 (:routed/provider-id result)))
        (let [trace (:routed/trace result)]
          (expect (= [:llm.routing/provider-retry :llm.routing/provider-retry
                      :llm.routing/provider-fallback]
                     (mapv :event/type trace)))
          ;; A 5xx/529 is a server failure, NOT a rate limit. Every same-provider
          ;; retry and the eventual fallover must say that plainly.
          (expect (= [:server-error :server-error :transient-error] (mapv :reason trace)))
          (expect (= status (:status (last trace)))))))))

;; Regression, Vis session 3dba908d-65c7-42bd-823d-528edfce25f2: Anthropic sent
;; 529 `overloaded_error` after 2968 chars of thinking. The router counted the
;; thinking as kept output and failed a 26-iteration turn without one retry.
(defdescribe
  with-provider-fallback-mid-stream-transient-test
  "A transient status that arrives mid-stream is re-sent while only reasoning streamed.
   The `provider-retry` event tells the caller to drop that reasoning."
  (doseq [[label output expected-calls] [["re-sends a 529 that streamed only reasoning"
                                          {:reasoning-acc-len 2968 :content-acc-len 0} [:p1 :p1]]
                                         ["never re-sends a 529 after answer text"
                                          {:reasoning-acc-len 2968 :content-acc-len 5} [:p1]]]]
    (it label
        (let [[clock _] (mock-clock)
              r (llm/make-router
                  [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]
                  {:clock clock
                   :max-wait-ms 0
                   :rate-limit {:same-provider-delays-ms [0 0] :fallback-after-ms 60000}})
              calls (atom [])
              live (atom [])
              outcome
              (try (router/with-provider-fallback
                     r
                     {:on-chunk #(swap! live conj %)}
                     (fn [provider _model]
                       (swap! calls conj (:id provider))
                       (if (= 1 (count @calls))
                         (throw (ex-info
                                  "Provider stream failed (overloaded_error): Overloaded"
                                  (merge {:type :svar.core/stream-failed :status 529 :stream? true}
                                         output)))
                         (success-result 100))))
                   (catch Exception e {:thrown e}))]

          (expect (= expected-calls @calls))
          (expect (= (dec (count expected-calls))
                     (count (filter #(= :llm.routing/provider-retry (:event/type %)) @live))))
          (expect (= (= 1 (count expected-calls)) (contains? outcome :thrown)))))))

;; Regression, Vis session ff83edc9-247d-4f04-9fab-3dd7072d5a34: an exhausted
;; account stopped the fleet instead of skipping that provider.
(defdescribe
  provider-limit-fallback-test
  (it
    "does not retry the exhausted account and falls over to the next provider"
    (let [[clock _]
          (mock-clock)

          r
          (llm/make-router
            [{:id :anthropic :api-key "k" :base-url "http://p1" :models [{:name "fable"}]}
             {:id :openai :api-key "k" :base-url "http://p2" :models [{:name "sol"}]}]
            {:clock clock})

          calls
          (atom [])

          result
          (router/with-provider-fallback
            r
            {:on-transient-error :hybrid}
            (fn [provider _model]
              (swap! calls conj (:id provider))
              (if (= :anthropic (:id provider))
                (throw (ex-info "Exceptional status code: 400"
                                {:type :svar.core/http-error
                                 :status 400
                                 :body
                                 (str "{\"type\":\"error\",\"error\":{\"type\":"
                                      "\"invalid_request_error\",\"message\":"
                                      "\"Third-party apps now draw from your extra usage.\"}}")}))
                (success-result 100))))]

      (expect (= [:anthropic :openai] @calls))
      (expect (= :openai (:routed/provider-id result)))
      (expect (= :quota-exhausted
                 (-> result
                     :routed/trace
                     first
                     :reason))))))

(defdescribe
  with-provider-fallback-single-provider-transient-retries-test
  "The core Vis symptom: a SINGLE (pinned / only) provider hitting a transient
   burst must retry the same provider per schedule before giving up — not die on
   the first 529/503. Pre-fix only 429 retried; every other transient threw
   :provider-unavailable with ZERO retries."
  (doseq [status [529 503]]
    (it (str "single provider retries on " status " then throws :provider-unavailable")
        (let [[clock _] (mock-clock)
              r (llm/make-router
                  [{:id :solo :api-key "k" :base-url "http://solo" :models [{:name "m1"}]}]
                  {:clock clock
                   :rate-limit {:same-provider-delays-ms [0 0 0] ;; 3 retries, no real sleep
                                :fallback-after-ms 60000
                                :respect-retry-after? true
                                :fallback-provider? true}})
              calls (atom 0)]

          (try (router/with-provider-fallback r
                                              {}
                                              (fn [_ _]
                                                (swap! calls inc)
                                                (transient-error status)))
               (expect false "should have thrown")
               (catch clojure.lang.ExceptionInfo e
                 ;; initial attempt + 3 same-provider retries = 4 invocations.
                 (expect (= 4 @calls))
                 (expect (= :svar.llm/provider-unavailable (:type (ex-data e))))
                 (expect (= status (:status (ex-data e))))))))))

;; Regression, issue #162 (Blockether/vis): max_output_tokens was treated as a
;; transient stream failure, so the router sent the identical request four times.
(defdescribe
  with-provider-fallback-output-cap-not-retried-test
  (it
    "surfaces a provider-declared output cap after one call"
    (let [[clock _]
          (mock-clock)

          r
          (llm/make-router [{:id :solo :api-key "k" :base-url "http://solo" :models [{:name "m1"}]}]
                           {:clock clock
                            :rate-limit {:same-provider-delays-ms [0 0 0]
                                         :fallback-after-ms 60000
                                         :respect-retry-after? true
                                         :fallback-provider? true}})

          calls
          (atom 0)

          thrown
          (try (router/with-provider-fallback
                 r
                 {}
                 (fn [_ _]
                   (swap! calls inc)
                   (throw (ex-info
                            "Stream ended with incomplete response, reason: max_output_tokens"
                            {:type :svar.llm/max-tokens-exceeded
                             :stream? true
                             :reason "max_output_tokens"
                             :content-acc-len 0
                             :reasoning-acc-len 0}))))
               nil
               (catch clojure.lang.ExceptionInfo e e))]

      (expect (= 1 @calls))
      (expect (= :svar.llm/max-tokens-exceeded (:type (ex-data thrown))))
      (expect (= "max_output_tokens" (:reason (ex-data thrown)))))))

(defdescribe
  with-provider-fallback-524-cloudflare-retried-test
  "pi parity: Cloudflare 524 (origin connection timeout) is a transient upstream
   failure, so it must run the same-provider backoff schedule like any other 5xx.
   Pre-fix 524 was absent from :transient-status-codes, so a single-provider tab
   threw :provider-unavailable on the first 524 with zero retries."
  (it "single provider retries on 524 then throws :provider-unavailable"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router
              [{:id :solo :api-key "k" :base-url "http://solo" :models [{:name "m1"}]}]
              {:clock clock
               :rate-limit {:same-provider-delays-ms [0 0 0]
                            :fallback-after-ms 60000
                            :respect-retry-after? true
                            :fallback-provider? true}})

            calls
            (atom 0)]

        (try (router/with-provider-fallback r
                                            {}
                                            (fn [_ _]
                                              (swap! calls inc)
                                              (transient-error 524)))
             (expect false "should have thrown")
             (catch clojure.lang.ExceptionInfo e
               ;; initial attempt + 3 same-provider retries = 4 invocations.
               (expect (= 4 @calls))
               (expect (= :svar.llm/provider-unavailable (:type (ex-data e))))
               (expect (= 524 (:status (ex-data e)))))))))

(defdescribe
  with-provider-fallback-quota-billing-429-not-retried-test
  "pi parity (NON_RETRYABLE_PROVIDER_LIMIT_ERROR): a 429 whose body names
   subscription/quota/billing EXHAUSTION (insufficient_quota, quota exceeded,
   monthly usage limit, billing) is a hard account state, NOT a transient
   throttle. It must NOT run the same-provider retry schedule — the original
   error surfaces immediately after a single attempt, so a burst-retry loop
   can't hammer an already-exhausted account."
  (doseq [body ["insufficient_quota" "quota exceeded" "monthly usage limit reached"
                "billing hard limit reached"]]
    (it (str "429 body '" body "' surfaces immediately with ZERO retries")
        (let [[clock _] (mock-clock)
              r (llm/make-router
                  [{:id :solo :api-key "k" :base-url "http://solo" :models [{:name "m1"}]}]
                  {:clock clock
                   :rate-limit {:same-provider-delays-ms [0 0 0]
                                :fallback-after-ms 60000
                                :respect-retry-after? true
                                :fallback-provider? true}})
              calls (atom 0)]

          (try (router/with-provider-fallback
                 r
                 {}
                 (fn [_ _]
                   (swap! calls inc)
                   (throw (ex-info "HTTP 429"
                                   {:type :svar.core/http-error :status 429 :body body}))))
               (expect false "should have thrown")
               (catch clojure.lang.ExceptionInfo e
                 ;; account-state error: exactly ONE attempt, no same-provider retries,
                 ;; and the original transient error is surfaced verbatim (not wrapped).
                 (expect (= 1 @calls))
                 (expect (= :svar.core/http-error (:type (ex-data e))))
                 (expect (= 429 (:status (ex-data e))))))))))

(defdescribe
  with-provider-fallback-statusless-wrapper-transient-retried-test
  "pi parity (RETRYABLE_PROVIDER_ERROR_PATTERN): a statusless / wrapper / gRPC
   transient whose signal lives only in the error TEXT — a gateway proxying an
   upstream failure ('Provider returned error'), a gRPC ResourceExhausted, or an
   explicit 'you can retry your request' — must run the same-provider backoff
   schedule. Pre-fix svar classified transients only by HTTP status + stream
   markers, so a statusless burst threw :provider-unavailable on the first hit
   with ZERO retries (the Vis 'Provider unavailable' symptom for gateways that
   don't propagate a 5xx into ex-data)."
  (doseq [msg ["Provider returned error" "upstream error: Service Unavailable"
               "RESOURCE_EXHAUSTED for model" "you can retry your request"]]
    (it (str "single provider retries on statusless '" msg "' then throws :provider-unavailable")
        (let [[clock _] (mock-clock)
              r (llm/make-router
                  [{:id :solo :api-key "k" :base-url "http://solo" :models [{:name "m1"}]}]
                  {:clock clock
                   :rate-limit {:same-provider-delays-ms [0 0 0]
                                :fallback-after-ms 60000
                                :respect-retry-after? true
                                :fallback-provider? true}})
              calls (atom 0)]

          (try (router/with-provider-fallback r
                                              {}
                                              (fn [_ _]
                                                (swap! calls inc)
                                                (throw (ex-info msg
                                                                {:type :svar.core/http-error}))))
               (expect false "should have thrown")
               (catch clojure.lang.ExceptionInfo e
                 ;; initial attempt + 3 same-provider retries = 4 invocations.
                 (expect (= 4 @calls))
                 (expect (= :svar.llm/provider-unavailable (:type (ex-data e))))))))))

(defdescribe
  with-provider-fallback-client-4xx-transient-text-not-retried-test
  "Hardening for the statusless message fallback: a DEFINITIVE client error
   (4xx except 429) whose body happens to contain transient wording ('internal
   server error') must NOT be dragged into the same-provider retry schedule — the
   4xx status gate wins, so it surfaces after exactly ONE attempt."
  (it "401 with 'internal server error' body surfaces immediately with ZERO retries"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router
              [{:id :solo :api-key "k" :base-url "http://solo" :models [{:name "m1"}]}]
              {:clock clock
               :rate-limit {:same-provider-delays-ms [0 0 0]
                            :fallback-after-ms 60000
                            :respect-retry-after? true
                            :fallback-provider? true}})

            calls
            (atom 0)]

        (try (router/with-provider-fallback r
                                            {}
                                            (fn [_ _]
                                              (swap! calls inc)
                                              (throw (ex-info "HTTP 401"
                                                              {:type :svar.core/http-error
                                                               :status 401
                                                               :body "internal server error"}))))
             (expect false "should have thrown")
             (catch clojure.lang.ExceptionInfo e
               (expect (= 1 @calls))
               (expect (= 401 (:status (ex-data e)))))))))

;; =============================================================================
;; Tier 1 — Circuit breaker state machine
;; =============================================================================

(defdescribe
  circuit-breaker-open-on-threshold-test
  "5 consecutive failures on the same provider flip CB :closed → :open. Once
   open, the provider is skipped during selection."
  (it "5 transient failures open the CB; 6th attempt skips P1 and uses P2"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                             {:clock clock
                              :failure-threshold 5
                              :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})]

        ;; Drive 5 P1 failures (each attempt also falls through to P2 success).
        (dotimes [_ 5]
          (router/with-provider-fallback r
                                         {:strategy :root}
                                         (fn [provider _model]
                                           (case (:id provider)
                                             :p1
                                             (transient-error 503)

                                             :p2
                                             (success-result 10)))))
        ;; P1's CB should now be open; the next call should skip P1 entirely
        ;; and go straight to P2 with no routing trace.
        (let [result (router/with-provider-fallback r
                                                    {:strategy :root}
                                                    (fn [_ _]
                                                      (success-result 10)))]
          (expect (= :p2 (:routed/provider-id result)))
          (expect (nil? (:routed/trace result)))))))

(defdescribe
  circuit-breaker-half-open-cycle-test
  "After `:recovery-ms` elapses the CB effectively reports `:half-open`; a
   successful probe closes it; a failed probe immediately re-opens it."
  (it
    "open → half-open (time) → closed (probe success)"
    (let [[clock clock-atom]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 2
                            :recovery-ms 10000
                            :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})]

      ;; Open the CB on P1 by pushing 2 failures.
      (dotimes [_ 2]
        (router/with-provider-fallback r
                                       {:strategy :root}
                                       (fn [provider _]
                                         (case (:id provider)
                                           :p1
                                           (transient-error 503)

                                           :p2
                                           (success-result 10)))))
      ;; CB should be open — verify P1 is skipped.
      (let [skipped (router/with-provider-fallback r
                                                   {:strategy :root}
                                                   (fn [_ _]
                                                     (success-result 10)))]
        (expect (= :p2 (:routed/provider-id skipped))))
      ;; Advance clock past recovery → CB transitions to :half-open on next read.
      (advance! clock-atom 11000)
      ;; Probe succeeds → CB back to :closed; P1 wins again.
      (let [probe (router/with-provider-fallback r
                                                 {:strategy :root}
                                                 (fn [_ _]
                                                   (success-result 10)))]
        (expect (= :p1 (:routed/provider-id probe))))))
  (it
    "half-open → open on single probe failure"
    (let [[clock clock-atom]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 2
                            :recovery-ms 10000
                            :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})]

      ;; Open CB
      (dotimes [_ 2]
        (router/with-provider-fallback r
                                       {:strategy :root}
                                       (fn [provider _]
                                         (case (:id provider)
                                           :p1
                                           (transient-error 503)

                                           :p2
                                           (success-result 10)))))
      ;; Advance to half-open
      (advance! clock-atom 11000)
      ;; Probe P1 → fails again; CB should immediately re-open for another recovery-ms
      (router/with-provider-fallback r
                                     {:strategy :root}
                                     (fn [provider _]
                                       (case (:id provider)
                                         :p1
                                         (transient-error 503)

                                         :p2
                                         (success-result 10))))
      ;; P1 should still be skipped — just advancing 1 second is not enough,
      ;; CB is open again for recovery-ms.
      (advance! clock-atom 1000)
      (let [still-skipped (router/with-provider-fallback r
                                                         {:strategy :root}
                                                         (fn [_ _]
                                                           (success-result 10)))]
        (expect (= :p2 (:routed/provider-id still-skipped)))))))

;; =============================================================================
;; Tier 2 — `:optimize` dials pick the right model for real
;; =============================================================================

(defdescribe
  optimize-cost-by-real-pricing-test
  "Bug #1 regression: `:optimize :cost` must consult the real pricing table
   attached by `normalize-provider`, not the never-populated `:cost` tier tag.
   Regression pins the new pricing-driven sort."
  (it "picks gpt-5-mini ($2.25/M blended) over gpt-4o ($12.50/M blended)"
      (let [r (llm/make-router
                [{:id :openai :api-key "k" :models [{:name "gpt-4o"} {:name "gpt-5-mini"}]}])]
        (let [[_ model] (router/select-provider r {:prefer :cost})]
          (expect (= "gpt-5-mini" (:name model))))))
  (it "picks cheaper model across providers"
      (let [r (llm/make-router [;; openai gpt-5-mini: 0.25 + 2.00 = 2.25
                                {:id :openai :api-key "k" :models [{:name "gpt-5-mini"}]}
                                ;; openrouter glm-4.6v: 0.30 + 0.90 = 1.20 (cheaper)
                                {:id :zai :api-key "k" :models [{:name "glm-4.6v"}]}])]
        (let [[provider model] (router/select-provider r {:prefer :cost})]
          (expect (= :zai (:id provider)))
          (expect (= "glm-4.6v" (:name model)))))))

(defdescribe
  optimize-intelligence-cross-provider-test
  "Bug #2 regression: `:optimize :intelligence` picks the frontier model
   across the whole fleet, with provider priority as a tiebreaker within
   the same tier — not a dominant sort key that buries cross-provider
   frontier models behind lower-tier high-priority ones."
  (it "frontier in low-priority provider wins over high-tier in high-priority"
      (let [r (llm/make-router [;; priority 0: only `:high` model
                                {:id :openai :api-key "k" :models [{:name "gpt-4o"}]}
                                ;; priority 1: `:frontier`
                                {:id :anthropic :api-key "k" :models [{:name "claude-opus-4-5"}]}])]
        (let [[provider model] (router/select-provider r {:prefer :intelligence})]
          (expect (= :anthropic (:id provider)))
          (expect (= "claude-opus-4-5" (:name model))))))
  (it "provider priority tiebreaks WITHIN the same tier"
      (let [r (llm/make-router [;; both frontier — provider-a (priority 0) wins tiebreak
                                {:id :openai :api-key "k" :models [{:name "gpt-5"}]}
                                {:id :anthropic :api-key "k" :models [{:name "claude-opus-4-5"}]}])]
        (let [[provider _] (router/select-provider r {:prefer :intelligence})]
          (expect (= :openai (:id provider)))))))

(defn- ranking-provider
  [i rank]
  {:id i
   :priority rank
   :root "root"
   :models [{:name "root" :pricing {:input rank}}
            {:name "alternative" :pricing {:input (inc rank)}}]})

(defn- masked? [mask i] (bit-test (long mask) (int i)))

(defn- rank-by-sort
  [r prefs]
  (first (sort-by (#'router/candidate-sort-key prefs)
                  (for [p
                        (:providers r)

                        :let [id
                              (:id p)]
                        :when (and (not (contains? (:exclude-providers prefs) id))
                                   (or (not (:force-provider prefs)) (= (:force-provider prefs) id))
                                   (not= :open (get-in @(:state r) [id :cb-state])))
                        :let [m
                              (#'router/resolve-model p prefs)]
                        :when m]

                    [p m]))))

(defdescribe
  provider-selection-equivalence-test
  (it
    "selects and claims the same eligible route as stable sorting"
    (let [exhaustive
          (for [n
                (range 5)

                :let [masks
                      (range (bit-shift-left 1 n))]
                open
                masks

                excluded
                masks

                ranks
                masks]

            [n open excluded ranks])

          random
          (java.util.Random. 724)

          large
          (for [n
                [32 64 128]

                _
                (range 8)]

            [n (.nextLong random) (.nextLong random) (.nextLong random)])]

      (doseq [[n open excluded ranks]
              (concat exhaustive large)

              :let [providers
                    (mapv #(ranking-provider % (if (masked? ranks %) 1 0)) (range n))

                    state
                    (into {}
                          (for [i
                                (range n)

                                :when (masked? open i)]

                            [i {:cb-state :open :cb-open-until 1000}]))

                    prefs
                    {:prefer :cost
                     :exclude-providers (into #{} (filter #(masked? excluded %)) (range n))}]
              prefs
              [prefs (assoc prefs :provider-order [3 1 0])
               (assoc prefs
                 :force-provider 0
                 :exclude-models #{"root"})
               (assoc prefs
                 :prefer nil
                 :strategy :root)]]

        (let [r
              {:providers providers :state (atom state) :clock (constantly 20) :window-ms 60}

              route
              (rank-by-sort r prefs)

              expected-state
              (if route (assoc-in state [(get-in route [0 :id]) :requests] [20]) state)]

          (expect (= route (router/select-provider r prefs)))
          (expect (= state @(:state r)))
          (expect (= route (#'router/select-and-claim! r prefs)))
          (expect (= expected-state @(:state r)))))))
  (it "keeps stable sort behavior with a NaN price in the ranking"
      (let [providers
            (mapv ranking-provider (range 3) (range 3))

            providers
            (-> providers
                (assoc-in [0 :models 0 :pricing :input] 2.0)
                (assoc-in [1 :models 0 :pricing :input] ##NaN)
                (assoc-in [2 :models 0 :pricing :input] 1.0))

            r
            {:providers providers :state (atom {}) :clock (constantly 20) :window-ms 60}

            prefs
            {:prefer :cost :strategy :root}]

        (expect (= (rank-by-sort r prefs) (router/select-provider r prefs)))))
  (it "uses the new circuit state after a claim loses its compare-and-set"
      (let [state
            (atom {})

            clock-reads
            (atom 0)

            ;; Change the state after the first snapshot is read. The first
            ;; claim fails; the next must record only a request for provider 1.
            clock
            (fn []
              (when (= 1 (swap! clock-reads inc))
                (swap! state assoc 0 {:cb-state :open :cb-open-until 1000}))
              20)

            providers
            (mapv #(ranking-provider % %) (range 2))

            r
            {:providers providers :state state :clock clock :window-ms 60}

            [winner _]
            (#'router/select-and-claim! r {:strategy :root})]

        (expect (= 1 (:id winner)))
        (expect (= {0 {:cb-state :open :cb-open-until 1000} 1 {:requests [20]}} @state)))))

(defdescribe
  anthropic-coding-plan-default-model-test
  (it "prepends Claude Opus 5.5 to existing subscription provider configs"
      (let [r
            (llm/make-router [{:id :anthropic-coding-plan
                               :api-key "sk-ant-oat01-test"
                               :models [{:name "claude-opus-4-6"} {:name "claude-sonnet-4-6"}]}])

            provider
            (first (:providers r))]

        (expect (= "claude-opus-5-5" (:root provider)))
        ;; `:anthropic-coding-plan` prepends its FULL default catalog,
        ;; deduped against the caller's configured models.
        (expect (= ["claude-opus-5-5" "claude-sonnet-5-5" "claude-haiku-5-5" "claude-fable-5-2"
                    "claude-opus-4-6" "claude-sonnet-4-6"]
                   (mapv :name (:models provider))))
        (expect (= :anthropic (:api-style provider)))
        (expect
          (= {:input 4.0 :cached-input 0.2 :cache-write-5m 5.0 :cache-write-1h 8.0 :output 20.0}
             (select-keys (get-in provider [:models 0 :pricing])
                          [:input :cached-input :cache-write-5m :cache-write-1h :output])))))
  (it "surfaces Claude Fable 5.2 context, thinking and pricing"
      (let [entry
            (router/provider-model-entry :anthropic-coding-plan "claude-fable-5-2")

            model
            (router/provider-model-metadata :anthropic-coding-plan {:name "claude-fable-5-2"})]

        (expect (= 1000000 (:context entry)))
        (expect (= :frontier (:intelligence model)))
        (expect (= :anthropic-thinking (:reasoning-style model)))
        (expect
          (= {:input 8.0 :cached-input 0.2 :cache-write-5m 10.0 :cache-write-1h 16.0 :output 40.0}
             (select-keys (:pricing entry)
                          [:input :cached-input :cache-write-5m :cache-write-1h :output]))))))

;; =============================================================================
;; Tier 3 — `:reasoning` integrates with routing (selection filter)
;; =============================================================================

(defdescribe
  reasoning-filter-selects-capable-model-test
  "Bug #3 regression: `:reasoning :deep` must FILTER the candidate set to
   reasoning-capable models, otherwise `{:optimize :cost :reasoning :deep}`
   would pick a cheap non-reasoning model and silently drop `:deep`.

   Uses `:openai` provider id so models get real pricing + reasoning metadata
   attached by `normalize-provider`."
  (it "`:reasoning :deep` + `:optimize :cost` picks cheapest *reasoning-capable*"
      ;; OpenAI fleet with a mix of reasoning and non-reasoning models at
      ;; different price points:
      ;;   gpt-4o   — 2.50 + 10.00 = $12.50/M blended,  NOT reasoning
      ;;   gpt-5-mini — 0.25 + 2.00 = $2.25/M blended,   reasoning
      ;;   gpt-5.1  — 1.25 + 10.00 = $11.25/M blended,  reasoning
      (let [r (llm/make-router [{:id :openai
                                 :api-key "k"
                                 :models [{:name "gpt-4o"} {:name "gpt-5-mini"}
                                          {:name "gpt-5.1"}]}])]
        ;; Without filter, cheapest-by-pricing wins: gpt-5-mini ($2.25)
        (let [[_ model] (router/select-provider r {:prefer :cost})]
          (expect (= "gpt-5-mini" (:name model))))
        ;; With :reasoning :deep filter, still gpt-5-mini (it IS reasoning-capable, cheapest)
        (let [{:keys [prefs]} (router/resolve-routing r {:optimize :cost :reasoning :deep})
              [_ model] (router/select-provider r prefs)]

          (expect (= "gpt-5-mini" (:name model))))))
  (it "`:reasoning :deep` filters OUT a non-reasoning model even when it's cheapest"
      ;; Construct a case where the cheapest model is explicitly NOT reasoning,
      ;; to prove the filter actually changes selection:
      ;;   gpt-4o (non-reasoning, $12.50)
      ;;   gpt-5-mini (reasoning, $0.25 + $2.00 = $2.25)
      ;;   gpt-5.1 (reasoning, $1.25 + $10.00) — reasoning-capable
      ;; Without the filter gpt-5-mini wins anyway (both cheapest AND reasoning),
      ;; but swap the scenario: explicit pricing on a synthetic fixture where
      ;; the cheapest happens to be non-reasoning.
      (let [r (llm/make-router [{:id :synthetic
                                 :api-key "k"
                                 :base-url "http://x"
                                 :models [{:name "cheap-dumb"
                                           :pricing {:input 0.10 :output 0.20}
                                           :intelligence :low
                                           :speed :fast
                                           :capabilities #{:chat}}
                                          {:name "pricey-smart"
                                           :pricing {:input 2.00 :output 5.00}
                                           :intelligence :high
                                           :speed :medium
                                           :capabilities #{:chat}
                                           :reasoning? true
                                           :reasoning-style :openai-effort}]}])]
        ;; Without filter — cheapest wins (dumb but cheap)
        (let [[_ model] (router/select-provider r {:prefer :cost})]
          (expect (= "cheap-dumb" (:name model))))
        ;; With :reasoning — filter excludes cheap-dumb, forces pricey-smart
        (let [{:keys [prefs]} (router/resolve-routing r {:optimize :cost :reasoning :deep})
              [_ model] (router/select-provider r prefs)]

          (expect (= "pricey-smart" (:name model))))))
  (it "`:reasoning :deep` WITHOUT optimize routes the root model best-effort"
      ;; Single-provider / local case (e.g. LM Studio): requesting a reasoning
      ;; level must NOT block routing — the root model is honored and reasoning is
      ;; applied iff it supports it. Previously this returned nil → the user saw
      ;; "all providers exhausted" on a non-reasoning local model.
      (let [r (llm/make-router
                [{:id :openai :api-key "k" :models [{:name "gpt-4o"} {:name "gpt-4.1"}]}])]
        (let [{:keys [prefs]} (router/resolve-routing r {:reasoning :deep})
              [_ model] (router/select-provider r prefs)]

          (expect (= "gpt-4o" (:name model))))))
  (it "`:reasoning :deep` + `:optimize` with zero reasoning-capable models returns nil"
      ;; When svar is choosing among models (optimize/prefer), the reasoning
      ;; filter still applies so depth is not silently dropped — there is simply
      ;; nothing reasoning-capable to pick here.
      (let [r (llm/make-router
                [{:id :openai :api-key "k" :models [{:name "gpt-4o"} {:name "gpt-4.1"}]}])]
        (let [{:keys [prefs]} (router/resolve-routing r {:optimize :cost :reasoning :deep})
              selection (router/select-provider r prefs)]

          (expect (nil? selection))))))

;; =============================================================================
;; Rolling request/token observability never gates provider admission
;; =============================================================================

(defn- seed-requests!
  "Manually seed a provider's `:requests` window with `n` timestamps clustered
   at `now`. Used to drive rate-limit gates without actually making API calls."
  [router provider-id now n]
  (swap! (:state router) update-in
    [provider-id :requests]
    (fn [rs]
      (into (or rs []) (repeat n now)))))

(defn- seed-tokens!
  "Seed `:tokens` window with `entries` (each `{:ts long :n long}`)."
  [router provider-id entries]
  (swap! (:state router) update-in
    [provider-id :tokens]
    (fn [ts]
      (into (or ts []) entries))))

(defdescribe
  catalog-rate-metadata-does-not-gate-test
  "Provider-specific limits come from upstream responses, not guessed config."
  (it "ignores configured RPM when selecting a provider"
      (let [[clock clock-atom]
            (mock-clock)

            r
            (llm/make-router
              [{:id :p1 :api-key "k" :base-url "http://p1" :rpm 3 :models [{:name "m1"}]}
               {:id :p2 :api-key "k" :base-url "http://p2" :rpm 3 :models [{:name "m2"}]}]
              {:clock clock})

            _
            (advance! clock-atom 1000)

            _
            (seed-requests! r :p1 @clock-atom 3)

            result
            (router/with-provider-fallback r
                                           {}
                                           (fn [_ _]
                                             (success-result 10)))]

        (expect (= :p1 (:routed/provider-id result)))))
  (it "ignores configured TPM when selecting a provider"
      (let [[clock clock-atom]
            (mock-clock)

            r
            (llm/make-router
              [{:id :p1 :api-key "k" :base-url "http://p1" :tpm 100 :models [{:name "m1"}]}
               {:id :p2 :api-key "k" :base-url "http://p2" :tpm 100 :models [{:name "m2"}]}]
              {:clock clock})

            _
            (seed-tokens! r :p1 [{:ts @clock-atom :n 500}])]

        (expect (= :p1
                   (:routed/provider-id (router/with-provider-fallback r
                                                                       {}
                                                                       (fn [_ _]
                                                                         (success-result 10)))))))))

(defdescribe select-and-claim-updates-observability-window-test
             "Successful calls retain rolling request/token counts without gating."
             (it "successful call appends a request timestamp to the winning provider"
                 (let [[clock clock-atom]
                       (mock-clock)

                       r
                       (llm/make-router
                         [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]
                         {:clock clock})

                       _
                       (advance! clock-atom 1234)

                       _
                       (router/with-provider-fallback r
                                                      {}
                                                      (fn [_ _]
                                                        (success-result 50)))

                       ps
                       (get @(:state r) :p1)]

                   (expect (= 1 (count (:requests ps))))
                   ;; timestamp matches clock at claim time
                   (let [ts (first (:requests ps))]
                     (expect (= 1234 (if (map? ts) (:ts ts) ts))))
                   ;; tokens recorded too
                   (expect (pos? (reduce + 0 (map :n (:tokens ps))))))))

;; =============================================================================
;; Budget — check + record + ex-info shape
;; =============================================================================

(defdescribe
  budget-check-exhausted-test
  "`budget-check!` runs at the start of every `with-provider-fallback` call.
   It throws `:svar/budget-exhausted` with `:budget`/`:spent` ex-data when
   either token or cost ceiling is reached."
  (it "throws when :max-tokens has been hit"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]
                             {:clock clock :budget {:max-tokens 100}})]

        ;; Pre-fill the budget-state to exhausted
        (reset! (:budget-state r) {:total-tokens 100 :total-cost 0.0})
        (try (router/with-provider-fallback r
                                            {}
                                            (fn [_ _]
                                              (success-result 10)))
             (expect false "should have thrown budget-exhausted")
             (catch clojure.lang.ExceptionInfo e
               (expect (= :svar/budget-exhausted (:type (ex-data e))))
               (expect (= {:max-tokens 100} (:budget (ex-data e))))
               (expect (= 100 (get-in (ex-data e) [:spent :tokens])))
               (expect (re-find #"(?i)token" (.getMessage e)))))))
  (it "throws when :max-cost has been hit (cost-exhausted message)"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]
                             {:clock clock :budget {:max-cost 0.01}})]

        (reset! (:budget-state r) {:total-tokens 0 :total-cost 0.05})
        (try (router/with-provider-fallback r
                                            {}
                                            (fn [_ _]
                                              (success-result 10)))
             (expect false "should have thrown")
             (catch clojure.lang.ExceptionInfo e
               (expect (= :svar/budget-exhausted (:type (ex-data e))))
               (expect (re-find #"(?i)cost" (.getMessage e)))))))
  (it "does NOT throw when budget has headroom"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]
                             {:clock clock :budget {:max-tokens 10000 :max-cost 10.0}})]

        (let [result (router/with-provider-fallback r
                                                    {}
                                                    (fn [_ _]
                                                      (success-result 50)))]
          (expect (= :p1 (:routed/provider-id result)))))))

(defdescribe
  budget-record-accrues-tokens-and-cost-test
  "`budget-record!` accumulates `:total-tokens` and `:total-cost` in
   `:budget-state`, using `provider-model-pricing` for the USD calc.

   Uses :openai + gpt-4o so pricing is attached by `normalize-provider`:
   `gpt-4o = {:input 2.50 :output 10.00}` USD per 1M tokens."
  (it "accrues token counts and USD cost after a successful call"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :openai :api-key "k" :models [{:name "gpt-4o"}]}]
                             {:clock clock :budget {:max-tokens 10000000 :max-cost 100.0}})

            _
            (router/with-provider-fallback
              r
              {:strategy :root}
              (fn [_ _]
                ;; 1000 prompt + 2000 completion, total matches
                {:result {:answer "ok"}
                 :api-usage {:input-tokens 1000 :output-tokens 2000 :total-tokens 3000}}))

            spent
            @(:budget-state r)]

        ;; Tokens: sum of prompt + completion = 3000
        (expect (= 3000 (:total-tokens spent)))
        ;; Cost: 1000/1M * $2.50 + 2000/1M * $10.00 = 0.0025 + 0.02 = 0.0225
        (let [expected-cost (+ (* (/ 1000.0 1e6) 2.50) (* (/ 2000.0 1e6) 10.00))]
          (expect (< (Math/abs (- (:total-cost spent) expected-cost)) 0.0001)))))
  (it "router-stats exposes budget limit and spent"
      (let [[clock _]
            (mock-clock)

            r
            (llm/make-router [{:id :openai :api-key "k" :models [{:name "gpt-4o"}]}]
                             {:clock clock :budget {:max-tokens 5000 :max-cost 1.0}})

            _
            (router/with-provider-fallback
              r
              {:strategy :root}
              (fn [_ _]
                {:result {} :api-usage {:input-tokens 100 :output-tokens 50 :total-tokens 150}}))

            stats
            (router/router-stats r)]

        (expect (= {:max-tokens 5000 :max-cost 1.0} (get-in stats [:budget :limit])))
        (expect (= 150 (get-in stats [:budget :spent :total-tokens])))
        (expect (pos? (get-in stats [:budget :spent :total-cost]))))))

;; =============================================================================
;; 429 vs 500 — CB uses `:cooldown-ms` for rate-limit, `:recovery-ms` for
;; generic transient errors. Defaults are equal but configurable separately.
;; =============================================================================

(defdescribe
  cb-429-vs-500-recovery-branch-test
  "The CB `:cb-open-until` timestamp is driven by `:cooldown-ms` for HTTP 429
   (rate-limit) and by `:recovery-ms` for other transient errors (500/502/...).
   Wire them to distinct values and verify the open-until picks the right one."
  (it
    "429 failure uses :cooldown-ms"
    (let [[clock clock-atom]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 1
                            :cooldown-ms 7777 ;; 429-specific
                            :recovery-ms 99999
                            :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})

          ;; 500-specific
          _
          (advance! clock-atom 0)

          _
          (router/with-provider-fallback r
                                         {:strategy :root}
                                         (fn [provider _]
                                           (case (:id provider)
                                             :p1
                                             (transient-error 429)

                                             ;; rate-limit branch
                                             :p2
                                             (success-result 10))))

          p1-state
          (get @(:state r) :p1)]

      (expect (= :open (:cb-state p1-state)))
      (expect (= 7777 (:cb-open-until p1-state)))))
  (it
    "500 failure uses :recovery-ms"
    (let [[clock clock-atom]
          (mock-clock)

          r
          (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:clock clock
                            :failure-threshold 1
                            :cooldown-ms 7777
                            :recovery-ms 99999
                            :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})

          _
          (advance! clock-atom 0)

          _
          (router/with-provider-fallback r
                                         {:strategy :root}
                                         (fn [provider _]
                                           (case (:id provider)
                                             :p1
                                             (transient-error 503)

                                             ;; NOT 429 → recovery branch
                                             :p2
                                             (success-result 10))))

          p1-state
          (get @(:state r) :p1)]

      (expect (= :open (:cb-state p1-state)))
      (expect (= 99999 (:cb-open-until p1-state))))))

;; =============================================================================
;; regex-infer-metadata — fallback tier inference for unknown model names
;; =============================================================================

(defdescribe
  regex-infer-metadata-test
  "When a model name isn't in `KNOWN_MODEL_METADATA`, the router falls back
   to regex inference. These tests pin the pattern → tier mapping so adding
   a new model family to production doesn't silently misclassify.

   Private fn — access via `#'`. The patterns match LOWERCASED name."
  (let [infer #'router/regex-infer-metadata]
    (describe "`:medium :fast` family (mini/haiku/flash/lite/small/nano)"
              (it "mini suffix" (expect (= :medium (:intelligence (infer "custom-mini"))))))
    (describe "`:frontier :slow` family (reasoner / thinking)"
              (it "does not special-case obsolete o-series prefixes"
                  (expect (= :medium (:intelligence (infer "o1-new"))))
                  (expect (= :medium (:intelligence (infer "o3-super"))))
                  (expect (= :high (:intelligence (infer "o4-large")))))
              (it "reasoner keyword"
                  (expect (= :frontier (:intelligence (infer "custom-reasoner"))))))
    (describe "`:frontier :slow` opus/frontier family"
              (it "opus → frontier" (expect (= :frontier (:intelligence (infer "claude-opus-x"))))))
    (describe "`:high :medium` sonnet/pro/large family"
              (it "sonnet" (expect (= :high (:intelligence (infer "claude-sonnet-99"))))))
    (describe "`:medium :medium` default"
              (it "unknown name"
                  (expect (= :medium (:intelligence (infer "totally-random-model"))))))
    (describe "vision capability triggers"
              (it "claude pulls in :vision on :medium :fast path"
                  (expect (contains? (:capabilities (infer "claude-haiku-new")) :vision)))
              (it "glm*v pulls in :vision on default path"
                  (expect (contains? (:capabilities (infer "glm-8v")) :vision)))
              (it "plain o-series stays chat-only"
                  (expect (= #{:chat} (:capabilities (infer "o5-pro"))))))
    (describe "no :reasoning? flag from regex path"
              ;; Important: regex inference never sets :reasoning?. Unknown reasoning
              ;; models slip through as non-reasoning — document via test.
              (it "o-series inference leaves :reasoning? unset"
                  (expect (nil? (:reasoning? (infer "o5-new"))))))))

(defdescribe
  ask-with-reasoning-integration-test
  "End-to-end: `llm/ask!` routes the request through the reasoning filter so
   a mixed fleet cannot pick a non-reasoning model when `:reasoning` is set.
   Verifies the wiring from `ask!` → `routing-opts-with-reasoning` →
   `resolve-routing` → `resolve-model`."
  (it
    "reasoning filter reaches ask!'s provider selection"
    (let [captured
          (atom nil)

          ;; Synthetic fleet: cheapest is non-reasoning, forcing the filter
          ;; to change the selection vs. a pure `:cost` pass.
          r
          (llm/make-router [{:id :synth
                             :api-key "k"
                             :base-url "http://x"
                             :models [{:name "cheap-dumb"
                                       :pricing {:input 0.10 :output 0.20}
                                       :intelligence :low
                                       :speed :fast
                                       :capabilities #{:chat}}
                                      {:name "pricey-smart"
                                       :pricing {:input 2.00 :output 5.00}
                                       :intelligence :high
                                       :speed :medium
                                       :capabilities #{:chat}
                                       :reasoning? true
                                       :reasoning-style :openai-effort}]}])]

      (with-redefs [llm/ask!* (fn [_r opts]
                                (reset! captured opts)
                                {:result {:answer "ok"}
                                 :api-usage {:input-tokens 1 :output-tokens 1 :total-tokens 2}})]
        (llm/ask! r
                  {:spec {}
                   :messages [{:role "user" :content "hi"}]
                   :routing {:optimize :cost}
                   :reasoning :deep}))
      ;; Without :reasoning the router would have picked cheap-dumb; with it
      ;; the filter excludes cheap-dumb and pricey-smart wins despite being
      ;; ~25x more expensive.
      (expect (= "pricey-smart" (:model @captured))))))

(defdescribe
  provider-native-reasoning-effort-routing-test
  (let [supported {:type "effort" :values ["high" "max"]}]
    (it "skips unsupported candidates and attaches actual resolution evidence"
        (let [r (llm/make-router
                  [{:id :synth
                    :api-key "k"
                    :base-url "http://x"
                    :models [{:name "binary-only" :reasoning? true :reasoning-style :zai-thinking}
                             {:name "glm-5.2"
                              :reasoning? true
                              :reasoning-style :zai-effort
                              :reasoning-options [supported]}]}])
              calls (atom [])
              result (router/with-provider-fallback r
                                                    {:strategy :root :reasoning-effort "max"}
                                                    (fn [_provider model]
                                                      (swap! calls conj (:name model))
                                                      (success-result 12)))]

          (expect (= ["glm-5.2"] @calls))
          (expect (= "glm-5.2" (:routed/model result)))
          (expect (= {:requested "max"
                      :effective "max"
                      :supported ["high" "max"]
                      :wire-style :zai-effort
                      :extra-body {:thinking {:type "enabled"} :reasoning_effort "max"}}
                     (:routed/reasoning-effort result)))))
    (it "a transient compatible candidate can fall through past an incompatible one"
        (let [r (llm/make-router
                  [{:id :p1
                    :api-key "k"
                    :base-url "http://1"
                    :models [{:name "glm-a"
                              :reasoning? true
                              :reasoning-style :zai-effort
                              :reasoning-options [supported]}]}
                   {:id :p2
                    :api-key "k"
                    :base-url "http://2"
                    :models [{:name "binary" :reasoning? true :reasoning-style :zai-thinking}]}
                   {:id :p3
                    :api-key "k"
                    :base-url "http://3"
                    :models [{:name "glm-b"
                              :reasoning? true
                              :reasoning-style :zai-effort
                              :reasoning-options [supported]}]}]
                  {:rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})
              calls (atom [])
              result (router/with-provider-fallback
                       r
                       {:strategy :root :reasoning-effort "high"}
                       (fn [provider _model]
                         (swap! calls conj (:id provider))
                         (if (= :p1 (:id provider)) (transient-error 503) (success-result 12))))]

          (expect (= [:p1 :p3] @calls))
          (expect (= :p3 (:routed/provider-id result)))
          (expect (true? (:routed/fallback? result)))))
    (it "rejects unsupported effort before invoking a provider"
        (let [r (llm/make-router [{:id :synth
                                   :api-key "k"
                                   :base-url "http://x"
                                   :models [{:name "glm-5.2"
                                             :reasoning? true
                                             :reasoning-style :zai-effort
                                             :reasoning-options [supported]}]}])
              calls (atom 0)
              thrown (try (router/with-provider-fallback r
                                                         {:strategy :root
                                                          :reasoning-effort "medium"}
                                                         (fn [_ _]
                                                           (swap! calls inc)))
                          nil
                          (catch clojure.lang.ExceptionInfo e e))]

          (expect (= 0 @calls))
          (expect (= :svar/unsupported-reasoning-effort (:type (ex-data thrown))))
          (expect (= ["high" "max"] (:supported (ex-data thrown))))))))

(defdescribe
  rate-limited-provider-not-replayed-as-fallback-test
  ;; Regression: before this fix `with-provider-fallback` only tracked
  ;; `:exclude-providers` from format-errors. A rate-limit-budget-exhausted
  ;; provider stayed in the chain, so `select-and-claim!` would pick it
  ;; again on the next iteration and the trace showed bogus
  ;; `provider-fallback: codex/gpt-5.3 → codex/gpt-5.3` events.
  ;; Production sample (Vis conversation 2026-05-21):
  ;;   * Recap: Provider retry: openai-codex/gpt-5.3-codex — 429
  ;;   * Recap: Provider fallback: openai-codex/gpt-5.3-codex →
  ;;             openai-codex/gpt-5.3-codex — Exceptional status code: 429
  (it
    "excludes a rate-limit-exhausted provider on the next fallback iteration"
    (let [[clock-fn clock-atom]
          (mock-clock)

          calls
          (atom 0)

          f-429
          (fn [_p _m]
            (swap! calls inc)
            (advance! clock-atom 1)
            (throw (ex-info "rate-limited" {:type :svar.core/http-error :status 429})))

          r
          (llm/make-router
            [{:id :test :api-key "k" :base-url "http://x" :models [{:name "only-model"}]}]
            {:clock clock-fn
             :rate-limit {:same-provider-delays-ms [1]
                          :fallback-after-ms 5
                          :fallback-provider? true
                          :respect-retry-after? false}})

          result
          (try (router/with-provider-fallback r {} f-429)
               (catch Exception e {:thrown-type (:type (ex-data e)) :tried (:tried (ex-data e))}))]

      ;; ONE provider ever tried → `:provider-unavailable`, NOT the fleet-wide
      ;; `:all-providers-exhausted` (reserved for a real multi-provider walk).
      (expect (= :svar.llm/provider-unavailable (:thrown-type result)))
      ;; The offending provider must show up in `:tried` exactly once,
      ;; not be replayed back into the chain.
      (expect (= #{:test} (:tried result)))
      ;; Bounded retry count: configured delay schedule + cooldown wait,
      ;; not an infinite same-provider loop. Pre-fix this could blow past
      ;; 30+ calls on a single-model chain.
      (expect (< @calls 20)))))

(defdescribe
  rate-limit-retry-respects-thread-interrupt-test
  ;; Regression: pre-fix `handle-rate-limit-retries` slept on
  ;; `(async/<!! (async/timeout N))` and the surrounding `catch Exception`
  ;; swallowed `InterruptedException`, classifying the wake as the next
  ;; transient failure. User-driven cancellation (Vis `Esc`) therefore
  ;; failed to break out of the retry loop — reproduced live in the same
  ;; 2026-05-21 codex incident where pressing Esc had no visible effect.
  (it
    "propagates InterruptedException out of the retry sleep instead of treating it as a retryable error"
    (let [worker-thread
          (atom nil)

          slow-f
          (fn [_p _m]
            (reset! worker-thread (Thread/currentThread))
            (throw (ex-info "slow" {:type :svar.core/http-error :status 429})))

          r
          (llm/make-router [{:id :slow :api-key "k" :base-url "http://x" :models [{:name "m"}]}]
                           ;; Long delays + long budget so the retry loop WOULD sleep
                           ;; for tens of seconds if interrupts were swallowed.
                           {:rate-limit {:same-provider-delays-ms [60000]
                                         :fallback-after-ms 120000
                                         :fallback-provider? true
                                         :respect-retry-after? false}})

          start
          (System/currentTimeMillis)

          worker
          (future (try (router/with-provider-fallback r {} slow-f)
                       :no-exception
                       (catch InterruptedException _ :interrupted)
                       (catch Exception e
                         {:class (.getSimpleName (class e))
                          :has-interrupt-cause? (boolean (loop [^Throwable t (.getCause e)]
                                                           (cond (nil? t) false
                                                                 (instance? InterruptedException t)
                                                                 true
                                                                 :else (recur (.getCause t)))))})))]

      ;; Wait briefly for the worker to enter the retry sleep.
      (loop [n 0]
        (cond (some? @worker-thread) :ready
              (>= n 50) (throw (ex-info "worker never started" {}))
              :else (do (Thread/sleep 20) (recur (inc n)))))
      ;; Interrupt the carrier; the retry loop must wake immediately,
      ;; not consume the full 60s sleep budget.
      (.interrupt ^Thread @worker-thread)
      (let [outcome
            (deref worker 3000 :timeout)

            elapsed
            (- (System/currentTimeMillis) start)]

        (expect (not= :timeout outcome))
        (expect (not= :no-exception outcome))
        ;; <2s = orders of magnitude under the 60s configured retry sleep,
        ;; so we know the interrupt escaped the loop instead of being
        ;; absorbed.
        (expect (< elapsed 2000))))))

;; =============================================================================
;; Model-unsupported fallback — provider advertises a model but rejects it at
;; inference (400/404 `model_not_supported`). Route to a sibling model by NAME
;; instead of failing the whole call. Regression: Copilot `grok-code-fast-1`.
;; =============================================================================

(defdescribe
  with-provider-fallback-model-unsupported-test
  "400/404 `model_not_supported` excludes the MODEL (not the provider) and
   retries a sibling — including on the same provider."
  (it
    "falls back to a sibling model on the SAME provider, excluding by name"
    (let [r
          (llm/make-router [{:id :copilot
                             :api-key "k"
                             :base-url "http://c"
                             :models [{:name "grok-code-fast-1"} {:name "gpt-5.4-mini"}]}])

          calls
          (atom [])

          live
          (atom [])

          result
          (router/with-provider-fallback r
                                         {:on-chunk #(swap! live conj %)}
                                         (fn [_provider model]
                                           (swap! calls conj (:name model))
                                           (if (= "grok-code-fast-1" (:name model))
                                             (model-unsupported-error)
                                             (success-result 100))))]

      ;; root (first) model tried, rejected, excluded; sibling served.
      (expect (= ["grok-code-fast-1" "gpt-5.4-mini"] @calls))
      (expect (= "gpt-5.4-mini" (:routed/model result)))
      (expect (:routed/fallback? result))
      (let [trace (:routed/trace result)]
        (expect (= trace @live))
        (expect (= [:llm.routing/model-fallback] (mapv :event/type trace)))
        (expect (= "grok-code-fast-1" (:from-model (last trace))))
        (expect (= "gpt-5.4-mini" (:to-model (last trace))))
        (expect (= :model-unsupported (:reason (last trace)))))))
  (it "falls back across providers when no sibling exists"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            calls
            (atom [])

            result
            (router/with-provider-fallback r
                                           {}
                                           (fn [provider model]
                                             (swap! calls conj [(:id provider) (:name model)])
                                             (if (= "m1" (:name model))
                                               (model-unsupported-error "model_not_supported")
                                               (success-result 100))))]

        (expect (= [[:p1 "m1"] [:p2 "m2"]] @calls))
        (expect (= "m2" (:routed/model result)))))
  (it "does NOT loop forever under :strategy :root (root honors exclusion)"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            calls
            (atom [])

            result
            (router/with-provider-fallback r
                                           {:strategy :root}
                                           (fn [provider model]
                                             (swap! calls conj [(:id provider) (:name model)])
                                             (if (= "m1" (:name model))
                                               (model-unsupported-error "no such model")
                                               (success-result 100))))]

        (expect (= [[:p1 "m1"] [:p2 "m2"]] @calls))
        (expect (= "m2" (:routed/model result)))))
  (it "an auth 400 is NOT mistaken for model-unsupported — it propagates"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            calls
            (atom [])]

        (expect (throws? clojure.lang.ExceptionInfo
                         #(router/with-provider-fallback r
                                                         {}
                                                         (fn [_provider model]
                                                           (swap! calls conj (:name model))
                                                           (auth-400-error)))))
        ;; Only the first model attempted; no fleet churn on a credential bug.
        (expect (= ["m1"] @calls))))
  (it "every model unsupported → throws the concrete upstream reason"
      (let [r
            (llm/make-router
              [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"} {:name "m2"}]}])

            thrown
            (try (router/with-provider-fallback r
                                                {}
                                                (fn [_provider _model]
                                                  (model-unsupported-error "model_not_supported")))
                 :no-throw
                 (catch clojure.lang.ExceptionInfo e e))]

        (expect (not= :no-throw thrown))
        (expect (= 400 (:status (ex-data thrown))))
        (expect (= #{"m1" "m2"} (:model-unsupported (ex-data thrown)))))))

(defdescribe
  provider-auth-fallback-test
  "Auth fallback is opt-in, provider-scoped, observable, and never replays after output."
  (it "falls across providers after an auth rejection when explicitly enabled"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            calls
            (atom [])

            live
            (atom [])

            result
            (router/with-provider-fallback
              r
              {:on-auth-error :fallback-provider :on-chunk #(swap! live conj %)}
              (fn [provider model]
                (swap! calls conj [(:id provider) (:name model)])
                (if (= :p1 (:id provider))
                  (throw (ex-info "OAuth access token has been revoked"
                                  {:type :svar.core/http-error :status 401}))
                  (success-result 100))))]

        (expect (= [[:p1 "m1"] [:p2 "m2"]] @calls))
        (expect (= :p2 (:routed/provider-id result)))
        (expect (:routed/fallback? result))
        (expect (= (:routed/trace result) @live))
        (expect (= [:authentication] (mapv :reason (:routed/trace result))))))
  (it "falls across providers for an expired token mislabelled as HTTP 429"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            calls
            (atom [])

            result
            (router/with-provider-fallback
              r
              {:on-auth-error :fallback-provider}
              (fn [provider model]
                (swap! calls conj [(:id provider) (:name model)])
                (if (= :p1 (:id provider))
                  (throw (ex-info "Token expired" {:type :svar.core/http-error :status 429}))
                  (success-result 100))))]

        (expect (= [[:p1 "m1"] [:p2 "m2"]] @calls))
        (expect (= :p2 (:routed/provider-id result)))
        (expect (= [:authentication] (mapv :reason (:routed/trace result))))))
  (it "breaks an explicit provider/model pin only after the pinned provider rejects auth"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            calls
            (atom [])

            result
            (router/with-provider-fallback
              r
              {:strategy :root
               :force-provider :p1
               :force-model "m1"
               :on-auth-error :fallback-provider}
              (fn [provider model]
                (swap! calls conj [(:id provider) (:name model)])
                (if (= :p1 (:id provider))
                  (throw (ex-info "Unauthorized" {:type :svar.core/http-error :status 401}))
                  (success-result 100))))]

        (expect (= [[:p1 "m1"] [:p2 "m2"]] @calls))
        (expect (= :p2 (:routed/provider-id result)))))
  (it "honors initial provider exclusions passed through public routing opts"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            {:keys [prefs]}
            (router/resolve-routing r {:exclude-providers #{:p1} :on-auth-error :fallback-provider})

            calls
            (atom [])

            result
            (router/with-provider-fallback r
                                           prefs
                                           (fn [provider model]
                                             (swap! calls conj [(:id provider) (:name model)])
                                             (success-result 100)))]

        (expect (= #{:p1} (:exclude-providers prefs)))
        (expect (= :fallback-provider (:on-auth-error prefs)))
        (expect (= [[:p2 "m2"]] @calls))
        (expect (= :p2 (:routed/provider-id result)))))
  (it "does not replay an auth-shaped error after visible reasoning output"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            calls
            (atom [])]

        (expect (throws? clojure.lang.ExceptionInfo
                         #(router/with-provider-fallback r
                                                         {:on-auth-error :fallback-provider}
                                                         (fn [provider _model]
                                                           (swap! calls conj (:id provider))
                                                           (throw (ex-info
                                                                    "Unauthorized"
                                                                    {:type :svar.core/http-error
                                                                     :status 401
                                                                     :reasoning-acc-len 7}))))))
        (expect (= [:p1] @calls))))
  (it "all-auth exhaustion preserves the concrete upstream error and attempt audit"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            thrown
            (try (router/with-provider-fallback
                   r
                   {:on-auth-error :fallback-provider}
                   (fn [provider _model]
                     (throw (ex-info (str "revoked " (name (:id provider)))
                                     {:type :svar.core/http-error :status 401}))))
                 :no-throw
                 (catch clojure.lang.ExceptionInfo e e))]

        (expect (not= :no-throw thrown))
        (expect (= 401 (:status (ex-data thrown))))
        (expect (= 2 (count (:attempts (ex-data thrown)))))
        (expect (= #{:p1 :p2} (:auth-failed (ex-data thrown))))))
  ;; Blockether/vis#402: p2 failed after the auth fallback, but its error named no
  ;; route, so the caller recorded the failure under the selected p1.
  (it "names the fallback provider on a later provider's failure"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}])

            thrown
            (try (router/with-provider-fallback
                   r
                   {:on-auth-error :fallback-provider}
                   (fn [provider _model]
                     (if (= :p1 (:id provider))
                       (throw (ex-info "Unauthorized" {:type :svar.core/http-error :status 401}))
                       (throw (ex-info
                                "Bad request"
                                {:type :svar.core/http-error :status 400 :request-id "req-1"})))))
                 :no-throw
                 (catch clojure.lang.ExceptionInfo e e))]

        (expect (not= :no-throw thrown))
        (expect (= 400 (:status (ex-data thrown))))
        (expect (= "req-1" (:request-id (ex-data thrown))))
        (expect (= "Bad request" (ex-message thrown)))
        (expect (= :p2 (:routed/provider-id (ex-data thrown))))
        (expect (= "m2" (:routed/model (ex-data thrown))))
        (expect (true? (:routed/fallback? (ex-data thrown))))
        (expect (= [:authentication] (mapv :reason (:routed/trace (ex-data thrown)))))))
  (it "keeps a first-attempt failure unchanged"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}])

            original
            (ex-info "Bad request" {:type :svar.core/http-error :status 400})

            thrown
            (try (router/with-provider-fallback r
                                                {}
                                                (fn [_ _]
                                                  (throw original)))
                 (catch clojure.lang.ExceptionInfo e e))]

        (expect (identical? original thrown)))))

(defdescribe
  provider-credential-refresh-test
  "An auth rejection is re-sent on the same provider with the credentials the caller's
   `:refresh-credentials` hook answers, before `:on-auth-error` applies."
  (it
    "re-sends with refreshed credentials before any fallback"
    (let [r
          (llm/make-router [{:id :p1 :api-key "old" :base-url "http://p1" :models [{:name "m1"}]}
                            {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                           {:auth-retry-delays-ms [0 0]})

          calls
          (atom [])

          asks
          (atom [])

          live
          (atom [])

          result
          (router/with-provider-fallback
            r
            {:on-auth-error :fallback-provider
             :on-chunk #(swap! live conj %)
             :refresh-credentials (fn [ask]
                                    (swap! asks conj
                                      (select-keys ask [:model :attempt :max-retries]))
                                    (assoc (:provider ask)
                                      :api-key "new"
                                      :base-url "http://p1-new"))}
            (fn [provider model]
              (swap! calls conj [(:id provider) (:api-key provider) (:name model)])
              (if (= "old" (:api-key provider))
                (throw (ex-info "Unauthorized" {:type :svar.core/http-error :status 401}))
                (success-result 100))))]

      (expect (= [[:p1 "old" "m1"] [:p1 "new" "m1"]] @calls))
      (expect (= [{:model "m1" :attempt 1 :max-retries 2}] @asks))
      (expect (= :p1 (:routed/provider-id result)))
      (expect (= "http://p1-new" (:routed/base-url result)))
      (expect (not (:routed/fallback? result)))
      (expect (= (:routed/trace result) @live))
      (expect (= [[:llm.routing/provider-retry :authentication 1 0]]
                 (mapv (juxt :event/type :reason :attempt :delay-ms) (:routed/trace result))))))
  (it "spends the retry schedule on a provider that keeps refusing, then crosses providers"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                              {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                             {:auth-retry-delays-ms [0 0]})

            calls
            (atom [])

            attempts
            (atom [])

            result
            (router/with-provider-fallback
              r
              {:on-auth-error :fallback-provider
               :refresh-credentials (fn [{:keys [provider attempt]}]
                                      (swap! attempts conj attempt)
                                      provider)}
              (fn [provider _model]
                (swap! calls conj (:id provider))
                (if (= :p1 (:id provider))
                  (throw (ex-info "Unauthorized" {:type :svar.core/http-error :status 401}))
                  (success-result 100))))]

        (expect (= [:p1 :p1 :p1 :p2] @calls))
        (expect (= [1 2] @attempts))
        (expect (= :p2 (:routed/provider-id result)))
        (expect (= [:llm.routing/provider-retry :llm.routing/provider-retry
                    :llm.routing/provider-fallback]
                   (mapv :event/type (:routed/trace result))))
        (expect (= :authentication (:reason (peek (:routed/trace result)))))))
  (it "keeps the rejection when the hook declines or throws"
      (doseq [hook [(constantly nil)
                    (fn [_]
                      (throw (ex-info "refresh broke" {})))]]
        (let [r (llm/make-router
                  [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}
                   {:id :p2 :api-key "k" :base-url "http://p2" :models [{:name "m2"}]}]
                  {:auth-retry-delays-ms [0 0]})
              calls (atom [])
              thrown (try (router/with-provider-fallback
                            r
                            {:refresh-credentials hook}
                            (fn [provider _model]
                              (swap! calls conj (:id provider))
                              (throw (ex-info "Unauthorized"
                                              {:type :svar.core/http-error :status 401}))))
                          :no-throw
                          (catch clojure.lang.ExceptionInfo e e))]

          (expect (= "Unauthorized" (ex-message thrown)))
          (expect (= [:p1] @calls)))))
  (it "never re-sends after visible output"
      (let [r
            (llm/make-router [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]
                             {:auth-retry-delays-ms [0 0]})

            asked
            (atom 0)

            calls
            (atom 0)]

        (expect (throws? clojure.lang.ExceptionInfo
                         #(router/with-provider-fallback r
                                                         {:refresh-credentials (fn [ask]
                                                                                 (swap! asked inc)
                                                                                 (:provider ask))}
                                                         (fn [_provider _model]
                                                           (swap! calls inc)
                                                           (throw (ex-info
                                                                    "Unauthorized"
                                                                    {:type :svar.core/http-error
                                                                     :status 401
                                                                     :content-acc-len 5}))))))
        (expect (= 1 @calls))
        (expect (zero? (long @asked)))))
  (it "keeps refreshed credentials for a later same-provider re-send"
      (let [r
            (llm/make-router [{:id :p1 :api-key "old" :base-url "http://p1" :models [{:name "m1"}]}]
                             {:auth-retry-delays-ms [0]
                              :stream-recovery-delays-ms [0]
                              :rate-limit {:same-provider-delays-ms [] :fallback-after-ms 0}})

            sent-keys
            (atom [])

            result
            (router/with-provider-fallback
              r
              {:refresh-credentials (fn [{:keys [provider]}]
                                      (assoc provider :api-key "new"))}
              (fn [provider _model]
                (swap! sent-keys conj (:api-key provider))
                (case (count @sent-keys)
                  1
                  (throw (ex-info "Unauthorized" {:type :svar.core/http-error :status 401}))

                  2
                  (throw (ex-info "semantic stall after reasoning"
                                  {:type :svar.core/stream-semantic-timeout
                                   :reasoning-acc-len 12
                                   :safe-to-restart? true}))

                  (success-result 100))))]

        (expect (= ["old" "new" "new"] @sent-keys))
        (expect (= [[:llm.routing/provider-retry :authentication]
                    [:llm.routing/provider-retry :stream-stalled]]
                   (mapv (juxt :event/type :reason) (:routed/trace result))))))
  (it "defaults to four re-sends, passes the hook through routing and turns off with []"
      (let [providers
            [{:id :p1 :api-key "k" :base-url "http://p1" :models [{:name "m1"}]}]

            hook
            (fn [ask]
              (:provider ask))

            asked
            (atom 0)]

        (expect (= [0 2400 3600 4800] (:auth-retry-delays-ms (llm/make-router providers))))
        (expect (= hook
                   (:refresh-credentials (:prefs (router/resolve-routing (llm/make-router providers)
                                                                         {:refresh-credentials
                                                                          hook})))))
        (expect (throws? clojure.lang.ExceptionInfo
                         #(router/with-provider-fallback
                            (llm/make-router providers {:auth-retry-delays-ms []})
                            {:refresh-credentials (fn [ask]
                                                    (swap! asked inc)
                                                    (:provider ask))}
                            (fn [_provider _model]
                              (throw (ex-info "Unauthorized"
                                              {:type :svar.core/http-error :status 401}))))))
        (expect (zero? (long @asked))))))

(defdescribe copilot-claude-dotted-or-dashed-test
             ;; Regression: vis's canonical Claude id is DASHED (claude-opus-4-8) but the
             ;; Copilot overlay (KNOWN_PROVIDER_MODELS) is keyed DOTTED (claude-opus-4.8).
             ;; A dashed name reaching the Copilot provider used to miss the overlay →
             ;; :api-style fell back to :openai-compatible-chat (/chat/completions, no
             ;; prompt cache) and Claude-on-Copilot 404'd. `model-key-variants` makes the
             ;; lookup tolerant so BOTH forms resolve to the native /v1/messages wire.
             (it "routes Claude-on-Copilot to the anthropic wire for dashed AND dotted ids"
                 (doseq [model-name ["claude-opus-4-8" "claude-opus-4.8" "claude-sonnet-4-6"
                                     "claude-sonnet-4.6" "claude-fable-5.2"]]
                   (let [p (router/normalize-provider
                             0
                             {:id :github-copilot :api-key "x" :models [{:name model-name}]})
                         m (first (:models p))]

                     (expect (= :anthropic (:api-style m)))
                     (expect (= :anthropic-thinking (:reasoning-style m))))))
             (it "model-key-variants tries as-is first, then dot↔dash version variants"
                 (expect (= ["claude-opus-4-8" "claude-opus-4.8"]
                            (router/model-key-variants "claude-opus-4-8")))
                 (expect (= ["claude-opus-4.8" "claude-opus-4-8"]
                            (router/model-key-variants "claude-opus-4.8")))
                 ;; GPT/glm dotted ids resolve as-is first (their catalog keys are dotted).
                 (expect (= "gpt-5.4" (first (router/model-key-variants "gpt-5.4"))))))

(defdescribe known-provider-default-models-test
             (it "uses curated OpenAI Codex defaults when caller omits :models"
                 (let [p (router/normalize-provider 0 {:id :openai-codex :api-key "x"})]
                   (expect (= ["gpt-6.2-sol" "gpt-6.2-astra"] (mapv :name (:models p))))
                   (let [by-name (into {} (map (juxt :name identity)) (:models p))
                         astra (get by-name "gpt-6.2-astra")]

                     (expect (= 500000 (:context (get by-name "gpt-6.2-sol"))))
                     (expect (= 272000 (:context astra)))
                     (expect (= :frontier (:intelligence astra)))
                     (expect (:reasoning? astra))
                     (expect (= [{:type "effort" :values ["low" "medium" "high" "xhigh" "max"]}]
                                (:reasoning-options astra)))))))

(defdescribe
  canonical-model-order-test
  (it "keeps every curated provider default list in canonical order"
      (doseq [pid
              (keys router/KNOWN_PROVIDERS)

              :let [models
                    (router/provider-default-models pid)]]

        (expect (= models (router/sort-models pid models)) (str pid))))
  (it "gives every MODEL_ORDER model a curated intelligence tier"
      (doseq [model (concat (:current router/MODEL_ORDER) (:previous router/MODEL_ORDER))]
        (expect (contains? #{:frontier :high :medium :low}
                           (:intelligence
                             (router/lookup-by-model-variants router/KNOWN_MODEL_METADATA model)))
                model)))
  (it "keeps each vendor's models together, newest version first, vendors by their best model"
      (expect (= ["claude-opus-5-5" "claude-opus-5" "claude-sonnet-5" "gpt-6.2-sol" "gpt-6.1-sol"
                  "kimi-k3" "glm-5.3" "glm-5.3-flash" "glm-4.7"]
                 (router/sort-models ["glm-4.7" "claude-opus-5" "glm-5.3-flash" "claude-sonnet-5"
                                      "gpt-6.1-sol" "glm-5.3" "kimi-k3" "gpt-6.2-sol"
                                      "claude-opus-5-5"]))))
  (it
    "separates a multi-vendor provider's vendors and ranks a newer version above an older flagship"
    ;; Copilot's picker used to interleave Claude and GPT, and gpt-6-luna sat below GPT-5.6.
    (expect (= ["claude-opus-5.5" "claude-sonnet-5.5" "claude-opus-5" "claude-sonnet-5"
                "gpt-6.1-sol" "gpt-6-luna" "gpt-6-sol" "gpt-5.6-sol" "gpt-5.6-terra" "gpt-5.5"]
               (router/sort-models :github-copilot
                                   ["gpt-5.5" "claude-sonnet-5" "gpt-6-luna" "claude-opus-5.5"
                                    "gpt-5.6-terra" "claude-sonnet-5.5" "gpt-6-sol" "claude-opus-5"
                                    "gpt-5.6-sol" "gpt-6.1-sol"]))))
  (it "matches vendor prefixes, dotted versions and letter case"
      (expect (= ["Claude-Opus-5-5" "claude-opus-4.6" "openai/gpt-6-sol"]
                 (router/sort-models ["claude-opus-4.6" "openai/gpt-6-sol" "Claude-Opus-5-5"]))))
  (it "places an unlisted model by version, then next to its models.dev family by release date"
      (let [newer
            {:name "claude-opus-5-6" :family "claude-opus" :release-date "2099-01-01"}

            same-version
            {:name "claude-opus-4-6-fast" :family "claude-opus" :release-date "2020-01-01"}

            older
            {:name "claude-opus-3-9" :family "claude-opus" :release-date "2020-01-01"}]

        (expect (= [newer "claude-opus-5-5" "gpt-6-sol"]
                   (router/sort-models ["gpt-6-sol" "claude-opus-5-5" newer])))
        (expect (= ["claude-opus-4-6" same-version "claude-sonnet-4-6"]
                   (router/sort-models [same-version "claude-sonnet-4-6" "claude-opus-4-6"])))
        (expect (= ["claude-opus-4-6" "claude-sonnet-4-6" older]
                   (router/sort-models [older "claude-sonnet-4-6" "claude-opus-4-6"])))))
  (it "puts vendors without a listed family after every listed model, in their given order"
      (expect (= ["glm-4.7" "zeta-local" "alpha-local"]
                 (router/sort-models ["zeta-local" "glm-4.7" "alpha-local"])))
      (expect (= ["zeta-2" "zeta-1" "alpha-2"] (router/sort-models ["zeta-1" "alpha-2" "zeta-2"]))))
  (it "puts snapshots, previews, free variants, aliases, helpers and deprecated models last"
      (let [deprecated {:name "claude-opus-5-5" :status "deprecated"}]
        (expect (= ["gpt-6-luna" "gpt-4o-2024-08-06" deprecated "claude-opus-4-5-20251101"
                    "gemini-3-pro-preview" "kimi-k3:free" "deepseek-flash" "codex-auto-review"]
                   (router/sort-models [deprecated "gpt-4o-2024-08-06" "claude-opus-4-5-20251101"
                                        "gemini-3-pro-preview" "gpt-6-luna" "kimi-k3:free"
                                        "deepseek-flash" "codex-auto-review"])))))
  (it "leads a provider's list with its :lead-models"
      (expect (= ["glm-5.3" "glm-5.3-flash" "glm-4.7"]
                 (router/sort-models ["glm-4.7" "glm-5.3" "glm-5.3-flash"])))
      (doseq [pid [:zai :zai-coding :zai-coding-plan]]
        (expect (= ["glm-5.3-flash" "glm-5.3" "glm-4.7"]
                   (router/sort-models pid ["glm-4.7" "glm-5.3" "glm-5.3-flash"]))
                (str pid)))))

(defdescribe
  hidden-model-test
  (it "hides stealth models and previews"
      (doseq [model ["big-pickle" "opencode/omen-alpha" "ox-alpha-free" "space-bunny-free"
                     "gemini-3.1-pro-preview" "google/gemini-3-flash-preview" "qwen3.8-max-preview"
                     "gpt-4o-audio-preview-2024-12-17"]]
        (expect (router/hidden-model? model) model)))
  ;; Alibaba Token Plan served qwen4-max-preview, and the Vis model picker hid it.
  (it "lists a preview that is newer than the current model of its line"
      (doseq [model ["qwen4-max-preview" "alibaba/qwen4-max-preview" "hy4-preview"]]
        (expect (not (router/hidden-model? model)) model))
      (expect (router/provider-model-visible? :alibaba-token-plan "qwen4-max-preview")))
  ;; Before models.dev listed it, qwen4-max-preview got an 8192-token window and every
  ;; Vis agent turn failed its context check.
  (it "gives a model that the catalog does not list the limits of its line"
      (let [entry (router/provider-model-entry :alibaba-token-plan "qwen4-max-preview")]
        (expect (= {:context 1000000 :output-limit 131072}
                   (select-keys entry [:context :input-limit :output-limit])))
        (expect (nil? (:pricing entry))))
      (expect (nil? (router/provider-model-entry :alibaba-token-plan "unlined-model"))))
  (it "keeps current models listed"
      (doseq [model ["mimo-v2.6-pro" "xiaomi/mimo-v2.6-flash" "mimo-v3-pro" "gemini-2.5-pro"
                     "gemini-3.8-flash" "gpt-6-sol" "gpt-6.1-sol" "kimi-k3" "hy3" "deepseek-flash"]]
        (expect (not (router/hidden-model? model)) model)))
  (it "offers every curated provider default model"
      (doseq [pid (keys router/KNOWN_PROVIDERS)]
        (expect (every? #(router/provider-model-visible? pid %)
                        (router/provider-default-models pid))
                (str pid))))
  (it "applies on top of each provider's own filters"
      (expect (router/provider-model-visible? :openrouter "xiaomi/mimo-v2.6-pro"))
      (expect (not (router/provider-model-visible? :openrouter "xiaomi/mimo-v2.5-pro")))
      (expect (not (router/provider-model-visible? :openrouter "openrouter/omen-alpha")))
      (expect (not (router/provider-model-visible? :openai-codex "gpt-5.1-codex"))))
  (it "still routes a hidden model the caller configures by name"
      (expect (= ["gemini-3.1-pro-preview"]
                 (mapv :name
                       (:models (router/normalize-provider
                                  0
                                  {:id :gemini
                                   :api-key "k"
                                   :models [{:name "gemini-3.1-pro-preview"}]})))))))

(defdescribe
  outdated-model-test
  (it "leaves out versions older than their family's minimum"
      (doseq [model ["glm-4.7" "z-ai/glm-4.6" "glm-4.6v" "kimi-k2.5" "moonshotai/kimi-k2-thinking"
                     "qwen3.5-plus" "qwen3-coder-plus" "qwen3-max-2026-01-23"
                     "qwen/qwen-2.5-72b-instruct" "grok-4.5" "grok-4-1-fast-reasoning"
                     "minimax-m2.5" "MiniMax-M2.5" "mimo-v2.5-pro" "xiaomi/mimo-v2.5" "mimo-v2-omni"
                     "MiMo-V2-Flash" "claude-sonnet-4-5" "anthropic/claude-opus-4.5"
                     "claude-3-5-sonnet-latest" "gpt-4o" "openai/gpt-5-mini" "gpt-4.1-mini"]]
        (expect (router/outdated-model? :openrouter model) model)))
  ;; The Alibaba Token Plan picker listed glm-5.2 next to glm-5.3.
  (it "leaves out a model when the current models list a newer version of its line"
      (doseq [model ["glm-5.2" "z-ai/glm-5.2" "glm-5.1" "glm-5" "qwen3.7-max" "qwen3.6-flash"
                     "deepseek-v4-flash" "deepseek-v4-flash-0731" "kimi-k2.6" "grok-4.6"
                     "minimax-m2.7" "claude-opus-4-8" "claude-haiku-4-5" "claude-fable-5-1"
                     "gpt-6-sol" "gpt-6.1-sol" "gpt-6-astra"]]
        (expect (router/outdated-model? :alibaba-token-plan model) model)))
  (it "keeps current versions and models without a family minimum"
      (doseq [model ["glm-5-turbo" "glm-5v-turbo" "glm-5.3" "glm-5.3-flash" "kimi-k3" "qwen3.6-plus"
                     "qwen3.8-27b" "qwen4-max-preview" "grok-4.20-multi-agent" "grok-code-fast-1"
                     "minimax-m3" "mimo-v2.6-pro" "xiaomi/mimo-v2.6-flash" "mimo-v3-pro"
                     "deepseek-v4-pro-0813" "gpt-5.3-codex" "gpt-6.2-sol" "gpt-6.2-astra"
                     "gpt-oss-120b" "deepseek-v4-pro"]]
        (expect (not (router/outdated-model? :openrouter model)) model)))
  (it "leaves out dated Claude snapshots"
      (expect (router/outdated-model? :anthropic-coding-plan "claude-haiku-4-5-20251001"))
      (expect (router/outdated-model? :openrouter "claude-opus-4-20250514")))
  (it "leaves out models the provider's models.dev catalog marks deprecated"
      (with-redefs [modelsdev/provider-models (fn [pid]
                                                (when (= :opencode-go pid)
                                                  {"glm-5-turbo" {:status "deprecated"}
                                                   "glm-5v-turbo" {}}))]
        (expect (router/outdated-model? :opencode-go "glm-5-turbo"))
        (expect (not (router/outdated-model? :opencode-go "glm-5v-turbo")))
        (expect (not (router/outdated-model? :zai "glm-5-turbo")))))
  (it "lists every model a local provider serves"
      (doseq [pid
              [:ollama :lmstudio]

              model
              ["qwen3-coder-30b" "glm-4.7"]]

        (expect (not (router/outdated-model? pid model)) (str pid " " model))))
  (it "applies family minimums without a provider id"
      (expect (router/outdated-model? nil "glm-4.7"))
      (expect (not (router/outdated-model? nil "glm-5-turbo"))))
  (it "leaves outdated models out of provider model lists"
      (expect (not (router/provider-model-visible? :zai-coding-plan "glm-4.7")))
      (expect (not (router/provider-model-visible? :openai "gpt-4o")))
      (expect (router/provider-model-visible? :openai "gpt-6.2-sol"))))

(defdescribe chat-model-test
             ;; The Vis model pickers offered image and video models such as wan2.7-image, which cannot
             ;; run an agent turn.
             (it "leaves out a model whose catalog output has no text"
                 (expect (not (router/chat-model? :alibaba-token-plan "wan2.7-image")))
                 (expect (not (router/chat-model? :alibaba-token-plan "happyhorse-1.1-i2v")))
                 (expect (not (router/provider-model-visible? :alibaba-token-plan "wan2.7-image"))))
             (it "leaves out an uncataloged model that its name marks as media, speech or embedding"
                 (doseq [model ["wan3.0-video" "qwen-image-3.0-pro" "gemini-3-pro-image"
                                "text-embedding-3-large" "Qwen3-Embedding-8B" "whisper-1" "tts-1-hd"
                                "kling-v3.0-t2v" "qwen-audio-3.0-asr-flash"
                                "qwen-audio-3.0-realtime-plus" "gpt-realtime"]]
                   (expect (not (router/chat-model? :alibaba-token-plan model)) model)))
             (it "keeps chat models, also those with image input"
                 (doseq [[pid model] [[:alibaba-token-plan "qwen3.8-flash"] [:openai "gpt-6-sol"]
                                      [:anthropic "claude-opus-5-5"] [:ollama "qwen3-vl:8b"]
                                      [:acme "unknown-model"]]]
                   (expect (router/chat-model? pid model) (str pid " " model)))))

;; =============================================================================
;; Capability routing (`:capabilities` — the HARD filter)
;; =============================================================================

(defdescribe
  capability-routing-test
  "`:capabilities` decides whether a request can be served AT ALL: an image
   handed to a text-only model is not a weaker answer, it is a wrong one. So
   unlike `:reasoning` the flag survives `resolve-routing` into prefs and skips
   providers whose models cannot read the input — including their root model."
  (let [routed-name
        (fn [r prefs]
          (some-> (router/select-provider r prefs)
                  second
                  :name))

        mixed-fleet
        (fn []
          (llm/make-router [{:id :blind
                             :api-key "k"
                             :base-url "http://x"
                             :models [{:name "cheap-blind"
                                       :pricing {:input 0.10 :output 0.20}
                                       :intelligence :low
                                       :speed :fast
                                       :capabilities #{:chat}}]}
                            {:id :seeing
                             :api-key "k"
                             :base-url "http://y"
                             :models [{:name "pricey-seer"
                                       :pricing {:input 2.00 :output 5.00}
                                       :intelligence :high
                                       :speed :medium
                                       :capabilities #{:chat :vision}}]}]))]

    (it "carries :capabilities from routing opts into prefs"
        (let [r
              (mixed-fleet)

              {:keys [prefs]}
              (router/resolve-routing r {:capabilities #{:vision} :optimize :cost})]

          (expect (= #{:vision} (:capabilities prefs)))
          (expect (= :cost (:prefer prefs))))
        ;; Absent from the call, absent from prefs — no default capability floor.
        (let [r
              (mixed-fleet)

              {:keys [prefs]}
              (router/resolve-routing r {:optimize :cost})]

          (expect (nil? (:capabilities prefs)))))
    (it "crosses providers to reach a seeing model instead of the cheapest one"
        (let [r (mixed-fleet)]
          (expect (= "cheap-blind" (routed-name r {:prefer :cost})))
          (expect (= "pricey-seer" (routed-name r {:prefer :cost :capabilities #{:vision}})))))
    (it "skips a blind root model rather than answering with it"
        (let [r (llm/make-router [{:id :synth
                                   :api-key "k"
                                   :base-url "http://x"
                                   :models [{:name "blind-root" :capabilities #{:chat}}
                                            {:name "seer" :capabilities #{:chat :vision}}]}])]
          (expect (= "blind-root" (routed-name r {:strategy :root})))
          (expect (= "seer" (routed-name r {:strategy :root :capabilities #{:vision}})))))
    (it "resolves to nothing when no provider can see"
        (let [r (llm/make-router [{:id :synth
                                   :api-key "k"
                                   :base-url "http://x"
                                   :models [{:name "blind-root" :capabilities #{:chat}}]}])]
          (expect (nil? (router/select-provider r {:strategy :root :capabilities #{:vision}})))
          (expect (nil? (router/select-provider r {:prefer :cost :capabilities #{:vision}})))
          (expect (nil? (router/resolve-effective-model r {:capabilities #{:vision}})))))
    (it "honors an explicit model pin over the capability filter"
        (let [r (mixed-fleet)]
          (expect (= "cheap-blind"
                     (routed-name r {:force-model "cheap-blind" :capabilities #{:vision}})))))
    (it "surfaces the routed model's capabilities to callers"
        (let [r
              (mixed-fleet)

              m
              (router/resolve-effective-model r {:capabilities #{:vision} :optimize :cost})]

          (expect (= "pricey-seer" (:name m)))
          (expect (contains? (:capabilities m) :vision))
          (expect (= :seeing (:provider m)))))
    ;; The z.ai coding plan meters every model at zero, so `:cost` alone ties;
    ;; the curated order must put its current multimodal model ahead of the
    ;; legacy vision fallback.
    (it "routes vision work to the coding plan's current multimodal default"
        (let [r
              (llm/make-router [{:id :zai-coding-plan :api-key "k"}])

              {:keys [prefs]}
              (router/resolve-routing r
                                      {:prefer-providers [:zai-coding-plan]
                                       :optimize [:cost :speed]
                                       :capabilities #{:vision}})]

          (expect (= "glm-5.3-flash" (routed-name r prefs)))))
    (it "reaches ask!'s provider selection end to end"
        (let [captured
              (atom nil)

              r
              (mixed-fleet)]

          (with-redefs [llm/ask!* (fn [_r opts]
                                    (reset! captured opts)
                                    {:result {:answer "ok"}
                                     :api-usage
                                     {:input-tokens 1 :output-tokens 1 :total-tokens 2}})]
            (llm/ask! r
                      {:spec {}
                       :messages [{:role "user" :content "hi"}]
                       :routing {:optimize :cost :capabilities #{:vision}}}))
          ;; Pure `:cost` would have picked cheap-blind; the capability filter
          ;; is what moves the call to the other provider.
          (expect (= "pricey-seer" (:model @captured)))))
    ;; A caller that already LEARNED a provider's wire refuses its payload asks what
    ;; it would use INSTEAD; without this key the descriptor kept naming the dead
    ;; provider, so the caller could only guess whether a second pair of eyes existed.
    (it "answers what it would use INSTEAD when a provider is excluded"
        (let [r (mixed-fleet)]
          (expect (= "pricey-seer"
                     (:name (router/resolve-effective-model r
                                                            {:capabilities #{:vision}
                                                             :optimize :cost}))))
          (expect (nil? (router/resolve-effective-model r
                                                        {:capabilities #{:vision}
                                                         :optimize :cost
                                                         :exclude-providers #{:seeing}})))))
    ;; The vision side-channel remembers WHICH provider actually answered and asks the probe
    ;; what it would use with that preference. `resolve-routing` has always honored
    ;; `:prefer-providers`, but the descriptor dropped the key, so the probe answered about a
    ;; different provider than the ask it was standing in for.
    (it
      "answers about the provider the caller PREFERS, not the cheapest one"
      (let [r (llm/make-router [{:id :cheap
                                 :api-key "k"
                                 :base-url "http://a"
                                 :models [{:name "cheap-seer"
                                           :pricing {:input 0.10 :output 0.20}
                                           :intelligence :low
                                           :speed :fast
                                           :capabilities #{:chat :vision}}]}
                                {:id :proven
                                 :api-key "k"
                                 :base-url "http://b"
                                 :models [{:name "proven-seer"
                                           :pricing {:input 2.00 :output 5.00}
                                           :intelligence :high
                                           :speed :medium
                                           :capabilities #{:chat :vision}}]}])]
        (expect
          (= "cheap-seer"
             (:name (router/resolve-effective-model r {:capabilities #{:vision} :optimize :cost}))))
        (expect (= "proven-seer"
                   (:name (router/resolve-effective-model r
                                                          {:capabilities #{:vision}
                                                           :optimize :cost
                                                           :prefer-providers [:proven]}))))
        ;; A preference is not a pin: the provider that broke is still excluded.
        (expect (= "cheap-seer"
                   (:name (router/resolve-effective-model r
                                                          {:capabilities #{:vision}
                                                           :optimize :cost
                                                           :prefer-providers [:proven]
                                                           :exclude-providers #{:proven}}))))))
    ;; A refusal that names the MODEL ("this model does not support image input") is a
    ;; fact about the MODEL, wherever it is served from — not about the endpoint, which
    ;; keeps serving the provider's other eyes. Excluding the provider for it would take
    ;; a whole fleet's sight down over one small model.
    (it
      "routes past ONE excluded model name without losing its provider"
      (let [r
            (llm/make-router [{:id :seeing
                               :api-key "k"
                               :base-url "http://y"
                               :models [{:name "seer-mini"
                                         :pricing {:input 0.10 :output 0.20}
                                         :intelligence :low
                                         :speed :fast
                                         :capabilities #{:chat :vision}}
                                        {:name "seer-max"
                                         :pricing {:input 2.00 :output 5.00}
                                         :intelligence :high
                                         :speed :medium
                                         :capabilities #{:chat :vision}}]}])

            {:keys [prefs]}
            (router/resolve-routing
              r
              {:capabilities #{:vision} :optimize :cost :exclude-models #{"seer-mini"}})]

        (expect (= #{"seer-mini"} (:exclude-models prefs)))
        (expect (= "seer-mini" (routed-name r {:prefer :cost :capabilities #{:vision}})))
        (expect (= "seer-max" (routed-name r prefs)))
        (expect (= "seer-max"
                   (:name (router/resolve-effective-model r
                                                          {:capabilities #{:vision}
                                                           :optimize :cost
                                                           :exclude-models #{"seer-mini"}}))))
        ;; Every name out — nil, never a blind substitute.
        (expect (nil? (router/resolve-effective-model r
                                                      {:capabilities #{:vision}
                                                       :optimize :cost
                                                       :exclude-models #{"seer-mini"
                                                                         "seer-max"}})))))))

;; =============================================================================
;; Provider-scoped capabilities
;; =============================================================================

(defn- catalog-model-names
  "Every model name models.dev carries for `pid`, following the same catalog id
   a plan tier inherits (`:zai-coding-plan` prices off `:zai`)."
  [pid]
  (keys (modelsdev/provider-models (or (get-in router/KNOWN_PROVIDERS [pid :pricing-source])
                                       (get-in router/KNOWN_PROVIDERS [pid :provider-model-source])
                                       pid))))

(defn- selected-name
  "Name of the model `prefs` routes to in `r`, or nil when nothing qualifies."
  [r prefs]
  (some-> (router/select-provider r prefs)
          second
          :name))

(defdescribe
  provider-scoped-capability-test
  "`provider-model-metadata`: what image input THIS provider's serving accepts.
   The model NAME cannot answer it — Copilot proxies vision-capable upstreams
   under names the heuristic never learned, every OpenRouter slug is namespaced,
   and one `gpt-4o` variant takes no images at all."
  (describe
    "catalog decides"
    (it "adds the vision a name heuristic misses"
        (doseq [[pid model] [[:openrouter "qwen/qwen2.5-vl-72b-instruct"]
                             [:mistral "mistral-medium-latest"] [:github-copilot "kimi-k2.7-code"]]]
          (expect (not (contains? (:capabilities (router/infer-model-metadata {:name model}))
                                  :vision))
                  (str "precondition: the name alone reads as blind — " model))
          (expect (contains? (:capabilities (router/provider-model-metadata pid {:name model}))
                             :vision)
                  (str pid "/" model " takes image input per models.dev"))))
    ;; Regression: `gpt-4o(-mini)?-search-preview` matches the `gpt-4o` vision
    ;; pattern but served text only. Vis gated image blocks on the name, so the whole
    ;; fleet's one search model answered a picture with a 400 — and attachments replay,
    ;; so the same 400 came back on every later turn of that session. models.dev
    ;; dropped the rows on 2026-09-22, so the NAME heuristic carries the guard itself
    ;; now; the catalog-denies direction lives on in `gpt-4o-transcribe`.
    (it "keeps search-preview variants text-only without a catalog row"
        (doseq [model ["openai/gpt-4o-search-preview" "openai/gpt-4o-mini-search-preview"]]
          (expect (not (contains? (:capabilities (router/infer-model-metadata {:name model}))
                                  :vision)))
          (expect (not (contains? (:capabilities (router/provider-model-metadata :openrouter
                                                                                 {:name model}))
                                  :vision)))))
    (it "removes the vision a name heuristic invents"
        (let [model "gpt-4o-transcribe"]
          (expect (contains? (:capabilities (router/infer-model-metadata {:name model})) :vision))
          (expect (= #{:text :audio}
                     (get-in (router/provider-model-entry :llmgateway model) [:modalities :input])))
          (expect (not (contains? (:capabilities (router/provider-model-metadata :llmgateway
                                                                                 {:name model}))
                                  :vision)))))
    (it "answers per PROVIDER, so the same name can differ"
        (let [model "gpt-4o-transcribe"]
          ;; No provider id (or one the catalog never heard of) leaves only the name.
          (expect (contains? (:capabilities (router/provider-model-metadata nil {:name model}))
                             :vision))
          (expect (not (contains? (:capabilities (router/provider-model-metadata :llmgateway
                                                                                 {:name model}))
                                  :vision)))))
    (it "reaches the same verdict the router's own normalization reaches"
        (doseq [pid
                [:openrouter :mistral :github-copilot :openai :anthropic :zai-coding-plan]

                ;; A provider hides models it will not serve (Copilot's old GPTs);
                ;; normalizing one of those alone is an empty provider, not a verdict.
                model
                (take 40
                      (filter #(router/provider-model-visible? pid %) (catalog-model-names pid)))]

          (let [normalized (first (:models (router/normalize-provider
                                             0
                                             {:id pid :api-key "k" :models [{:name model}]})))]
            (expect (= (contains? (:capabilities normalized) :vision)
                       (contains? (:capabilities (router/provider-model-metadata pid {:name model}))
                                  :vision))
                    (str "one verdict for " pid "/" model))))))
  (describe
    "evidence stronger than the catalog"
    (it "honors capabilities the caller configured, both ways"
        ;; The escape hatch for a model svar has never heard of: a local llava, a
        ;; private deployment, anything newer than this catalog snapshot.
        (expect (contains? (:capabilities (router/provider-model-metadata
                                            :ollama
                                            {:name "llava:13b" :capabilities #{:chat :vision}}))
                           :vision))
        (expect (not (contains? (:capabilities (router/provider-model-metadata
                                                 :anthropic
                                                 {:name "claude-sonnet-5" :capabilities #{:chat}}))
                                :vision))))
    (it "honors the capability a provider's own /models body reported"
        ;; `:vision?` is what `enrich-gateway-model` / `enrich-lmstudio-model` write
        ;; from `supports_vision` and LM Studio's capability array.
        (expect (contains? (:capabilities (router/provider-model-metadata :lmstudio
                                                                          {:name "some-local-vlm"
                                                                           :vision? true}))
                           :vision))
        (expect (not (contains? (:capabilities (router/provider-model-metadata
                                                 :openrouter
                                                 {:name "google/gemini-2.5-pro" :vision? false}))
                                :vision)))))
  (describe
    "a provider whose wire cannot carry pixels"
    ;; Regression: models.dev lists a gateway's proxied models as taking image
    ;; input, but the gateway's own request schema has no image content part —
    ;; six of its models answered an attached screenshot with HTTP 400
    ;; `unknown variant image_url, expected text`. Catalog truth is about the
    ;; MODEL; this flag is about the ENDPOINT, and the endpoint decides.
    (it "vetoes the catalog's word for every model it serves"
        (let [vetoed
              (llm/make-router [{:id :openrouter
                                 :api-key "k"
                                 :image-input? false
                                 :models [{:name "qwen/qwen2.5-vl-72b-instruct"}
                                          {:name "google/gemini-2.5-pro"}]}])

              plain
              (llm/make-router [{:id :openrouter
                                 :api-key "k"
                                 :models [{:name "qwen/qwen2.5-vl-72b-instruct"}
                                          {:name "google/gemini-2.5-pro"}]}])]

          (expect (nil? (router/resolve-effective-model vetoed {:capabilities #{:vision}})))
          (expect (some? (router/resolve-effective-model plain {:capabilities #{:vision}})))))
    (it "outranks a capability set written by hand"
        ;; No config claim survives a wire that refuses to deserialize the part.
        (let [r (llm/make-router [{:id :gw
                                   :api-key "k"
                                   :base-url "http://x"
                                   :image-input? false
                                   :models [{:name "local-vlm" :capabilities #{:chat :vision}}]}])]
          (expect (nil? (router/resolve-effective-model r {:capabilities #{:vision}})))))
    (it "is inert when the flag is true or absent"
        (let [r (llm/make-router [{:id :gw
                                   :api-key "k"
                                   :base-url "http://x"
                                   :image-input? true
                                   :models [{:name "local-vlm" :capabilities #{:chat :vision}}]}])]
          (expect (= "local-vlm"
                     (:name (router/resolve-effective-model r {:capabilities #{:vision}}))))))
    (it "leaves every other capability alone"
        (let [r
              (llm/make-router [{:id :gw
                                 :api-key "k"
                                 :base-url "http://x"
                                 :image-input? false
                                 :models [{:name "local-vlm"
                                           :capabilities #{:chat :vision :reasoning}}]}])

              m
              (first (:models (first (:providers r))))]

          (expect (contains? (:capabilities m) :chat))
          (expect (contains? (:capabilities m) :reasoning))
          (expect (not (contains? (:capabilities m) :vision))))))
  (describe "routing"
            (it "picks the catalog-sighted model over the one the name heuristic favors"
                (let [r (llm/make-router [{:id :openrouter
                                           :api-key "k"
                                           :models [{:name "deepseek/deepseek-chat-v3.1"}
                                                    {:name "qwen/qwen2.5-vl-72b-instruct"}]}])]
                  (expect (= "deepseek/deepseek-chat-v3.1" (selected-name r {:strategy :root})))
                  (expect (= "qwen/qwen2.5-vl-72b-instruct"
                             (selected-name r {:strategy :root :capabilities #{:vision}})))))
            (it "refuses a fleet whose only image-shaped name is text-only upstream"
                (let [r (llm/make-router [{:id :openrouter
                                           :api-key "k"
                                           :models [{:name "openai/gpt-4o-search-preview"}]}])]
                  (expect (nil? (router/resolve-effective-model r {:capabilities #{:vision}})))))))
