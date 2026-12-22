(ns metabase.analytics.metaplow-test
  (:require
   [clj-http.client :as http]
   [clojure.test :refer :all]
   [diehard.circuit-breaker :as dh.cb]
   [metabase.analytics.metaplow :as metaplow]
   [metabase.analytics.prometheus :as prometheus]
   [metabase.analytics.settings :as analytics.settings]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.global-system.test-util :as gs.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.retry :as retry]
   [metabase.version.core :as version])
  (:import
   (dev.failsafe CircuitBreaker)
   (java.net ConnectException)
   (java.util.concurrent CountDownLatch ExecutorService TimeUnit)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- send-stub
  "Returns `[attempts stub]`, where `stub` stands in for [[metabase.analytics.metaplow/send-event!]] and `attempts`
  counts the calls to it. `stub` hands back `responses` in order, repeating the last once exhausted, after sleeping
  `sleep-ms` to stand in for a slow collector. After `limit` calls it switches to a non-retryable status, so a retry
  policy that has gone unbounded fails an assertion loudly instead of hanging the run."
  [responses & {:keys [limit sleep-ms] :or {limit 20 sleep-ms 0}}]
  (let [attempts  (atom 0)
        responses (vec responses)]
    [attempts (fn [_payload]
                (let [n (swap! attempts inc)]
                  (when (pos? sleep-ms)
                    (Thread/sleep (long sleep-ms)))
                  (if (> n limit)
                    {:status 400}
                    (nth responses (min (dec n) (dec (count responses)))))))]))

