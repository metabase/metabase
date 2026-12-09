(ns metabase.analytics.prometheus-test
  (:require
   [clj-http.client :as http]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [iapetos.core :as prometheus-core]
   [iapetos.registry :as registry]
   [metabase.analytics.prometheus :as prometheus]
   [metabase.app-db.connection-pool-setup :as mdb.connection-pool-setup]
   [metabase.app-db.data-source :as mdb.data-source]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.search.engine :as search.engine]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u])
  (:import
   (com.mchange.v2.c3p0 DataSources)
   (io.prometheus.client Collector GaugeMetricFamily)
   (java.lang.management ManagementFactory)))

(set! *warn-on-reflection* true)

;; ensure a handler to instrument with jetty_stats and a db so the c3p0 stats have at least one connection
(use-fixtures :once (fixtures/initialize :db :web-server))

(def ^:private common-metrics
  "Common metric types from the registry"
  #{"c3p0_max_pool_size"
    "c3p0_min_pool_size"
    "c3p0_num_busy_connections"
    "c3p0_num_connections"
    "c3p0_num_idle_connections"
    "jetty_async_dispatches_total"
    "jetty_async_requests_total"
    "jetty_async_requests_waiting"
    "jetty_async_requests_waiting_max"
    "jetty_dispatched_active"
    "jetty_dispatched_active_max"
    "jetty_dispatched_time_max"
    "jetty_dispatched_time_seconds_total"
    "jetty_dispatched_total"
    "jetty_expires_total"
    "jetty_request_time_max_seconds"
    "jetty_requests_active"
    "jetty_requests_active_max"
    "jetty_requests_total"
    "jetty_responses_bytes_total"
    "jetty_responses_total"
    "jetty_stats_seconds"
    "jvm_gc_collection_seconds_count"
    "jvm_gc_collection_seconds_sum"
    "jvm_memory_bytes_committed"
    "jvm_memory_bytes_init"
    "jvm_memory_bytes_max"
    "jvm_memory_bytes_used"
    "jvm_memory_objects_pending_finalization"
    "jvm_memory_pool_bytes_committed"
    "jvm_memory_pool_bytes_init"
    "jvm_memory_pool_bytes_max"
    "jvm_memory_pool_bytes_used"
    "jvm_memory_pool_collection_committed_bytes"
    "jvm_memory_pool_collection_init_bytes"
    "jvm_memory_pool_collection_max_bytes"
    "jvm_memory_pool_collection_used_bytes"
    "jvm_threads_current"
    "jvm_threads_daemon"
    "jvm_threads_deadlocked"
    "jvm_threads_deadlocked_monitor"
    "jvm_threads_peak"
    "jvm_threads_started_total"
    "jvm_threads_state"
    "process_cpu_seconds_total"
    "process_max_fds"
    "process_open_fds"
    "process_start_time_seconds"
    "jetty_request_time_seconds_total"
    "quartz_tasks_executed"
    "quartz_tasks_states"})

