(ns metabase-enterprise.search.semantic.embedding-circuit-breaker-test
  (:require
   [clj-http.client :as http]
   [clojure.test :refer :all]
   [diehard.circuit-breaker :as dh.cb]
   ;; loaded for side effects: the health namespaces register the breaker state-change hooks that
   ;; state-change-persists-affected-checks-test exercises
   [metabase-enterprise.search.entity-retrieval.health]
   [metabase-enterprise.search.semantic.db :as semantic-search.db]
   [metabase-enterprise.search.semantic.embedding :as semantic.embedding]
   [metabase-enterprise.search.semantic.embedding-health :as embedding-health]
   [metabase-enterprise.search.semantic.health]
   [metabase-enterprise.search.semantic.settings :as semantic.settings]
   [metabase.analytics-interface.core :as analytics]
   [metabase.health-inspector.core :as health-inspector]
   [metabase.llm.provider :as llm.provider]
   [metabase.llm.settings :as llm.settings]
   [metabase.test :as mt])
  (:import
   (java.util.concurrent CountDownLatch TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private test-endpoint "https://circuit-test.example/v1/embeddings")
(def ^:private test-provider ::circuit-test)
(def ^:private test-embedding-model {:provider test-provider})

(defmethod semantic.embedding/embedder-circuit-endpoint test-provider [_] test-endpoint)

(def ^:private misconfigured-provider ::misconfigured)

(defmethod semantic.embedding/embedder-circuit-endpoint misconfigured-provider [_]
  (throw (ex-info "embedding service misconfigured" {})))

(def ^:private interrupted-provider ::interrupted)

(defmethod semantic.embedding/embedder-circuit-endpoint interrupted-provider [_]
  (throw (InterruptedException. "cancelled")))

(def ^:private call-through* #'semantic.embedding/call-through-embedder-breaker)
(def ^:private openai-compatible-get-embeddings-batch* #'semantic.embedding/openai-compatible-get-embeddings-batch)
(def ^:private validate-embeddings!* #'semantic.embedding/validate-embeddings!)

(defn- call-through [thunk & {:as opts}]
  (apply call-through* thunk (mapcat identity (merge {:endpoint test-endpoint} opts))))

(defn- circuit-state
  ([] (circuit-state test-endpoint))
  ([endpoint] (semantic.embedding/embedder-circuit-state endpoint)))

(defn- boom [] (throw (ex-info "embedder down" {:kind :boom})))

(defn- recovery-state
  "A fresh recovery-state atom, with `overrides` merged over the idle state."
  [& {:as overrides}]
  (atom (merge {:claim nil, :last-start-ns nil, :delay-ms 30000, :failures 0} overrides)))

(deftest embedder-circuit-endpoint-is-a-provider-capability-test
  (testing "providers without a remote circuit endpoint remain trusted"
    (mt/with-temporary-setting-values [semantic-search-embedder-circuit-breaker-enabled true]
      (mt/with-dynamic-fn-redefs [semantic.embedding/get-configured-model
                                  (constantly {:provider ::in-process})]
        (is (nil? (semantic.embedding/embedder-circuit-state)))
        (is (false? (semantic.embedding/embedder-circuit-untrusted?))))))
  (testing "remote providers resolve the same endpoint their HTTP implementation uses"
    (is (= "http://localhost:11434/api/embeddings"
           (semantic.embedding/embedder-circuit-endpoint {:provider "ollama"})))
    (mt/with-dynamic-fn-redefs
      [semantic.settings/ee-embedding-service-base-url (constantly "https://embed.example/")
       semantic.settings/ee-embedding-service-api-key  (constantly "test-key")
       llm.settings/ai-service-base-url                 (constantly nil)]
      (is (= "https://embed.example/v1/embeddings"
             (semantic.embedding/embedder-circuit-endpoint {:provider "ai-service"}))))
    (mt/with-dynamic-fn-redefs
      [llm.provider/connection (constantly {:key    "openai"
                                            :type   "openai"
                                            :config {:api-key "test-key" :base-url "https://openai.example"}})]
      (is (= "https://openai.example/v1/embeddings"
             (semantic.embedding/embedder-circuit-endpoint {:provider "openai"}))))))

(deftest misconfigured-provider-counts-as-untrusted-test
  (testing "a provider whose endpoint resolution throws is untrusted, not an error"
    (mt/with-temporary-setting-values [semantic-search-embedder-circuit-breaker-enabled true]
      (mt/with-dynamic-fn-redefs [semantic.embedding/get-configured-model
                                  (constantly {:provider misconfigured-provider})]
        (is (true? (semantic.embedding/embedder-circuit-untrusted?)))))))

(deftest interruption-during-resolution-propagates-test
  (testing "an interruption during endpoint resolution propagates, rather than counting as untrusted"
    (mt/with-temporary-setting-values [semantic-search-embedder-circuit-breaker-enabled true]
      (mt/with-dynamic-fn-redefs [semantic.embedding/get-configured-model
                                  (constantly {:provider interrupted-provider})]
        (is (thrown? InterruptedException (semantic.embedding/embedder-circuit-untrusted?)))))))

(deftest ^:synchronized request-failure-does-not-change-service-failure-history-test
  (testing "request-, model-, and policy-specific failures neither trip the circuit nor reset service-failure history"
    (let [breaker (dh.cb/circuit-breaker {:failure-threshold 2 :success-threshold 1 :delay-ms 60000})]
      (with-redefs [semantic.embedding/embedder-circuit-breakers (atom {test-endpoint breaker})]
        (is (thrown? Exception (call-through boom)))
        (doseq [request-error [(ex-info "bad request" {:status 400})
                               (ex-info "model not found" {:status 404})
                               (ex-info "wrong dimensions" {:cause :embedder/unexpected-dimensions})
                               (ex-info "network policy rejected the address" {:ssrf true})
                               (ex-info "HTTP client wrapper" {}
                                        (ex-info "network policy rejected the address" {:ssrf true}))]]
          (is (thrown? Exception (call-through #(throw request-error)))))
        (is (= :closed (circuit-state)))
        (is (thrown? Exception (call-through boom)))
        (is (= :open (circuit-state)))))))

(deftest ^:synchronized unexpected-dimensions-do-not-trip-breaker-test
  (testing "dimensions are model-specific, so an otherwise valid response does not count as a service failure"
    (with-redefs [semantic.embedding/embedder-circuit-breakers
                  (atom {test-endpoint (dh.cb/circuit-breaker
                                        {:failure-threshold 1 :success-threshold 1 :delay-ms 60000})})]
      (is (=? {:cause               :embedder/unexpected-dimensions
               :expected-dimensions 1
               :actual-dimensions   2}
              (try
                (call-through #(validate-embeddings!* [[0.0 1.0]] 1 1))
                nil
                (catch clojure.lang.ExceptionInfo e
                  (ex-data e)))))
      (is (= :closed (circuit-state))))))

(deftest ^:synchronized invalid-vector-values-trip-breaker-test
  (testing "nonnumeric and non-finite values are invalid service responses"
    (doseq [[label value] [["nonnumeric" ::not-a-number]
                           ["NaN" Double/NaN]
                           ["positive infinity" Double/POSITIVE_INFINITY]
                           ["negative infinity" Double/NEGATIVE_INFINITY]]]
      (testing label
        (with-redefs [semantic.embedding/embedder-circuit-breakers
                      (atom {test-endpoint (dh.cb/circuit-breaker
                                            {:failure-threshold 1 :success-threshold 1 :delay-ms 60000})})]
          (is (instance? Exception
                         (try
                           (call-through #(validate-embeddings!* [[value]] 1 1))
                           nil
                           (catch Exception e
                             e))))
          (is (= :open (circuit-state))))))))

(deftest ^:synchronized opens-after-threshold-and-fast-fails-test
  (testing "consecutive failures trip the breaker; while open, calls fast-fail with the mapped 502 ex-info"
    ;; A fresh breaker (short threshold, stays open) so the test is isolated from the process-wide default.
    (with-redefs [semantic.embedding/embedder-circuit-breakers
                  (atom {test-endpoint (dh.cb/circuit-breaker
                                        {:failure-threshold 2 :success-threshold 1 :delay-ms 60000})})]
      (dotimes [_ 2]
        (is (thrown? Exception (call-through boom))))
      (is (= :open (circuit-state)))
      (is (=? {:cause :embedder/circuit-open :status 502}
              (try (call-through (constantly :never)) nil
                   (catch clojure.lang.ExceptionInfo e (ex-data e))))))))

(deftest ^:synchronized circuit-open-fast-failure-does-not-log-request-error-test
  (testing "the breaker transition reports the outage without an error log for every guarded request"
    (with-redefs [semantic.embedding/embedder-circuit-breakers
                  (atom {test-endpoint (dh.cb/circuit-breaker
                                        {:failure-threshold 1 :success-threshold 1 :delay-ms 60000})})]
      (is (thrown? Exception (call-through boom)))
      (mt/with-log-messages-for-level [messages [metabase-enterprise.search.semantic.embedding :error]]
        (is (=? {:cause :embedder/circuit-open :status 502}
                (try
                  (openai-compatible-get-embeddings-batch*
                   {:provider          "test"
                    :endpoint          test-endpoint
                    :model-name        "test-model"
                    :vector-dimensions 1
                    :texts             ["text"]
                    :record-tokens?    false})
                  nil
                  (catch clojure.lang.ExceptionInfo e
                    (ex-data e)))))
        (is (empty? (messages)))))))

(deftest ^:synchronized throwable-releases-half-open-permit-test
  (testing "a JVM-level failure cannot strand the breaker's only half-open trial permit"
    (let [breaker (dh.cb/circuit-breaker
                   {:failure-threshold 1 :success-threshold 1 :delay-ms 0})]
      (with-redefs [semantic.embedding/embedder-circuit-breakers (atom {test-endpoint breaker})]
        (is (thrown? Exception (call-through boom)))
        (is (thrown? AssertionError (call-through #(throw (AssertionError. "fatal")))))
        (is (= :ok (call-through (constantly :ok))))
        (is (= :closed (circuit-state)))))))

(deftest ^:synchronized interruption-releases-half-open-permit-test
  (testing "an interruption propagates unchanged and cannot strand the breaker's half-open trial permit"
    (let [breaker     (dh.cb/circuit-breaker
                       {:failure-threshold 1 :success-threshold 1 :delay-ms 0})
          interrupted (InterruptedException. "cancelled")]
      (with-redefs [semantic.embedding/embedder-circuit-breakers (atom {test-endpoint breaker})]
        (is (thrown? Exception (call-through boom)))
        (is (identical? interrupted
                        (try
                          (call-through #(throw interrupted))
                          nil
                          (catch InterruptedException e
                            e))))
        (is (= :ok (call-through (constantly :ok))))
        (is (= :closed (circuit-state)))))))

(deftest ^:synchronized token-tracking-failure-does-not-fail-embedding-test
  (testing "a token-tracking failure neither fails the embedding call nor is attributed to the embedding service"
    (let [endpoint "https://example.test/v1/embeddings"
          body     "{\"usage\":{\"total_tokens\":0},\"data\":[{\"embedding\":\"AAAAAA==\"}]}"]
      (with-redefs [semantic.embedding/embedder-circuit-breakers
                    (atom {endpoint (dh.cb/circuit-breaker
                                     {:failure-threshold 1, :success-threshold 1, :delay-ms 60000})})]
        (mt/with-dynamic-fn-redefs
          [http/post                                 (constantly {:body body})
           analytics/inc!                            (constantly nil)
           semantic-search.db/insert-token-tracking! (fn [& _] (throw (ex-info "appdb unavailable" {})))]
          (is (= 1
                 (count
                  (#'semantic.embedding/openai-compatible-get-embeddings-batch
                   {:provider          "openai"
                    :endpoint          endpoint
                    :api-key           "test-key"
                    :model-name        "test-model"
                    :vector-dimensions 1
                    :texts             ["bird"]
                    :record-tokens?    true
                    :snowplow?         false}))))
          (is (= :closed (circuit-state endpoint))))))))

(deftest ^:synchronized malformed-response-trips-breaker-test
  (testing "a successful HTTP response is not a circuit success until its vectors are validated"
    (let [endpoint "https://example.test/v1/embeddings"]
      (with-redefs [semantic.embedding/embedder-circuit-breakers
                    (atom {endpoint (dh.cb/circuit-breaker
                                     {:failure-threshold 1 :success-threshold 1 :delay-ms 60000})})]
        (mt/with-dynamic-fn-redefs
          [http/post (constantly {:body "{\"usage\":{},\"data\":[]}"})]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"unexpected number"
               (#'semantic.embedding/openai-compatible-get-embeddings-batch
                {:provider          "openai"
                 :endpoint          endpoint
                 :api-key           "test-key"
                 :model-name        "test-model"
                 :vector-dimensions 1
                 :texts             ["bird"]
                 :record-tokens?    false})))
          (is (= :open (circuit-state endpoint))))))))

(deftest ^:synchronized endpoint-circuits-are-isolated-test
  (let [endpoint-a "https://a.example/v1/embeddings"
        endpoint-b "https://b.example/v1/embeddings"
        breaker    #(dh.cb/circuit-breaker
                     {:failure-threshold 1 :success-threshold 1 :delay-ms 60000})]
    (with-redefs [semantic.embedding/embedder-circuit-breakers
                  (atom {endpoint-a (breaker), endpoint-b (breaker)})]
      (is (thrown? Exception (call-through boom :endpoint endpoint-a)))
      (is (= :open (circuit-state endpoint-a)))
      (is (= :ok (call-through (constantly :ok) :endpoint endpoint-b)))
      (is (= :closed (circuit-state endpoint-b))))))

(deftest ^:synchronized kill-switch-bypasses-breaker-test
  (testing "with the breaker disabled the thunk runs directly: raw exception propagates, breaker untouched"
    (with-redefs [semantic.embedding/embedder-circuit-breakers
                  (atom {test-endpoint (dh.cb/circuit-breaker
                                        {:failure-threshold 1 :success-threshold 1 :delay-ms 60000})})]
      (mt/with-temporary-setting-values [semantic-search-embedder-circuit-breaker-enabled false]
        (is (=? {:kind :boom}
                (try (call-through boom) nil (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        (is (= :closed (circuit-state)) "a bypassed breaker records no failures")))))

(deftest ^:synchronized probe-bypass-flag-bypasses-breaker-test
  (testing "*bypass-circuit-breaker* runs the thunk directly, without consulting or tripping the breaker"
    (with-redefs [semantic.embedding/embedder-circuit-breakers
                  (atom {test-endpoint (dh.cb/circuit-breaker
                                        {:failure-threshold 1 :success-threshold 1 :delay-ms 60000})})]
      (binding [semantic.embedding/*bypass-circuit-breaker* true]
        (is (thrown? clojure.lang.ExceptionInfo (call-through boom)))
        (is (= :closed (circuit-state)))))))

(deftest ^:synchronized circuit-untrusted?-covers-half-open-test
  (testing "embedder-circuit-untrusted? is true whenever the enabled breaker isn't closed -- both :open and
           :half-open -- so the health verdict can't flap as the breaker cycles between them"
    (mt/with-temporary-setting-values [semantic-search-embedder-circuit-breaker-enabled true]
      (doseq [state [:open :half-open]]
        (mt/with-dynamic-fn-redefs [semantic.embedding/embedder-circuit-state (constantly state)]
          (is (true? (semantic.embedding/embedder-circuit-untrusted?)) (str state " reads untrusted"))))
      (mt/with-dynamic-fn-redefs [semantic.embedding/embedder-circuit-state (constantly :closed)]
        (is (false? (semantic.embedding/embedder-circuit-untrusted?)) ":closed reads trusted"))))
  (testing "disabled -> trusted regardless of raw state (calls bypass the breaker)"
    (mt/with-temporary-setting-values [semantic-search-embedder-circuit-breaker-enabled false]
      (mt/with-dynamic-fn-redefs [semantic.embedding/embedder-circuit-state (constantly :half-open)]
        (is (false? (semantic.embedding/embedder-circuit-untrusted?)))))))

(deftest embedding-problem-schedules-idle-recovery-test
  (let [recoveries (atom 0)]
    (mt/with-dynamic-fn-redefs
      [embedding-health/embedding-service-reachable? (constantly {:reachable? true, :error nil})
       semantic.embedding/embedder-circuit-untrusted? (constantly true)
       embedding-health/request-circuit-recovery! #(swap! recoveries inc)]
      (is (string? (embedding-health/embedding-problem)))
      (is (= 1 @recoveries)))))

(deftest ^:synchronized open-circuit-recovery-waits-for-the-trial-window-test
  (let [breaker   (dh.cb/circuit-breaker {:failure-threshold 1 :success-threshold 1 :delay-ms 60000})
        scheduled (atom nil)]
    (with-redefs [semantic.embedding/embedder-circuit-breakers (atom {test-endpoint breaker})
                  embedding-health/recovery-state             (recovery-state)]
      (mt/with-dynamic-fn-redefs [semantic.embedding/get-configured-model (constantly test-embedding-model)]
        (is (thrown? Exception (call-through boom)))
        (is (= :open (circuit-state)))
        (mt/with-dynamic-fn-redefs [embedding-health/schedule-recovery! (fn [f _delay-ms] (reset! scheduled f))]
          (embedding-health/request-circuit-recovery!)
          (is (fn? @scheduled) "recovery is deferred until after the breaker permits a trial"))))))

(deftest ^:synchronized recovery-scheduling-failure-releases-claim-test
  (let [state (recovery-state)]
    (with-redefs [embedding-health/recovery-state state]
      (mt/with-dynamic-fn-redefs
        [semantic.embedding/embedder-circuit-untrusted? (constantly true)
         embedding-health/schedule-recovery!            (fn [_ _] (throw (ex-info "scheduler stopped" {})))]
        (is (nil? (embedding-health/request-circuit-recovery!)))
        (is (nil? (:claim @state)))))))

(deftest ^:synchronized failed-idle-recovery-schedules-another-trial-test
  (let [token   (Object.)
        state   (recovery-state :claim token, :last-start-ns 0)
        retries (atom 0)]
    (with-redefs [embedding-health/recovery-state state]
      (mt/with-dynamic-fn-redefs
        [semantic.embedding/embedder-circuit-untrusted? (constantly true)
         embedding-health/run-recovery-probe!           #(throw (ex-info "still down" {}))
         embedding-health/request-circuit-recovery!     #(swap! retries inc)]
        (#'embedding-health/recover-circuit! token)
        (is (nil? (:claim @state)))
        (is (= 1 @retries))))))

(deftest recovery-delay-backs-off-to-a-cap-test
  (let [delay-ms #'embedding-health/recovery-delay-ms]
    (is (= [30000 60000 120000] (map delay-ms [0 1 2])))
    (is (= (* 30 60 1000) (delay-ms 6) (delay-ms 1000))
        "an embedding service that keeps refusing, such as one the token isn't entitled to, is probed every 30
        minutes, not every 30 seconds")))

(deftest ^:synchronized failed-recovery-backs-off-the-next-trial-test
  (testing "each failed recovery doubles the delay before the next trial"
    (let [token  (Object.)
          state  (recovery-state :claim token, :last-start-ns nil, :failures 2)
          delays (atom [])]
      (with-redefs [embedding-health/recovery-state state]
        (mt/with-dynamic-fn-redefs
          [semantic.embedding/embedder-circuit-untrusted? (constantly true)
           embedding-health/run-recovery-probe!           #(throw (ex-info "403" {:status 403}))
           embedding-health/schedule-recovery!            (fn [_ delay-ms] (swap! delays conj delay-ms))]
          (#'embedding-health/recover-circuit! token)
          (is (= [240000] @delays))
          (is (= 3 (:failures @state)))
          (is (some? (:claim @state)) "the next trial holds the claim until it runs")
          (is (not (identical? token (:claim @state)))))))))

(deftest ^:synchronized trusted-breaker-without-a-close-resets-recovery-test
  (let [token   (Object.)
        state   (recovery-state :claim token, :last-start-ns (System/nanoTime), :delay-ms (* 30 60 1000),
                                :failures 6)
        delays  (atom [])
        probes  (atom 0)]
    (with-redefs [embedding-health/recovery-state state]
      (mt/with-dynamic-fn-redefs
        [semantic.embedding/embedder-circuit-untrusted? (constantly false)
         embedding-health/run-recovery-probe!           #(swap! probes inc)
         embedding-health/schedule-recovery!            (fn [_ delay-ms] (swap! delays conj delay-ms))]
        (#'embedding-health/recover-circuit! token)
        (is (zero? @probes))
        (is (empty? @delays))
        (mt/with-dynamic-fn-redefs [semantic.embedding/embedder-circuit-untrusted? (constantly true)]
          (embedding-health/request-circuit-recovery!)
          (is (= [30000] @delays)))))))

(deftest ^:synchronized requests-during-a-pending-trial-add-no-trials-test
  (testing "callers asking for recovery while a backed-off trial is pending don't schedule another"
    (let [state     (recovery-state :claim (Object.), :last-start-ns nil, :delay-ms (* 30 60 1000), :failures 6)
          scheduled (atom 0)]
      (with-redefs [embedding-health/recovery-state state]
        (mt/with-dynamic-fn-redefs
          [semantic.embedding/embedder-circuit-untrusted? (constantly true)
           embedding-health/schedule-recovery!            (fn [_ _] (swap! scheduled inc))]
          (dotimes [_ 3] (embedding-health/request-circuit-recovery!))
          (is (zero? @scheduled)))))))

(deftest ^:synchronized closing-the-breaker-resets-recovery-test
  (let [state (recovery-state :claim (Object.), :last-start-ns 0, :delay-ms (* 30 60 1000), :failures 5)
        idle  @(recovery-state)]
    (with-redefs [embedding-health/recovery-state state]
      (mt/with-dynamic-fn-redefs [semantic.embedding/embedder-circuit-untrusted? (constantly true)]
        (testing "another endpoint's breaker closing leaves the configured one's pending trial alone"
          (#'embedding-health/reset-recovery-on-close! :closed)
          (is (= 5 (:failures @state)))
          (is (some? (:claim @state)))))
      (mt/with-dynamic-fn-redefs [semantic.embedding/embedder-circuit-untrusted? (constantly false)]
        (#'embedding-health/reset-recovery-on-close! :half-open)
        (is (= 5 (:failures @state)))
        (#'embedding-health/reset-recovery-on-close! :closed)
        (is (= idle @state))))))

(deftest ^:synchronized a-new-outage-does-not-wait-for-a-trial-from-before-the-close-test
  (testing "traffic closes the breaker while a backed-off trial is pending, and it reopens before that trial fires"
    (let [stale     (Object.)
          state     (recovery-state :claim stale, :last-start-ns (System/nanoTime), :delay-ms (* 30 60 1000),
                                    :failures 6)
          scheduled (atom [])
          probes    (atom 0)]
      (with-redefs [embedding-health/recovery-state state]
        (mt/with-dynamic-fn-redefs
          [semantic.embedding/embedder-circuit-untrusted? (constantly true)
           embedding-health/run-recovery-probe!           #(swap! probes inc)
           embedding-health/schedule-recovery!            (fn [f delay-ms] (swap! scheduled conj [f delay-ms]))]
          (mt/with-dynamic-fn-redefs [semantic.embedding/embedder-circuit-untrusted? (constantly false)]
            (#'embedding-health/reset-recovery-on-close! :closed))
          (#'embedding-health/request-recovery-on-open! :open)
          (testing "the new outage schedules its own trial at the base delay"
            (is (= [30000] (map second @scheduled))))
          (let [claim (:claim @state)]
            (#'embedding-health/recover-circuit! stale)
            (testing "the stale trial neither probes nor releases the new claim"
              (is (zero? @probes))
              (is (identical? claim (:claim @state))))))))))

(deftest circuit-open-requests-idle-recovery-test
  (let [requests (atom 0)]
    (mt/with-dynamic-fn-redefs [embedding-health/request-circuit-recovery! #(swap! requests inc)]
      (#'embedding-health/request-recovery-on-open! :half-open)
      (#'embedding-health/request-recovery-on-open! :open)
      (is (= 1 @requests)))))

(deftest ^:synchronized state-change-persists-affected-checks-test
  (testing "a breaker state transition runs the registered hooks, persisting both embedder-dependent health
           checks immediately"
    (let [persisted (atom [])
          completed (CountDownLatch. 2)]
      (mt/with-dynamic-fn-redefs
        [health-inspector/run-and-save-check! (fn [check-name]
                                                (swap! persisted conj check-name)
                                                (.countDown completed))]
        (#'semantic.embedding/on-embedder-circuit-state-change! :open)
        (is (.await completed 5 TimeUnit/SECONDS) "state-change hooks did not finish")
        (is (= #{:semantic-search-index :nlq-retrieval} (set @persisted)))))))

(deftest ^:synchronized state-changes-run-serially-in-arrival-order-test
  (testing "transitions queue through one agent: a later transition's hooks can't overtake an earlier
           transition whose hook is still blocked (e.g. on a probe against a down service), so a slow
           pre-recovery check can't persist its stale result after the recovery one"
    (let [events    (atom [])
          entered   (CountDownLatch. 1)
          release   (CountDownLatch. 1)
          completed (CountDownLatch. 2)
          hook   (fn [state]
                   (when (= :half-open state)
                     (.countDown entered)
                     (.await release 5 TimeUnit/SECONDS))
                   (swap! events conj state)
                   (.countDown completed))]
      (mt/with-dynamic-fn-redefs
        [health-inspector/run-and-save-check! (constantly nil)]
        (try
          (swap! semantic.embedding/embedder-circuit-state-change-hooks conj hook)
          (#'semantic.embedding/on-embedder-circuit-state-change! :half-open)
          (is (.await entered 5 TimeUnit/SECONDS) "half-open hook did not start")
          (#'semantic.embedding/on-embedder-circuit-state-change! :closed)
          (is (= [] @events) ":closed stays queued behind the blocked :half-open run")
          (.countDown release)
          (is (.await completed 5 TimeUnit/SECONDS) "queued hooks did not finish")
          (is (= [:half-open :closed] @events))
          (finally
            (.countDown release)
            (swap! semantic.embedding/embedder-circuit-state-change-hooks disj hook)))))))