(defmacro ^:private with-fast-retries
  "Run `body` under the real retry policy with its backoff collapsed, so tests that exhaust retries don't sleep for
  seconds. The attempt count and the duration ceiling still come from the policy itself.

  Only for sends driven directly from the test thread. Queued events are sent on worker threads, which don't see the
  test thread's dynamic bindings, so wrapping a [[metabase.analytics.metaplow/track-event!]] call in this would not
  collapse the backoff."
  [& body]
  `(binding [retry/*test-time-config-hook* #(assoc % :backoff-ms [1 2])]
     ~@body))

(deftest build-payload-test
  (testing "Schemas with an `:event` key produce `<schema>.<event>` and the event key is removed from data"
    (let [payload (#'metaplow/build-payload :snowplow/dashboard
                                            {:event :dashboard-created :dashboard-id 42 :num-tabs 1})]
      (is (=? {:type    "event"
               :payload {:name "dashboard.dashboard_created"
                         :data {"dashboard_id" 42
                                "num_tabs"     1}}}
              payload))
      (is (not (contains? (get-in payload [:payload :data]) "event")))))
  (testing "Schemas without an `:event` key produce `<schema>` and keep the full payload"
    (is (=? {:payload {:name "instance_stats"
                       :data {"metric_one" 1
                              "metric_two" 2}}}
            (#'metaplow/build-payload :snowplow/instance_stats {:metric_one 1 :metric_two 2}))))
  (testing "Top-level payload has the expected keys: website / id / hostname / tag / name / data"
    (let [{:keys [payload]} (#'metaplow/build-payload :snowplow/dashboard {:event :dashboard-created})]
      (is (= #{:website :id :hostname :tag :name :data} (set (keys payload))))
      (is (=? {:website  string?
               :id       (analytics.settings/analytics-uuid)
               :hostname "anonymous.metabase.com"
               :tag      "metabase-instance"}
              payload))))
  (testing "`data` is enriched with version_tag and plan on every event"
    (is (=? {:payload {:data {"version_tag" (:tag (version/version))
                              "plan"        string?}}}
            (#'metaplow/build-payload :snowplow/dashboard {:event :dashboard-created}))))
  (testing "Keyword keys and values become snake_case strings"
    (is (=? {:payload {:name "database.database_connection_successful"
                       :data {"database"    "postgres"
                              "database_id" 1
                              "source"      "admin"}}}
            (#'metaplow/build-payload :snowplow/database
                                      {:event       :database-connection-successful
                                       :database    :postgres
                                       :database-id 1
                                       :source      :admin}))))
  (testing "hostname matches the FE's anonymized constant regardless of site-url"
    (mt/with-temporary-setting-values [site-url "https://stats.metabase.com/"]
      (is (=? {:payload {:hostname "anonymous.metabase.com"}}
              (#'metaplow/build-payload :snowplow/dashboard {:event :dashboard-created}))))))

(defn- track-with-collecting-enqueue!
  "Calls `track-event!` with [[metabase.analytics.metaplow/enqueue!]] stubbed out, and returns
  `[returned-value enqueued-payloads]`."
  []
  (let [collector (atom [])]
    (mt/with-dynamic-fn-redefs [metaplow/enqueue! (fn [payload]
                                                    (swap! collector conj payload)
                                                    true)]
      [(metaplow/track-event! :snowplow/dashboard {:event :dashboard-created}) @collector])))

(deftest tracking-disabled-test
  (testing "When metaplow-tracking-enabled is false the event is not enqueued and the call returns false"
    (testing "- no collector URL resolves"
      (mt/with-temporary-setting-values [anon-tracking-enabled true
                                         metaplow-url          nil]
        (is (= [false []] (track-with-collecting-enqueue!)))))
    (testing "- anonymous tracking is off, even though a collector URL resolves"
      (mt/with-temporary-setting-values [anon-tracking-enabled false
                                         metaplow-url          "http://fake-metaplow/api/send"]
        (is (= [false []] (track-with-collecting-enqueue!))))))
  (testing "With anonymous tracking on and a collector URL resolved, the event is enqueued"
    (mt/with-temporary-setting-values [anon-tracking-enabled true
                                       metaplow-url          "http://fake-metaplow/api/send"]
      (let [[returned payloads] (track-with-collecting-enqueue!)]
        (is (true? returned))
        (is (=? [{:payload {:name "dashboard.dashboard_created"}}] payloads))))))

(deftest send-event!-test
  (mt/with-temporary-setting-values [metaplow-url "http://fake-metaplow/api/send"]
    (testing "The collector's response is returned as-is"
      (mt/with-dynamic-fn-redefs [http/post (fn [_url _opts] {:status 200 :body "ok"})]
        (is (=? {:status 200} (#'metaplow/send-event! {:type "event"})))))
    (testing "A connection failure is caught and reported as status -1"
      (mt/with-dynamic-fn-redefs [http/post (fn [_url _opts] (throw (ConnectException. "nope")))]
        (is (= {:status -1} (#'metaplow/send-event! {:type "event"})))))
    (testing "The payload is POSTed to `metaplow-url` as JSON"
      (let [calls (atom [])]
        (mt/with-dynamic-fn-redefs [http/post (fn [url opts] (swap! calls conj [url opts]) {:status 200})]
          (#'metaplow/send-event! {:type "event" :payload {:name "dashboard.created"}})
          (let [[[url opts]] @calls]
            (is (= "http://fake-metaplow/api/send" url))
            (is (= :json (:content-type opts)))
            (is (= {"type" "event" "payload" {"name" "dashboard.created"}}
                   (json/decode (:body opts))))))))))

(deftest retry-policy-test
  (testing "The policy is explicit in code rather than inherited from the retry library's defaults"
    (is (=? {:max-retries     2
             :backoff-ms      [500 2000]
             :max-duration-ms 5000}
            @#'metaplow/retry-policy)))
  ;; a breaker of its own, so breaker state neither leaks in from another test nor out of this one. Plain
  ;; `with-redefs`: the var holds a CircuitBreaker, which `mt/with-dynamic-fn-redefs` rejects as a non-fn
  (with-redefs [metaplow/breaker (#'metaplow/new-breaker nil)]
    (with-fast-retries
      (testing "A permanently failing collector is attempted a bounded number of times, then given up on"
        (let [[attempts stub] (send-stub [{:status -1}])]
          (mt/with-dynamic-fn-redefs [metaplow/send-event! stub]
            (is (= :error (#'metaplow/send-event-with-retries! {:type "event"})))
            (is (= 3 @attempts) "one initial attempt plus two retries, and no more"))))
      (testing "A collector that accepts the event is called exactly once"
        (let [[attempts stub] (send-stub [{:status 200}])]
          (mt/with-dynamic-fn-redefs [metaplow/send-event! stub]
            (is (= :sent (#'metaplow/send-event-with-retries! {:type "event"})))
            (is (= 1 @attempts)))))
      (testing "A transient failure is retried and the retry's success is reported as `:sent`"
        (let [[attempts stub] (send-stub [{:status 503} {:status 200}])]
          (mt/with-dynamic-fn-redefs [metaplow/send-event! stub]
            (is (= :sent (#'metaplow/send-event-with-retries! {:type "event"})))
            (is (= 2 @attempts)))))
      (testing "A status the collector will never accept is not retried"
        (doseq [status [400 401 403 410 422]]
          (let [[attempts stub] (send-stub [{:status status}])]
            (mt/with-dynamic-fn-redefs [metaplow/send-event! stub]
              (is (= :error (#'metaplow/send-event-with-retries! {:type "event"})))
              (is (= 1 @attempts) (str "status " status " should not be retried")))))))
    (testing "An attempt that outlasts the duration ceiling is not retried, even though retries remain"
      ;; the real ceiling is 5s and `send-event!`'s own timeouts are 5s apiece, so against a collector that drops
      ;; packets rather than refusing the connection a failing event gets one attempt, not three
      ;; `update ... min` rather than `assoc`, so this fails loudly if the policy ever loses its duration ceiling
      (binding [retry/*test-time-config-hook* #(-> (update % :max-duration-ms min 10)
                                                   (assoc :backoff-ms [1 2]))]
        (let [[attempts stub] (send-stub [{:status -1}] :sleep-ms 50)]
          (mt/with-dynamic-fn-redefs [metaplow/send-event! stub]
            (is (= :error (#'metaplow/send-event-with-retries! {:type "event"})))
            (is (= 1 @attempts) "the duration ceiling stopped the retries")))))))

(deftest circuit-breaker-test
  (testing "The breaker policy is explicit in code: a failure threshold, a cooldown, and a success threshold"
    (is (=? {:failure-threshold 10
             :delay-ms          60000
             :success-threshold 1}
            @#'metaplow/breaker-config)))
  (with-fast-retries
    (testing "Ten consecutive failed events open the breaker, and further events are rejected without a send"
      (let [breaker         (#'metaplow/new-breaker nil)
            [attempts stub] (send-stub [{:status -1}] :limit 200)]
        (with-redefs [metaplow/breaker breaker]
          (mt/with-dynamic-fn-redefs [metaplow/send-event! stub]
            (is (= (repeat 10 :error)
                   (vec (repeatedly 10 #(#'metaplow/send-event-with-retries! {:type "event"}))))
                "the first ten events are attempted and fail")
            (is (= 30 @attempts) "ten events at three attempts each")
            (is (= :open (dh.cb/state breaker)))
            (reset! attempts 0)
            (is (= :rejected (#'metaplow/send-event-with-retries! {:type "event"})))
            (is (zero? @attempts) "no send is attempted while the breaker is open")))))
    (testing "A success closes the breaker again once it half-opens"
      (let [breaker (#'metaplow/new-breaker nil)]
        (with-redefs [metaplow/breaker breaker]
          (let [[_ fail] (send-stub [{:status -1}] :limit 200)]
            (mt/with-dynamic-fn-redefs [metaplow/send-event! fail]
              (dotimes [_ 10] (#'metaplow/send-event-with-retries! {:type "event"}))
              (is (= :open (dh.cb/state breaker)))))
          ;; stand in for the 60-second cooldown elapsing, rather than racing a timer
          (.halfOpen ^CircuitBreaker breaker)
          (let [[attempts ok] (send-stub [{:status 200}])]
            (mt/with-dynamic-fn-redefs [metaplow/send-event! ok]
              (is (= :sent (#'metaplow/send-event-with-retries! {:type "event"}))
                  "the half-open probe is let through")
              (is (= 1 @attempts))
              (is (= :closed (dh.cb/state breaker)))))
          (testing "and a later failure is attempted rather than rejected"
            (let [[attempts fail] (send-stub [{:status -1}])]
              (mt/with-dynamic-fn-redefs [metaplow/send-event! fail]
                (is (= :error (#'metaplow/send-event-with-retries! {:type "event"})))
                (is (= 3 @attempts))))))))))

(deftest error-metrics-test
  (mt/with-prometheus-system! [_ system]
    (let [errors (fn [stage]
                   (or (mt/metric-value system :metabase-metaplow/errors {:stage stage}) 0.0))]
      (testing "A failed outbound attempt is counted against the send stage"
        (mt/with-temporary-setting-values [metaplow-url "http://fake-metaplow/api/send"]
          (mt/with-dynamic-fn-redefs [http/post (fn [_url _opts] (throw (ConnectException. "nope")))]
            (#'metaplow/send-event! {:type "event"})))
        (is (= 1.0 (errors :send-event!))))
      (with-fast-retries
        (let [[_ fail] (send-stub [{:status -1}] :limit 200)]
          (with-redefs [metaplow/breaker (#'metaplow/new-breaker nil)]
            (mt/with-dynamic-fn-redefs [metaplow/send-event! fail]
              (testing "Giving up on an event is counted against the delivery stage"
                (#'metaplow/send-event-with-retries! {:type "event"})
                (is (= 1.0 (errors :send-event-with-retries!)))
                (is (= 0.0 (errors :circuit-breaker-open))))
              (testing "A breaker rejection is counted under its own stage, distinct from a delivery failure"
                (dotimes [_ 9] (#'metaplow/send-event-with-retries! {:type "event"}))
                (is (= 10.0 (errors :send-event-with-retries!)))
                (#'metaplow/send-event-with-retries! {:type "event"})
                (is (= 1.0 (errors :circuit-breaker-open)))
                (is (= 10.0 (errors :send-event-with-retries!))
                    "a rejected event is not also counted as a delivery failure")))))))))

(defn- with-test-workers
  "Calls `(f workers)` with Metaplow's workers bound, for this thread, to workers that call `send!` on each event."
  [send! f]
  (let [workers (#'metaplow/start-workers send!)]
    (try
      (mc/with-bindings {@#'metaplow/workers-component workers}
        (f workers))
      (finally
        (#'metaplow/stop-workers workers)))))

(deftest track-event-integration-test
  (mt/with-temporary-setting-values [metaplow-url "http://fake-metaplow/api/send"
                                     anon-tracking-enabled true]
    (testing "track-event! starts the production workers, sends through send-event-with-retries!, and stops cleanly"
      (gs.tu/with-root @#'metaplow/workers-component nil
        (let [received (promise)]
          ;; worker threads don't see per-thread redefs, so only a root swap reaches them
          #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
          (with-redefs [metaplow/breaker     (#'metaplow/new-breaker nil)
                        metaplow/send-event! (fn [conn-mgr payload]
                                               (deliver received {:conn-mgr conn-mgr, :payload payload})
                                               {:status 200})]
            (try
              (is (true? (metaplow/track-event! :snowplow/dashboard {:event :dashboard-created :dashboard-id 7})))
              (let [result (deref received 1000 ::timeout)]
                (is (not= ::timeout result)
                    "No worker took the event within 1s")
                (when (not= ::timeout result)
                  (is (some? (:conn-mgr result)))
                  (is (=? {:type    "event"
                           :payload {:name "dashboard.dashboard_created"
                                     :data {"dashboard_id" 7}}}
                          (:payload result)))))
              (finally
                (let [{:keys [^Thread pump ^ExecutorService executor]} @@#'metaplow/workers-component]
                  (system/stop! @#'metaplow/workers-component)
                  (is (not (.isAlive pump)))
                  (is (.isTerminated executor)))))))))
    (testing "Sending 200 events: all of them are sent"
      (let [received (atom [])
            latch    (CountDownLatch. 200)]
        (with-test-workers
          (fn [payload]
            (swap! received conj payload)
            (.countDown latch))
          (fn [_]
            (doseq [i (range 1 201)]
              (metaplow/track-event! :snowplow/dashboard {:event :dashboard-created :dashboard-id i}))
            (is (true? (.await latch 1 TimeUnit/SECONDS))
                "The workers did not send all 200 events within 1s")
            (is (= 200 (count @received)))
            (is (= (set (range 1 201))
                   (set (map #(get-in % [:payload :data "dashboard_id"]) @received))))))))))

(defn- wait-until
  "Polls `pred` until it holds, for at most 5 seconds; returns whether it held."
  [pred]
  (boolean (u/poll {:thunk pred, :done? identity, :timeout-ms 5000, :interval-ms 10})))

(defn- blocking-worker
  "A `send!` for [[metaplow/start-workers]] that holds each send until `release` counts down, tracking in `stats`
  how many are running, the most that ran at once, and the ids sent."
  [stats ^CountDownLatch release]
  (fn [{:keys [id]}]
    (let [running (:running (swap! stats update :running inc))]
      (swap! stats update :most-running max running))
    (.await release)
    (swap! stats #(-> % (update :running dec) (update :sent conj id)))))

(deftest ^:parallel workers-test
  (let [stats   (atom {:running 0, :most-running 0, :sent []})
        release (CountDownLatch. 1)
        workers (#'metaplow/start-workers (blocking-worker stats release)
                                          {:capacity 5, :worker-count 2})
        status  #(#'metaplow/queue-status workers)]
    (try
      (testing "Starts idle with zero active workers and an empty queue"
        (is (= {:queued 0, :active 0} (status))))
      (testing "Events beyond `worker-count` wait in the queue, and events beyond its capacity are dropped"
        (is (every? true? (map #(#'metaplow/offer workers {:id %}) (range 2))))
        (is (wait-until #(= 2 (:running @stats))))
        ;; The pump takes one event and parks on `permits`; the next 5 fill `queue`.
        (is (true? (#'metaplow/offer workers {:id 2})))
        (is (wait-until #(zero? (:queued (status)))))
        (is (every? true? (map #(#'metaplow/offer workers {:id %}) (range 3 8))))
        (is (= {:queued 5, :active 2} (status)))
        (is (= [3 4 5 6 7]
               (map :id (:queue workers)))
            "the queue holds the waiting payloads directly")
        (is (false? (#'metaplow/offer workers {:id 8}))))
      (testing "Once workers free up every queued event is sent, never more than `worker-count` at once"
        (.countDown release)
        (is (wait-until #(= 8 (count (:sent @stats)))))
        (is (wait-until #(= {:queued 0, :active 0} (status))))
        (is (= (set (range 8)) (set (:sent @stats))))
        (is (= 2 (:most-running @stats))))
      (testing "An event after the queue has drained is sent normally"
        (is (true? (#'metaplow/offer workers {:id 9})))
        (is (wait-until #(= 9 (count (:sent @stats)))))
        (is (wait-until #(= {:queued 0, :active 0} (status)))))
      (finally
        (.countDown release)
        (#'metaplow/stop-workers workers)))))

(deftest ^:parallel workers-use-fresh-virtual-threads-test
  (testing "Each send runs on a fresh virtual thread rather than pooling virtual threads"
    (let [threads (atom [])
          done    (CountDownLatch. 2)
          workers (#'metaplow/start-workers (fn [_]
                                              (swap! threads conj (Thread/currentThread))
                                              (.countDown done))
                                            {:worker-count 1})]
      (try
        (#'metaplow/offer workers {:id 1})
        (is (wait-until #(= 1 (count @threads))))
        (#'metaplow/offer workers {:id 2})
        (is (true? (.await done 1 TimeUnit/SECONDS)))
        (let [[^Thread t1 ^Thread t2] @threads]
          (is (.isVirtual t1))
          (is (.isVirtual t2))
          (is (not= t1 t2) "virtual threads should not be reused across events"))
        (finally
          (#'metaplow/stop-workers workers))))))

(deftest ^:parallel workers-exception-test
  (testing "An exception thrown by `send!` does not stop the workers"
    (let [sent    (atom #{})
          workers (#'metaplow/start-workers (fn [{:keys [id]}]
                                              (when (= 1 id)
                                                (throw (RuntimeException. "boom")))
                                              (swap! sent conj id))
                                            {:worker-count 1})]
      (try
        (doseq [id [1 2 3]]
          (#'metaplow/offer workers {:id id}))
        (is (wait-until #(= #{2 3} @sent)))
        (finally
          (#'metaplow/stop-workers workers))))))

(deftest ^:parallel stop-workers-test
  (testing "Stopping interrupts running sends, drops queued events, and rejects new ones"
    (let [stats   (atom {:running 0, :most-running 0, :sent []})
          release (CountDownLatch. 1)
          workers (#'metaplow/start-workers (blocking-worker stats release) {:capacity 10, :worker-count 2})]
      (try
        (dotimes [i 6]
          (#'metaplow/offer workers {:id i}))
        (is (wait-until #(= 2 (:running @stats))))
        (#'metaplow/stop-workers workers)
        (is (= {:queued 0, :active 0} (#'metaplow/queue-status workers)))
        (is (= [] (:sent @stats)))
        (is (false? (#'metaplow/offer workers {:id 99})))
        (finally
          (.countDown release)
          (#'metaplow/stop-workers workers))))))

(deftest workers-metrics-test
  (mt/with-prometheus-system! [_ system]
    (let [metric       (fn [k & [labels]]
                         (or (if labels
                               (mt/metric-value system k labels)
                               (mt/metric-value system k))
                             0.0))
          pull-gauges! (:f (prometheus/pull-collector ::metaplow/workers))]
      (testing "Successful deliveries increment events-sent; failures do not"
        (with-redefs [metaplow/breaker (#'metaplow/new-breaker nil)]
          (let [[_ ok] (send-stub [{:status 200}])]
            (mt/with-dynamic-fn-redefs [metaplow/send-event! ok]
              (is (= :sent (#'metaplow/send-event-with-retries! {:type "event"})))
              (is (= 1.0 (metric :metabase-metaplow/events-sent)))))
          (with-fast-retries
            (let [[_ fail] (send-stub [{:status -1}])]
              (mt/with-dynamic-fn-redefs [metaplow/send-event! fail]
                (is (= :error (#'metaplow/send-event-with-retries! {:type "event"})))
                (is (= 1.0 (metric :metabase-metaplow/events-sent))))))))
      (testing "Scraping reports zero without starting the workers"
        (mc/with-bindings {@#'metaplow/workers-component nil}
          (pull-gauges!)
          (is (nil? @@#'metaplow/workers-component))
          (is (= 0.0 (metric :metabase-metaplow/queue-depth)))
          (is (= 0.0 (metric :metabase-metaplow/active-workers)))))
      (testing "Unexpected worker exceptions are counted under the `:worker` stage"
        (let [done    (CountDownLatch. 1)
              workers (#'metaplow/start-workers (fn [_]
                                                  (.countDown done)
                                                  (throw (RuntimeException. "boom")))
                                                {:worker-count 1})]
          (try
            (#'metaplow/offer workers {:id 1})
            (is (true? (.await done 1 TimeUnit/SECONDS)))
            (is (wait-until #(= 1.0 (metric :metabase-metaplow/errors {:stage :worker}))))
            (finally
              (#'metaplow/stop-workers workers)))))
      (testing "Queue depth and active workers are scraped, and a dropped event counts as an enqueue! error"
        (let [stats   (atom {:running 0, :most-running 0, :sent []})
              release (CountDownLatch. 1)
              workers (#'metaplow/start-workers (blocking-worker stats release) {:capacity 3, :worker-count 2})]
          (try
            (mc/with-bindings {@#'metaplow/workers-component workers}
              (is (every? true? (map #(#'metaplow/enqueue! {:id %}) (range 2))))
              (is (wait-until #(= 2 (:running @stats))))
              ;; The pump takes one event and parks on `permits`; the next 3 fill `queue`.
              (is (true? (#'metaplow/enqueue! {:id 2})))
              (is (wait-until #(zero? (:queued (#'metaplow/queue-status workers)))))
              (is (every? true? (map #(#'metaplow/enqueue! {:id %}) (range 3 6))))
              (is (false? (#'metaplow/enqueue! {:id 6})))
              (is (= 1.0 (metric :metabase-metaplow/errors {:stage :enqueue!})))
              (pull-gauges!)
              (is (= 3.0 (metric :metabase-metaplow/queue-depth)))
              (is (= 2.0 (metric :metabase-metaplow/active-workers)))
              (.countDown release)
              (is (wait-until #(= 6 (count (:sent @stats)))))
              (is (wait-until #(zero? (:active (#'metaplow/queue-status workers)))))
              (pull-gauges!)
              (is (= 0.0 (metric :metabase-metaplow/queue-depth)))
              (is (= 0.0 (metric :metabase-metaplow/active-workers))))
            (finally
              (.countDown release)
              (#'metaplow/stop-workers workers))))))))