(defn- metric-tags
  "Returns a set of tags of prometheus metrics. Ie logs are
  ```
  jvm_threads_state{state=\"TERMINATED\",} 0.0
  jvm_threads_peak 141.0
  ```
  Returns #{\"jvm_threads_state\" \"jvm_threads_peak\"}."
  [port]
  (->> (http/get (format "http://localhost:%s/metrics"
                         port))
       :body
       str/split-lines
       (into #{}
             (comp (filter (complement #(str/starts-with? % "#")))
                   ;; lines look like "jvm_memory_pool_collection_init_bytes{pool=\"G1 Survivor Space\",} 0.0"
                   (map (fn [line] (re-find #"^[_a-z0-9]*" line)))))))

(defn- metric-lines
  "Returns a sequence of log lines with comments removed."
  [port]
  (->> (http/get (format "http://localhost:%s/metrics"
                         port))
       :body
       str/split-lines
       (remove #(str/starts-with? % "#"))))

(deftest web-server-test
  (testing "Can get metrics from the web-server"
    (mt/with-prometheus-system! [port _]
      (let [metrics-in-registry (metric-tags port)]
        (is (seq (set/intersection common-metrics metrics-in-registry))
            "Did not get metrics from the port"))))
  (testing "Throws helpful message if cannot start server"
    ;; start another system on the same port
    (mt/with-prometheus-system! [port _]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"Failed to initialize Prometheus on port"
                            (#'prometheus/make-prometheus-system port "test-failure"))))))

(deftest c3p0-collector-test
  (testing "Registry has c3p0 registered"
    (mt/with-prometheus-system! [_ system]
      (let [registry       (.registry system)
            c3p0-collector (registry/get registry {:name      "c3p0-stats"
                                                   :namespace "metabase_database"}
                                         nil)]
        (is c3p0-collector "c3p0 stats not found"))))
  (testing "Registry has an entry for each database in [[prometheus/connection-pool-info]]"
    (mt/with-prometheus-system! [_ system]
      (let [registry       (.registry system)
            c3p0-collector (registry/get registry {:name      "c3p0_stats"
                                                   :namespace "metabase_database"}
                                         nil)
            _              (assert c3p0-collector "Did not find c3p0 collector")
            measurements   (.collect ^Collector c3p0-collector)
            _              (is (pos? (count measurements))
                               "No measurements taken")]
        (is (= (count (prometheus/connection-pool-info))
               (count (.samples ^GaugeMetricFamily (first measurements))))
            "Expected one entry per database for each measurement"))))
  (testing "Registry includes c3p0 stats"
    (mt/with-prometheus-system! [port _]
      (let [[db-name values] (first (prometheus/connection-pool-info))
            tag-name         (comp :label #'prometheus/label-translation)
            expected-lines   (set (for [[tag value] values]
                                    (format "%s{database=\"%s\",} %s"
                                            (tag-name tag) db-name (double value))))
            actual-lines     (into #{} (filter #(str/starts-with? % "c3p0"))
                                   (metric-lines port))]
        (is (seq (set/intersection expected-lines actual-lines))
            "Registry does not have c3p0 metrics in it")))))

(defn- start-daemon-thread! ^Thread [^String thread-name f]
  (doto (Thread. ^Runnable f thread-name)
    (.setDaemon true)
    (.start)))

(deftest connection-pool-info-does-not-deadlock-pool-construction-test
  (testing "reading pool stats while another thread builds a pool must not deadlock (swaldman/c3p0#95)"
    ;; The application, Quartz and semantic-search pools are built outside the warehouse pool guard. A scrape that
    ;; overlapped one of those constructions used to deadlock inside c3p0 (JMX read locks the pool MBean then the
    ;; pool; construction locks them the other way round) and then hold the guard forever, so no warehouse pool could
    ;; be built afterwards. One thread scrapes continuously, one builds and destroys a fixed number of pools through
    ;; the app-db path, and a third builds a warehouse pool through the guarded path. All three must finish.
    (let [num-builds      25
          timeout-ms      10000
          stop?           (atom false)
          errors          (atom [])
          scrapes         (atom 0)
          first-scrape    (promise)
          builds-done     (promise)
          warehouse-built (promise)]
      (mt/with-temp [:model/Database db {:engine :h2, :details {:db (str "mem:" (mt/random-name))}}]
        (try
          (start-daemon-thread!
           "prometheus-test-scraper"
           (fn []
             (while (not @stop?)
               (try
                 (prometheus/connection-pool-info)
                 (swap! scrapes inc)
                 (deliver first-scrape true)
                 (catch Exception e
                   (swap! errors conj e))))))
          (start-daemon-thread!
           "prometheus-test-app-pool-builder"
           (fn []
             (dotimes [_ num-builds]
               (try
                 (let [pool (mdb.connection-pool-setup/connection-pool-data-source
                             :h2
                             (mdb.data-source/raw-connection-string->DataSource
                              (format "jdbc:h2:mem:%s" (mt/random-name))))]
                   (DataSources/destroy pool))
                 (catch Exception e
                   (swap! errors conj e))))
             (deliver builds-done true)))
          (start-daemon-thread!
           "prometheus-test-warehouse-pool-builder"
           (fn []
             ;; start once scraping is under way, so a wedged guard is what this thread would run into
             (when (true? (deref first-scrape timeout-ms false))
               (try
                 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))
                 (deliver warehouse-built true)
                 (catch Exception e
                   (swap! errors conj e))))))
          (is (true? (deref builds-done timeout-ms false))
              "the pool-building thread did not finish its builds: a build deadlocked with a scrape")
          (is (nil? (.findDeadlockedThreads (ManagementFactory/getThreadMXBean)))
              "a scrape deadlocked with a pool construction")
          (is (pos? @scrapes) "the scrape thread never completed a read")
          (is (true? (deref warehouse-built timeout-ms false))
              "the warehouse pool build did not complete: the pool guard is wedged")
          (is (empty? @errors))
          (finally
            (reset! stop? true)
            (sql-jdbc.conn/invalidate-pool-for-db! (:id db))))))))

(deftest email-collector-test
  (testing "Registry has email metrics registered"
    (mt/with-prometheus-system! [port _]
      (is (= #{"metabase_email_messages_total" "metabase_email_message_errors_total"}
             (->> (metric-lines port)
                  (map #(str/split % #"\s+"))
                  (map first)
                  (filter #(str/starts-with? % "metabase_email_"))
                  set))))))

(deftest no-created-series-test
  (testing "the endpoint has no `_created` series, which the Prometheus client adds to each counter and histogram"
    (mt/with-prometheus-system! [port system]
      (let [registry (-> (:registry system)
                         (prometheus-core/register
                          (prometheus-core/counter :test/things-created {:description "A counter whose own name ends in created."})
                          (prometheus-core/histogram :test/durations {:description "A histogram." :buckets [1 10]})))]
        (prometheus-core/inc registry :test/things-created)
        (prometheus-core/observe registry :test/durations 5)
        (let [body  (:body (http/get (format "http://localhost:%s/metrics" port)))
              names (into #{} (comp (remove #(str/starts-with? % "#"))
                                    (map #(re-find #"^[_a-zA-Z0-9:]+" %)))
                          (str/split-lines body))]
          (testing "a counter and a histogram keep their other series"
            (is (contains? names "test_things_created_total"))
            (is (contains? names "test_durations_count"))
            (is (contains? names "test_durations_bucket")))
          (testing "no series and no family declaration ends in `_created`"
            (is (= [] (filterv #(str/ends-with? % "_created") names)))
            (is (= [] (vec (re-seq #"(?m)^# TYPE \S+_created .*$" body))))))))))

(defn approx=
  "Check that `actual` is within `epsilon` of `expected`.

  Useful for checking near-equality of floating-point values."
  ([expected actual]
   (approx= expected actual 0.001))
  ([expected actual epsilon]
   (< (abs (- actual expected)) epsilon)))

(deftest inc!-test
  (testing "inc throws when called with an unknown metric"
    (mt/with-prometheus-system! [_ _system]
      (is (thrown-with-msg? RuntimeException
                            #"error when updating metric"
                            (prometheus/inc! :metabase-email/unknown-metric)))))
  (testing "inc is recorded for known metrics"
    (mt/with-prometheus-system! [_ system]
      (prometheus/inc! :metabase-email/messages)
      (is (approx= 1 (mt/metric-value system :metabase-email/messages)))))
  (testing "inc with labels is correctly recorded"
    (mt/with-prometheus-system! [_ system]
      (prometheus/inc! :metabase-notification/send-ok {:payload-type :notification/card} 1)
      (is (approx= 1 (mt/metric-value system :metabase-notification/send-ok {:payload-type :notification/card}))))))

(deftest dec!-test
  (testing "dec throws when called with an unknown metric"
    (mt/with-prometheus-system! [_ _system]
      (is (thrown-with-msg? RuntimeException
                            #"error when updating metric"
                            (prometheus/dec! :metabase-email/unknown-metric)))))
  (testing "dec is recorded for known metrics"
    (mt/with-prometheus-system! [_ system]
      (prometheus/dec! :metabase-search/queue-size)
      (is (approx= -1 (mt/metric-value system :metabase-search/queue-size)))))
  (testing "dec with labels is correctly recorded"
    (mt/with-prometheus-system! [_ system]
      (prometheus/dec! :metabase-search/engine-active {:engine :default} 1)
      (is (approx= -1 (mt/metric-value system :metabase-search/engine-active {:engine :default}))))))

(deftest ^:synchronized background-refresh-collector-test
  (let [in-flight (atom #{})
        ran       (atom 0)
        submitted (atom [])
        collector (prometheus/background-refresh-collector ::test-refresh 17 #(swap! ran inc))]
    (with-redefs [prometheus/refreshes-in-flight in-flight]
      (is (= 17 (:min-interval-s collector)) "the scheduler throttles on this key")
      (mt/with-dynamic-fn-redefs [prometheus/submit-background-refresh! #(swap! submitted conj %)]
        ((:f collector))
        ((:f collector))
        (is (zero? @ran) "the scrape path never runs the measurement itself")
        (is (= 1 (count @submitted)) "overlapping scrapes share one refresh")
        ((first @submitted)))
      (is (= 1 @ran))
      (is (empty? @in-flight) "the claim is released, so a later scrape refreshes again")
      (testing "a refresh that cannot be scheduled releases its claim rather than wedging the collector"
        (doseq [thrown [(ex-info "no threads" {})
                        ;; a thread pool at its limit fails with an Error, which is not an Exception
                        (Error. "unable to create native thread")]]
          (mt/with-dynamic-fn-redefs [prometheus/submit-background-refresh! (fn [_] (throw thrown))]
            ((:f collector)))
          (is (empty? @in-flight) (str "claim released after " (class thrown))))))))

(deftest ^:synchronized remove-series!-test
  (testing "one label combination stops being exported and its siblings carry on"
    (mt/with-prometheus-system! [port system]
      ;; Reading /metrics runs every registered pull collector, and the search ones publish this same
      ;; gauge, so these two label values are ones nothing else writes.
      (let [kept     "remove-series-test-kept"
            dropped  "remove-series-test-dropped"
            exported (fn []
                       (filter #(and (str/starts-with? % "metabase_search_index_coverage_ratio")
                                     (or (str/includes? % kept) (str/includes? % dropped)))
                               (metric-lines port)))]
        (prometheus/set! :metabase-search/index-coverage-ratio {:index kept} 0.9)
        (prometheus/set! :metabase-search/index-coverage-ratio {:index dropped} 0.5)
        (is (= 2 (count (exported))))
        (prometheus/remove-series! :metabase-search/index-coverage-ratio {:index dropped})
        (let [after (exported)]
          (testing "the removed series is gone from the exposition, not merely zeroed"
            (is (= 1 (count after)))
            (is (str/includes? (first after) kept))))
        (testing "and the surviving series keeps its value"
          (is (approx= 0.9 (mt/metric-value system :metabase-search/index-coverage-ratio
                                            {:index kept})))))))
  (testing "a metric declared without labels is refused"
    ;; Collector.remove recreates the no-labels child at 0, so such a series cannot stop being exported.
    (mt/with-prometheus-system! [_ _system]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"declared without labels"
                            (prometheus/remove-series! :metabase-search/queue-size nil)))))
  (testing "a label value that is not a string is removed, as the write path accepts it"
    (mt/with-prometheus-system! [port _]
      (let [exported #(filter (fn [l] (str/starts-with? l "metabase_search_engine_active")) (metric-lines port))]
        (prometheus/set! :metabase-search/engine-active {:engine 7} 1)
        (is (= 1 (count (exported))))
        (prometheus/remove-series! :metabase-search/engine-active {:engine 7})
        (is (empty? (exported))))))
  (testing "labels that do not name the declared set are refused"
    (mt/with-prometheus-system! [_ _system]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"do not match the metric's declared"
                            (prometheus/remove-series! :metabase-search/index-coverage-ratio nil)))))
  (testing "an unregistered metric is named, by both entry points"
    (mt/with-prometheus-system! [_ _system]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"No such metric"
                            (prometheus/remove-series! :metabase-search/not-a-metric {:index "x"})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"No such metric"
                            (prometheus/clear! :metabase-search/not-a-metric))))))

(deftest pull-collector-test
  (testing "a pull collector implementation runs at scrape time and can update one or more declared metrics"
    (mt/with-prometheus-system! [_ system]
      (let [refresher (registry/get (:registry system)
                                    {:name "metabase_application_pull" :namespace "metabase"} nil)]
        (try
          ;; the function makes whatever metric updates it wants -- here it sets the (declared)
          ;; :metabase-search/appdb-index-size gauge
          (defmethod prometheus/pull-collector ::test [_]
            {:min-interval-s 0
             :f (fn []
                  (prometheus/set! :metabase-search/appdb-index-size 7))})
          (.collect ^Collector refresher)   ; runs the registered functions
          (is (approx= 7 (mt/metric-value system :metabase-search/appdb-index-size)))
          (finally
            (remove-method prometheus/pull-collector ::test)
            (swap! @#'prometheus/pull-collector-next-runs dissoc ::test)))))))

(deftest pull-collector-throttle-test
  (testing "a pull collector runs again only once its :min-interval-s has passed"
    (mt/with-prometheus-system! [_ system]
      (let [refresher (registry/get (:registry system)
                                    {:name "metabase_application_pull" :namespace "metabase"} nil)
            calls     (atom 0)]
        (try
          (defmethod prometheus/pull-collector ::throttled [_]
            {:min-interval-s 3600
             :f              #(swap! calls inc)})
          (.collect ^Collector refresher)
          (.collect ^Collector refresher)
          (testing "inside the interval, the second scrape skips it"
            (is (= 1 @calls)))
          (swap! @#'prometheus/pull-collector-next-runs assoc ::throttled (u/deadline-in 0))
          (.collect ^Collector refresher)
          (testing "once the interval has passed, it runs again"
            (is (= 2 @calls)))
          (finally
            (remove-method prometheus/pull-collector ::throttled)
            (swap! @#'prometheus/pull-collector-next-runs dissoc ::throttled)))))))

(deftest search-engine-metrics-test
  (let [metrics       (#'prometheus/initial-labelled-metric-values)
        engine->value (fn [metric] (u/index-by (comp :engine :labels) :value (filter (comp #{metric} :metric) metrics)))
        engines       (fn [metric] (keys (engine->value metric)))
        value         (fn [metric engine] (get (engine->value metric) (name engine)))
        sum           (fn [metric] (reduce + 0 (vals (engine->value metric))))]
    (testing "A consistent set of engines is enumerated"
      (is (= (engines :metabase-search/engine-active)
             (engines :metabase-search/engine-default))))
    (testing "The values are boolean"
      (is (set/superset? #{0 1} (set (vals (engine->value :metabase-search/engine-active)))))
      (is (set/superset? #{0 1} (set (vals (engine->value :metabase-search/engine-default))))))
    (testing "The default engine is active"
      (is (= 1 (value :metabase-search/engine-active (search.engine/default-engine)))))
    (testing "In-place can always serve, so it is always active"
      (is (= 1 (value :metabase-search/engine-active :in-place))))
    (testing "Beyond in-place, engines are active iff their index is maintained"
      (is (= (inc (count (remove #{:search.engine/in-place} (search.engine/active-engines))))
             (sum :metabase-search/engine-active))))
    (testing "There is only one default"
      (is (= 1 (sum :metabase-search/engine-default))))))

(deftest embedding-response-metrics-test
  (testing "Embedding metrics are correctly tracked"
    (mt/with-prometheus-system! [_ system]
      ;; Initialize metrics to 0
      (prometheus/inc! :metabase-sdk/response {:status "200"} 0)
      (prometheus/inc! :metabase-sdk/response {:status "404"} 0)
      (prometheus/inc! :metabase-embedding-iframe/response {:status "200"} 0)
      (prometheus/inc! :metabase-embedding-iframe/response {:status "404"} 0)
      (prometheus/inc! :metabase-embedding-iframe-full-app/response {:status "200"} 0)
      (prometheus/inc! :metabase-embedding-iframe-static/response {:status "200"} 0)
      (prometheus/inc! :metabase-embedding-public/response {:status "200"} 0)
      (prometheus/inc! :metabase-embedding-simple/response {:status "200"} 0)
      ;; Track SDK responses
      (prometheus/inc! :metabase-sdk/response {:status "200"})
      (prometheus/inc! :metabase-sdk/response {:status "404"})
      ;; Track iframe responses
      (prometheus/inc! :metabase-embedding-iframe/response {:status "200"})
      (prometheus/inc! :metabase-embedding-iframe/response {:status "404"})
      ;; Track new embedding responses
      (prometheus/inc! :metabase-embedding-iframe-full-app/response {:status "200"})
      (prometheus/inc! :metabase-embedding-iframe-static/response {:status "200"})
      (prometheus/inc! :metabase-embedding-public/response {:status "200"})
      (prometheus/inc! :metabase-embedding-simple/response {:status "200"})
      (testing "SDK response metrics are recorded correctly"
        (is (approx= 1 (mt/metric-value system :metabase-sdk/response {:status "200"})))
        (is (approx= 1 (mt/metric-value system :metabase-sdk/response {:status "404"}))))
      (testing "iframe response metrics are recorded correctly"
        (is (approx= 1 (mt/metric-value system :metabase-embedding-iframe/response {:status "200"})))
        (is (approx= 1 (mt/metric-value system :metabase-embedding-iframe/response {:status "404"}))))
      (testing "new embedding response metrics are recorded correctly"
        (is (approx= 1 (mt/metric-value system :metabase-embedding-iframe-full-app/response {:status "200"})))
        (is (approx= 1 (mt/metric-value system :metabase-embedding-iframe-static/response {:status "200"})))
        (is (approx= 1 (mt/metric-value system :metabase-embedding-public/response {:status "200"})))
        (is (approx= 1 (mt/metric-value system :metabase-embedding-simple/response {:status "200"})))))))
