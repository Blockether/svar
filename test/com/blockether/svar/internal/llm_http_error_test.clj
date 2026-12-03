(ns com.blockether.svar.internal.llm-http-error-test
  "Regression: upstream HTTP error body must survive on
   `:svar.core/http-error` ex-data.

   Pre-fix behavior dropped the `:body` key from ex-data on both the
   non-stream `chat-completion-with-retry` and the streaming
   `chat-completion-streaming` paths. svar still trove-logged a 200-char
   body snippet at WARN, but every downstream consumer (Vis chat
   renderer, Vis loop logger, third-party callers) had to scrape the
   file-log to recover it. That made real provider errors invisible in
   chat \u2014 e.g. Anthropic's `messages.X.content.Y: Invalid signature in
   thinking block` 400 surfaced to the user as the empty wrapper
   `Exceptional status code: 400` and nothing else.

   These tests pin both halves of the contract:

   1. `truncate-error-body` is a pure size-bounded stringifier.
   2. The catch-and-rethrow path on the non-stream completion attaches
      `:body` (truncated) to the rethrown `:svar.core/http-error`
      ex-data so callers can render it without scraping logs."
  (:require [babashka.http-client :as http]
            [clojure.string :as str]
            [lazytest.core :refer [defdescribe describe expect it throws?]]
            [com.blockether.svar.internal.failure :as failure]
            [com.blockether.svar.internal.llm :as sut]))

;;; ── helper ─────────────────────────────────────────────────────────────

(def ^:private truncate-error-body @#'sut/truncate-error-body)

(def ^:private with-retry @#'sut/with-retry)

(def ^:private MAX-CHARS @#'sut/MAX_HTTP_ERROR_BODY_CHARS)

;; Transport-level classification now lives in ONE place (`internal.failure`);
;; `llm` and `router` only delegate, so these tests target the source of truth.
(def ^:private retryable-exception? failure/transport-retryable?)

(def ^:private transient-network-error? failure/transient-network-error?)

(def ^:private connection-error? failure/connection-error?)

(def ^:private connection-error->ex-info failure/connection-error->ex-info)

(def ^:private mark-connection-healthy! failure/mark-connection-healthy!)

(def ^:private host-connect-health* failure/host-connect-health*)

(def ^:private healthy-host-connect-blip? failure/healthy-host-connect-blip?)

(defdescribe truncate-error-body-test
             (describe "pure stringifier"
                       (it "returns nil for nil" (expect (nil? (truncate-error-body nil))))
                       (it "returns nil for blank string"
                           (expect (nil? (truncate-error-body "")))
                           (expect (nil? (truncate-error-body "   \n  "))))
                       (it "truncates over-cap strings with a count suffix"
                           (let [body
                                 (apply str (repeat (+ MAX-CHARS 50) "x"))

                                 out
                                 (truncate-error-body body)]

                             (expect (str/starts-with? out (apply str (repeat MAX-CHARS "x"))))
                             (expect (str/includes? out "...<+50 more chars>"))))
                       (it "stringifies non-string bodies (defensive)"
                           (expect (= "42" (truncate-error-body 42))))))

;;; ── retry policy ────────────────────────────────────────────────────────

(defdescribe retry-policy-test
             (it "does not re-send an expired token mislabelled as HTTP 429"
                 (let [calls (atom 0)]
                   (expect (throws? clojure.lang.ExceptionInfo
                                    #(with-retry (fn []
                                                   (swap! calls inc)
                                                   (throw (ex-info "Token expired" {:status 429})))
                                                 {:max-retries 5 :initial-delay-ms 0})))
                   (expect (= 1 @calls)))))

;;; ── deliberate watchdog/cancel aborts must NOT be retried ────────────────

;; Regression for the multi-minute "calling the provider, nothing moving"
;; hang: svar's idle/semantic watchdogs and caller cancel abort a stream by
;; CLOSING its `InputStream`. The JDK reports that deliberate close as
;; "Stream closed", which used to match `retryable-exception?`'s broad
;; "closed" substring → `with-retry` mistook a watchdog abort for a transient
;; drop and silently re-hammered the SAME provider (idle 180s × max-retries).

(defdescribe
  deliberate-stream-abort-test
  (describe
    "retryable-exception? rejects svar's own watchdog/cancel aborts"
    (it "treats a closed-stream idle timeout as non-retryable"
        (expect (false? (boolean (retryable-exception?
                                   (ex-info
                                     "Stream idle timeout (180000ms with no bytes): Stream closed"
                                     {:type :svar.core/stream-idle-timeout
                                      :stream? true
                                      :content-acc-len 0}))))))
    (it "still retries a genuine mid-stream connection reset"
        (expect (true? (boolean (retryable-exception?
                                  (ex-info "stream connection error: Connection reset"
                                           {:type :svar.core/http-error :stream? true}))))))
    (it "still retries a peer that accepted then sent no bytes"
        (expect (true? (boolean (retryable-exception?
                                  (ex-info "HTTP/1.1 header parser received no bytes" {})))))))
  (describe "with-retry stops re-hammering a watchdog idle timeout"
            (it "invokes the fn exactly once for a closed idle-timeout (no silent retry storm)"
                (let [calls (atom 0)]
                  (expect (throws?
                            clojure.lang.ExceptionInfo
                            #(with-retry
                               (fn []
                                 (swap! calls inc)
                                 (throw
                                   (ex-info
                                     "Stream idle timeout (180000ms with no bytes): Stream closed"
                                     {:type :svar.core/stream-idle-timeout
                                      :stream? true
                                      :content-acc-len 0})))
                               {:max-retries 5 :initial-delay-ms 0})))
                  (expect (= 1 @calls))))))

;;; ── ex-data round-trip ─────────────────────────────────────────────────

;; The actual catch path lives in `chat-completion-with-retry` and
;; `chat-completion-streaming` \u2014 both private. We exercise the contract
;; at the public `chat-completion` entry point with a redefined
;; `http-post!` that throws an ExceptionInfo carrying a `:body` (the
;; shape babashka.http-client emits on non-2xx). The rethrown
;; `:svar.core/http-error` MUST still expose that body to callers.

(defdescribe
  http-error-ex-data-preserves-body-test
  (describe
    "non-stream chat-completion"
    (it "attaches the upstream response body to :svar.core/http-error ex-data"
        (let [anthropic-error-body
              (str "{\"type\":\"error\"," "\"error\":{\"type\":\"invalid_request_error\","
                   "\"message\":\"messages.1.content.1: Invalid `signature` in `thinking` block\"},"
                   "\"request_id\":\"req_011CarodswSWgEdPfFaJakLs\"}")

              captured
              (with-redefs-fn {#'com.blockether.svar.internal.llm/http-post!
                               (fn [_ _ _ _]
                                 (throw (ex-info "Exceptional status code: 400"
                                                 {:status 400 :body anthropic-error-body})))}
                (fn []
                  (try (sut/chat-completion [{:role "user" :content "hi"}]
                                            "claude-opus-4-7" "sk-fake"
                                            "https://api.anthropic.com/v1"
                                            {:api-style :anthropic :timeout-ms 1000 :max-retries 1})
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))))]

          (expect (= :svar.core/http-error (:type captured)))
          (expect (= 400 (:status captured)))
          (expect (string? (:body captured)))
          (expect (str/includes? (:body captured) "Invalid `signature` in `thinking` block"))
          (expect (str/includes? (:body captured) "request_id"))))
    (it "drops the sent request, with its bearer token, from the ex-data"
        (let [captured
              (with-redefs-fn {#'com.blockether.svar.internal.llm/http-post!
                               (fn [_ _ _ _]
                                 (throw (ex-info "Exceptional status code: 429"
                                                 {:status 429
                                                  :body "{}"
                                                  :request {:headers {"Authorization"
                                                                      "Bearer ya29.secret"}}})))}
                (fn []
                  (try
                    (sut/chat-completion [{:role "user" :content "hi"}]
                                         "gemini-3-flash" "ya29.secret"
                                         "https://cloudcode-pa.googleapis.com"
                                         {:api-style :cloud-code :timeout-ms 1000 :max-retries 1})
                    (catch clojure.lang.ExceptionInfo e (ex-data e)))))]
          (expect (= :svar.core/http-error (:type captured)))
          (expect (not (contains? captured :request)))
          (expect (not (str/includes? (pr-str captured) "ya29.secret")))))
    (it "drops the sent request from an error that a direct POST raises"
        (let [captured (with-redefs-fn {#'http/post (fn [& _]
                                                      (throw (ex-info "Exceptional status code: 401"
                                                                      {:status 401
                                                                       :request
                                                                       {:headers
                                                                        {"Authorization"
                                                                         "Bearer ya29.secret"}}})))}
                         (fn []
                           (try (@#'sut/cloud-code-post!
                                 "https://cloudcode-pa.googleapis.com"
                                 "fetchAvailableModels"
                                 {}
                                 "ya29.secret"
                                 {}
                                 1000)
                                (catch clojure.lang.ExceptionInfo e (ex-data e)))))]
          (expect (= 401 (:status captured)))
          (expect (not (contains? captured :request))))))
  (describe
    "streaming chat-completion"
    (it "retries connection-closed stream failures before any emitted stream output"
        (let [calls
              (atom 0)

              result
              (with-redefs-fn
                {#'com.blockether.svar.internal.llm/http-post-stream!
                 (fn [_url _body _headers _timeout-ms _ttft-ms _idle-ms _delta-fn _on-delta]
                   (if (= 1 (swap! calls inc))
                     (throw (ex-info "Stream connection error: closed"
                                     {:type :svar.core/http-error
                                      :stream? true
                                      :content-acc-len 0
                                      :reasoning-acc-len 0}
                                     (java.io.IOException. "closed")))
                     {:content "ok" :reasoning nil :http-response {:status 200 :streaming? true}}))}
                (fn []
                  (sut/chat-completion [{:role "user" :content "hi"}]
                                       "glm-5.1" "sk-fake"
                                       "https://example.test/v1" {:on-chunk (constantly nil)
                                                                  :max-retries 2
                                                                  :initial-delay-ms 0})))]

          (expect (= 2 @calls))
          (expect (= "ok" (:content result)))))
    (it "retries a TLS handshake that the peer ends before the request is sent (#447)"
        ;; A real socket: the peer accepts each connection and closes it at once, so the
        ;; JDK throws `SSLHandshakeException: Remote host terminated the handshake`, or
        ;; `Remote host closed the channel` when the close wins the race with the hello.
        ;; Nothing reached the model, so each attempt of the ladder may run.
        (let [server
              (java.net.ServerSocket. 0)

              accepts
              (atom 0)

              acceptor
              (future (try (while true
                             (with-open [_ (.accept server)]
                               (swap! accepts inc)))
                           (catch java.io.IOException _ nil)))]

          (try (let [error (try (sut/chat-completion
                                  [{:role "user" :content "hi"}]
                                  "glm-5.1"
                                  "sk-fake"
                                  (str "https://127.0.0.1:" (.getLocalPort server) "/v1")
                                  {:on-chunk (constantly nil) :max-retries 3 :initial-delay-ms 0})
                                (catch clojure.lang.ExceptionInfo e e))]
                 (expect (contains? #{"Remote host terminated the handshake"
                                      "Remote host closed the channel"}
                                    (ex-message error)))
                 (expect (= 3 @accepts))
                 ;; The wrapped error has no cause; its text still names the drop.
                 (expect (= :transport-drop (:category (failure/classify error))))
                 (expect (failure/transient-error? error)))
               (finally (.close server) (future-cancel acceptor)))))
    (it
      "retries a pre-response 'received no bytes' drop (proxy/tunnel closed before responding, NO :stream?)"
      ;; The peer accepted the connection but closed the socket before the first
      ;; response byte — no stream started, so ex-data carries NO `:stream?`.
      ;; This is the gap that failed a Cloudflare-tunnel call outright; it must
      ;; now retry (nothing was produced, so it is fully idempotent).
      (let [calls
            (atom 0)

            result
            (with-redefs-fn
              {#'com.blockether.svar.internal.llm/http-post-stream!
               (fn [_url _body _headers _timeout-ms _ttft-ms _idle-ms _delta-fn _on-delta]
                 (if (= 1 (swap! calls inc))
                   (throw (ex-info "HTTP/1.1 header parser received no bytes"
                                   {:type :svar.core/http-error}
                                   (java.io.IOException.
                                     "HTTP/1.1 header parser received no bytes")))
                   {:content "ok" :reasoning nil :http-response {:status 200 :streaming? true}}))}
              (fn []
                (sut/chat-completion [{:role "user" :content "hi"}]
                                     "glm-5.1" "sk-fake"
                                     "https://example.test/v1" {:on-chunk (constantly nil)
                                                                :max-retries 2
                                                                :initial-delay-ms 0})))]

        (expect (= 2 @calls))
        (expect (= "ok" (:content result)))))
    (it "does not retry after reasoning started"
        (let [calls
              (atom 0)

              captured
              (with-redefs-fn {#'com.blockether.svar.internal.llm/http-post-stream!
                               (fn [& _]
                                 (swap! calls inc)
                                 (throw (ex-info "Stream connection error: closed"
                                                 {:type :svar.core/http-error
                                                  :stream? true
                                                  :content-acc-len 0
                                                  :reasoning-acc-len 12
                                                  :reasoning "thinking..."}
                                                 (java.io.IOException. "closed"))))}
                (fn []
                  (try (sut/chat-completion [{:role "user" :content "hi"}]
                                            "glm-5.1" "sk-fake"
                                            "https://example.test/v1" {:on-chunk (constantly nil)
                                                                       :max-retries 3
                                                                       :initial-delay-ms 0})
                       nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))))]

          (expect (= 1 @calls))
          (expect (= :svar.core/http-error (:type captured)))
          (expect (= "thinking..." (:reasoning captured)))))
    (it "does not retry after visible content started"
        (let [calls
              (atom 0)

              captured
              (with-redefs-fn {#'com.blockether.svar.internal.llm/http-post-stream!
                               (fn [& _]
                                 (swap! calls inc)
                                 (throw (ex-info "Stream connection error: reset"
                                                 {:type :svar.core/http-error
                                                  :stream? true
                                                  :content-acc-len 4
                                                  :partial-content "code"}
                                                 (java.net.SocketException. "Connection reset"))))}
                (fn []
                  (try (sut/chat-completion [{:role "user" :content "hi"}]
                                            "glm-5.1" "sk-fake"
                                            "https://example.test/v1" {:on-chunk (constantly nil)
                                                                       :max-retries 3
                                                                       :initial-delay-ms 0})
                       nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))))]

          (expect (= 1 @calls))
          (expect (= :svar.core/http-error (:type captured)))
          (expect (= "code" (:partial-content captured)))))))

;;; ── transient network-blip classification ──────────────────────────────

;; Regression: a brief connectivity blip (wifi handoff, VPN reconnect,
;; laptop sleep/wake) surfaces OS-level connection errors with NO HTTP
;; status - most commonly "Can't assign requested address" (EADDRNOTAVAIL)
;; once the idle watchdog has already closed a stalled stream and svar
;; retries into a still-recovering stack. These cleared in seconds but were
;; classified non-retryable, so svar threw `:svar.core/http-error` and Vis
;; failed the whole turn (losing all prior iterations). They must retry.

(defdescribe
  transient-network-error-test
  (describe
    "transient-network-error? cause-chain matching"
    (it "matches EADDRNOTAVAIL (Can't assign requested address)"
        (expect (transient-network-error? (java.net.BindException.
                                            "Can't assign requested address"))))
    (it "matches when wrapped several layers deep"
        (expect (transient-network-error? (ex-info "Stream connection error"
                                                   {:type :svar.core/http-error}
                                                   (ex-info "request failed"
                                                            {}
                                                            (java.net.SocketException.
                                                              "Network is unreachable"))))))
    (it "matches no route to host / host unreachable / connect timeout"
        (expect (transient-network-error? (java.net.NoRouteToHostException. "No route to host")))
        (expect (transient-network-error? (java.net.ConnectException. "Connection timed out")))
        (expect (transient-network-error? (java.net.UnknownHostException. "api.anthropic.com"))))
    (it "does NOT match connection refused (down service, not a blip)"
        (expect (not (transient-network-error? (java.net.ConnectException. "Connection refused")))))
    (it "does NOT match unrelated errors"
        (expect (not (transient-network-error? (ex-info "Exceptional status code: 400"
                                                        {:status 400}))))
        (expect (not (transient-network-error? (NullPointerException.))))))
  (describe "retryable-exception? folds transient network errors in"
            (it "flags EADDRNOTAVAIL as retryable"
                (expect (retryable-exception? (ex-info "Can't assign requested address"
                                                       {:type :svar.core/http-error}
                                                       (java.net.BindException.
                                                         "Can't assign requested address"))))))
  (describe "with-retry recovers from a transient connect blip"
            (it "retries EADDRNOTAVAIL then succeeds when the stack recovers"
                (let [calls
                      (atom 0)

                      result
                      (with-retry (fn []
                                    (if (< (swap! calls inc) 3)
                                      (throw (ex-info "Can't assign requested address"
                                                      {:type :svar.core/http-error}
                                                      (java.net.BindException.
                                                        "Can't assign requested address")))
                                      :ok))
                                  {:max-retries 5 :initial-delay-ms 0})]

                  (expect (= :ok result))
                  (expect (= 3 @calls))))
            (it "does NOT retry a transient connect error once stream output started"
                ;; replaying after visible tokens would duplicate/rewind the trace
                (let [calls (atom 0)]
                  (try (with-retry (fn []
                                     (swap! calls inc)
                                     (throw (ex-info "Can't assign requested address"
                                                     {:type :svar.core/http-error
                                                      :stream? true
                                                      :reasoning-acc-len 42
                                                      :reasoning "thinking..."}
                                                     (java.net.BindException.
                                                       "Can't assign requested address"))))
                                   {:max-retries 5 :initial-delay-ms 0})
                       (catch clojure.lang.ExceptionInfo _ nil))
                  (expect (= 1 @calls))))
            ;; ── mid-stream 529 / overloaded classifiers honor the same guard ──
            ;; The Codex/ChatGPT backend drops mid-stream with response.failed
            ;; server_is_overloaded → HTTP 529 (retryable). Once reasoning/content has
            ;; already streamed to the TUI, a blind same-provider retry replays the
            ;; visible trace ("restream/jumping"), so `retryable-status?` and
            ;; `retryable-message?` are gated on `(not (stream-output-started? e))` too.
            (it "does NOT retry a retryable 529 status once stream output started"
                (let [calls (atom 0)]
                  (try (with-retry (fn []
                                     (swap! calls inc)
                                     (throw (ex-info "Exceptional status code: 529"
                                                     {:type :svar.core/http-error
                                                      :status 529
                                                      :stream? true
                                                      :content-acc-len 128
                                                      :partial-content "already streamed"})))
                                   {:max-retries 5 :initial-delay-ms 0})
                       (catch clojure.lang.ExceptionInfo _ nil))
                  (expect (= 1 @calls))))
            (it "does NOT retry a transient overloaded message once stream output started"
                (let [calls (atom 0)]
                  (try (with-retry (fn []
                                     (swap! calls inc)
                                     (throw (ex-info "server_is_overloaded"
                                                     {:type :svar.core/http-error
                                                      :stream? true
                                                      :reasoning-acc-len 64
                                                      :reasoning "thinking..."})))
                                   {:max-retries 5 :initial-delay-ms 0})
                       (catch clojure.lang.ExceptionInfo _ nil))
                  (expect (= 1 @calls))))
            ;; Sanity: the SAME classifiers still retry when nothing has streamed yet.
            (it "still retries a retryable 529 status before any output started"
                (let [calls
                      (atom 0)

                      result
                      (with-retry (fn []
                                    (if (= 1 (swap! calls inc))
                                      (throw (ex-info "Exceptional status code: 529"
                                                      {:type :svar.core/http-error
                                                       :status 529
                                                       :stream? true
                                                       :content-acc-len 0
                                                       :reasoning-acc-len 0}))
                                      :ok))
                                  {:max-retries 5 :initial-delay-ms 0})]

                  (expect (= :ok result))
                  (expect (= 2 @calls))))))

;;; ── connect-phase failure: human-readable message ──────────────────────

;; Regression: a connect-phase failure (the TCP/TLS connection to the
;; provider never opened - refused, host down, DNS miss, connect timeout)
;; surfaced to the user as a bare `java.net.ConnectException` whose message
;; on JDK 25 / java.net.http is frequently nil, with no hint of WHICH
;; provider/endpoint died. svar now wraps these at the HTTP source with a
;; human-readable, provider-aware message that names the host and keeps the
;; original throwable as cause so retry classification is unchanged.

(defdescribe
  connection-error-test
  (describe
    "connection-error? cause-chain matching"
    (it "matches connect-phase exception classes"
        (expect (connection-error? (java.net.ConnectException. "Connection refused")))
        (expect (connection-error? (java.net.UnknownHostException. "api.test")))
        (expect (connection-error? (java.net.NoRouteToHostException. "x")))
        (expect (connection-error? (java.nio.channels.UnresolvedAddressException.))))
    (it "matches when wrapped several layers deep"
        (expect (connection-error? (ex-info "boom"
                                            {}
                                            (java.io.IOException. "io"
                                                                  (java.net.ConnectException.
                                                                    "Connection refused"))))))
    (it "does NOT match plain HTTP-status / non-network errors"
        (expect (not (connection-error? (ex-info "Exceptional status code: 400" {:status 400}))))
        (expect (not (connection-error? (java.io.EOFException. "EOF"))))))
  (describe "connection-error->ex-info wrapping"
            (it "names the host, keeps :url + :connection-error?, preserves cause"
                (let [cause
                      (java.net.ConnectException. "Connection refused")

                      ex
                      (connection-error->ex-info cause "https://api.anthropic.com/v1/messages")]

                  (expect (= :svar.core/http-error (:type (ex-data ex))))
                  (expect (= "https://api.anthropic.com/v1/messages" (:url (ex-data ex))))
                  (expect (true? (:connection-error? (ex-data ex))))
                  (expect (identical? cause (ex-cause ex)))
                  (expect (str/includes? (ex-message ex) "api.anthropic.com"))
                  (expect (str/includes? (ex-message ex) "Connection refused"))))
            (it "falls back to a class-derived phrase when the chain has no message (JDK 25)"
                (let [ex (connection-error->ex-info (java.net.ConnectException.)
                                                    "https://router.test/v1/chat")]
                  (expect (str/includes? (ex-message ex) "router.test"))
                  (expect (str/includes? (ex-message ex) "connection could not be established"))
                  (expect (not (str/includes? (ex-message ex) "java.net"))))))
  (describe
    "streaming chat-completion surfaces connect failures without retry"
    (it "does not retry a wrapped connect-phase failure and keeps the nice message"
        (let [calls
              (atom 0)

              captured
              (with-redefs-fn {#'com.blockether.svar.internal.llm/http-post-stream!
                               (fn [url & _]
                                 (swap! calls inc)
                                 (throw (connection-error->ex-info (java.net.ConnectException.
                                                                     "Connection refused")
                                                                   url)))}
                (fn []
                  (try (sut/chat-completion [{:role "user" :content "hi"}]
                                            "glm-5.1" "sk-fake"
                                            "https://example.test/v1" {:on-chunk (constantly nil)
                                                                       :max-retries 3
                                                                       :initial-delay-ms 0})
                       nil
                       (catch clojure.lang.ExceptionInfo e
                         {:data (ex-data e) :msg (ex-message e)}))))]

          (expect (= 1 @calls))
          (expect (= :svar.core/http-error (:type (:data captured))))
          (expect (true? (:connection-error? (:data captured))))
          (expect (str/includes? (:msg captured) "Could not connect to the model provider"))))))

;; ── message-less ConnectException (JDK 25) is retried ONLY on a healthy host ──
;; JDK 25 collapses ECONNREFUSED, host-down and transient blips into one
;; indistinguishable, message-free `java.net.ConnectException`. svar rides it
;; out ONLY when THAT host connected successfully moments ago (network proven
;; healthy ⇒ transient blip); a host never reached fails fast.
(defdescribe
  healthy-host-connect-blip-test
  (describe "message-less ConnectException gated by prior host success"
            (it "is NON-retryable when the host has NEVER connected (fail fast)"
                (reset! host-connect-health* {})
                (let [ex (connection-error->ex-info (java.net.ConnectException.) ; message-less (JDK 25 shape)
                                                    "https://never-reached.test/v1/chat")]
                  (expect (false? (boolean (healthy-host-connect-blip? ex))))
                  (expect (false? (boolean (retryable-exception? ex))))))
            (it "becomes retryable once that exact host has connected successfully"
                (reset! host-connect-health* {})
                (mark-connection-healthy! "https://api.anthropic.com/v1/messages")
                (let [ex (connection-error->ex-info (java.net.ConnectException.)
                                                    "https://api.anthropic.com/v1/messages")]
                  (expect (true? (boolean (healthy-host-connect-blip? ex))))
                  (expect (true? (boolean (retryable-exception? ex))))))
            (it "stays fail-fast for a DIFFERENT host even when another is healthy"
                (reset! host-connect-health* {})
                (mark-connection-healthy! "https://api.anthropic.com/v1/messages")
                (let [ex (connection-error->ex-info (java.net.ConnectException.)
                                                    "http://localhost:1234/v1/chat")] ; LM Studio down, never reached
                  (expect (false? (boolean (retryable-exception? ex))))))
            (it "does NOT fire for a MESSAGE-bearing 'Connection refused' (older JDK)"
                (reset! host-connect-health* {})
                (mark-connection-healthy! "https://api.anthropic.com/v1/messages")
                (let [ex (connection-error->ex-info (java.net.ConnectException.
                                                      "Connection refused")
                                                    "https://api.anthropic.com/v1/messages")]
                  (expect (false? (boolean (healthy-host-connect-blip? ex))))
                  (expect (false? (boolean (retryable-exception? ex))))))
            (it "expires: a stale success no longer counts as healthy"
                ;; One window plus 1 ms ago on the monotonic clock. A fixed small stamp
                ;; is not old: that clock can start at boot, minutes ago.
                (reset! host-connect-health* {"api.anthropic.com"
                                              (- (long (failure/monotonic-ms))
                                                 (inc (long failure/CONNECT_HEALTH_WINDOW_MS)))})
                (let [ex (connection-error->ex-info (java.net.ConnectException.)
                                                    "https://api.anthropic.com/v1/messages")]
                  (expect (false? (boolean (healthy-host-connect-blip? ex))))))))
