(ns metabase-enterprise.advanced-config.api.logs-test
  "Tests for /api/ee/logs endpoints"
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.advanced-config.api.logs :as ee.api.logs]
   [metabase-enterprise.advanced-config.db :as advanced-config.db]
   [metabase.global-system.mutable-component :as mc]
   [metabase.query-processor.util :as qp.util]
   [metabase.test :as mt]
   [next.jdbc :as jdbc])
  (:import
   (java.sql Connection PreparedStatement)
   (java.util.concurrent CountDownLatch Semaphore TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private now #t "2023-02-28T10:10:10.101010Z")

(def ^:private query-execution-defaults
  {:hash         (qp.util/query-hash {})
   :result_rows  0
   :running_time 0
   :native       true
   :started_at   now
   :context      :ad-hoc})

(deftest fetch-logs-test
  (testing "GET /api/ee/logs/query_execution/:yyyy-mm"
    (let [test-user :crowberto
          user-id   (mt/user->id test-user)]
      (mt/with-empty-h2-app-db!
        (mt/with-temp [:model/QueryExecution qe-before (assoc query-execution-defaults
                                                              :executor_id user-id
                                                              :started_at  #t "2023-01-31T23:59:59.999999Z")
                       :model/QueryExecution qe-start  (assoc query-execution-defaults
                                                              :executor_id user-id
                                                              :started_at  #t "2023-02-01T00:00:00Z")
                       :model/QueryExecution qe-mid    (assoc query-execution-defaults
                                                              :executor_id user-id
                                                              :started_at  (t/minus now (t/days 2)))
                       :model/QueryExecution qe-last   (assoc query-execution-defaults
                                                              :executor_id user-id
                                                              :started_at  #t "2023-02-28T23:59:59.999999Z")
                       :model/QueryExecution qe-next   (assoc query-execution-defaults
                                                              :executor_id user-id
                                                              :started_at  #t "2023-03-01T00:00:00Z")]
          (mt/with-premium-features #{:audit-app}
            (testing "returns a streaming reducible (not a realized collection) of rows in [start, end), newest first"
              (let [reducible (ee.api.logs/query-execution-logs 2023 2)
                    all-ids   (set (map :id [qe-before qe-start qe-mid qe-last qe-next]))]
                (is (instance? clojure.lang.IReduceInit reducible))
                (is (not (sequential? reducible)))
                (is (= (mapv #(select-keys % [:started_at :id]) [qe-last qe-mid qe-start])
                       (into []
                             (comp (filter #(= user-id (:executor_id %)))
                                   (filter #(all-ids (:id %)))
                                   (map #(select-keys % [:started_at :id])))
                             reducible)))
                (testing "supports early termination via `reduced`"
                  (is (= [(:id qe-last) (:id qe-mid)]
                         (reduce (fn [acc row]
                                   (let [acc' (conj acc (:id row))]
                                     (if (= (count acc') 2) (reduced acc') acc')))
                                 []
                                 reducible))))))))))
    (testing "returns JSON rows across December->January year rollover"
      (mt/with-premium-features #{:audit-app}
        (mt/with-temp [:model/QueryExecution qe-nov   (assoc query-execution-defaults
                                                             :started_at #t "2023-11-30T23:59:59.999999Z")
                       :model/QueryExecution qe-dec-1 (assoc query-execution-defaults
                                                             :started_at #t "2023-12-01T00:00:00Z")
                       :model/QueryExecution qe-dec-2 (assoc query-execution-defaults
                                                             :started_at #t "2023-12-31T23:59:59.999999Z")
                       :model/QueryExecution qe-jan   (assoc query-execution-defaults
                                                             :started_at #t "2024-01-01T00:00:00Z")]
          (let [test-ids (set (map :id [qe-nov qe-dec-1 qe-dec-2 qe-jan]))
                rows     (filter #(test-ids (:id %))
                                 (mt/user-http-request :crowberto :get 200 "ee/logs/query_execution/2023-12"))]
            (is (= [(:id qe-dec-2) (:id qe-dec-1)]
                   (mapv :id rows)))))))
    (testing "parameter validation"
      (mt/with-premium-features #{:audit-app}
        (doseq [bad-month ["2023-00" "2023-13" "0000-01"]]
          (testing bad-month
            (is (= "Must be a string like 2020-04 or 2222-11."
                   (mt/user-http-request :crowberto :get 400 (str "ee/logs/query_execution/" bad-month))))))))
    (testing "permission tests"
      (testing "require admins"
        (mt/with-premium-features #{:audit-app}
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 "ee/logs/query_execution/2023-02")))
          (is (= []
                 (mt/user-http-request :crowberto :get 200 "ee/logs/query_execution/2023-02")))))
      (testing "only works when `:audit-app` feature is available."
        (mt/with-premium-features #{}
          (mt/assert-has-premium-feature-error "Audit app" (mt/user-http-request :crowberto :get 402 "ee/logs/query_execution/2023-02")))))))

(deftest query-executions-between-reducible-cursor-test
  (testing "runs a range predicate on started_at inside a transaction with a positive JDBC fetch-size"
    (mt/with-temp [:model/QueryExecution _qe-1 (assoc query-execution-defaults :started_at #t "2023-02-10T00:00:00Z")
                   :model/QueryExecution _qe-2 (assoc query-execution-defaults :started_at #t "2023-02-11T00:00:00Z")]
      (let [orig-prepare (mt/original-fn #'jdbc/prepare)
            observed     (atom nil)
            stopped?     (atom false)]
        (mt/with-dynamic-fn-redefs [jdbc/prepare (fn [conn sql-params opts]
                                                   (let [^PreparedStatement ps (orig-prepare conn sql-params opts)]
                                                     (when (some-> (first sql-params) (str/includes? "query_execution"))
                                                       (reset! observed {:sql         (first sql-params)
                                                                         :auto-commit (.getAutoCommit ^Connection conn)
                                                                         :fetch-size  (.getFetchSize ps)}))
                                                     ps))]
          (reduce (fn [_ _]
                    (reset! stopped? true)
                    (reduced nil))
                  nil
                  (ee.api.logs/query-execution-logs 2023 2)))
        (is (true? @stopped?))
        (is (false? (:auto-commit @observed)))
        (is (pos? (or (:fetch-size @observed) 0)))
        (let [sql (or (:sql @observed) "")]
          (is (not (re-find #"(?i)date_part|extract" sql)))
          (is (re-find #"(?i)started_at\"?\s*>=\s*\?" sql))
          (is (re-find #"(?i)started_at\"?\s*<\s*\?" sql)))))))

(deftest export-concurrency-limit-test
  (testing "allows at most 2 concurrent exports, returns 429 for a 3rd, and releases permits on completion or error"
    (mt/with-premium-features #{:audit-app}
      (let [sem (Semaphore. 2)]
        (mc/with-bindings {@#'ee.api.logs/export-semaphore sem}
          (let [entered (CountDownLatch. 2)
                release (promise)]
            (mt/with-dynamic-fn-redefs [advanced-config.db/query-executions-between-reducible
                                        (fn [_ _]
                                          (reify clojure.lang.IReduceInit
                                            (reduce [_ _ init]
                                              (.countDown entered)
                                              (deref release 5000 nil)
                                              init)))]
              (let [f1 (future (mt/user-http-request :crowberto :get 200 "ee/logs/query_execution/2023-02"))
                    f2 (future (mt/user-http-request :crowberto :get 200 "ee/logs/query_execution/2023-02"))]
                (try
                  (is (true? (.await entered 5 TimeUnit/SECONDS)))
                  (is (re-find #"Too many concurrent"
                               (str (mt/user-http-request :crowberto :get 429 "ee/logs/query_execution/2023-02"))))
                  (finally
                    (deliver release true)))
                (is (= [] (deref f1 5000 ::timed-out)))
                (is (= [] (deref f2 5000 ::timed-out)))))
            (testing "permits are released once in-flight exports finish"
              (is (= 2 (.availablePermits sem)))
              (is (= [] (mt/user-http-request :crowberto :get 200 "ee/logs/query_execution/2023-02"))))
            (testing "permits are released when an export throws"
              (mt/with-dynamic-fn-redefs [advanced-config.db/query-executions-between-reducible
                                          (fn [_ _]
                                            (reify clojure.lang.IReduceInit
                                              (reduce [_ _ _]
                                                (throw (ex-info "boom" {})))))]
                (dotimes [_ 3]
                  (mt/user-http-request :crowberto :get 500 "ee/logs/query_execution/2023-02")))
              (is (= 2 (.availablePermits sem))))))))))
