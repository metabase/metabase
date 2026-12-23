(ns metabase.search.core-metrics-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.search.appdb.core :as appdb]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.metrics :as search.metrics]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.spec :as search.spec]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- with-completion-index
  ([f]
   (with-completion-index :completion-test f))
  ([table f]
   (binding [search.spec/*testing-only-index-version-hash* (str (random-uuid))]
     (let [{:keys [coordinate table] :as rebuild} (search.index/rebuild-context table)]
       (mt/with-temp [:model/SearchIndexMetadata _ {:engine     (:engine coordinate)
                                                    :index_name (name table)
                                                    :lang_code  (:lang-code coordinate)
                                                    :status     :active
                                                    :version    (:version coordinate)}]
         (f rebuild))))))

(defn- coordinate->labels [{:keys [lang-code version]}]
  {:engine "appdb", :locale lang-code, :version version})

(defn- do-with-samples!
  "Call `thunk` with the appdb engine active and the gauges kept in the atom `samples`, by metric and labels."
  [samples thunk]
  (mt/with-dynamic-fn-redefs [analytics/clear! (fn [metric] (swap! samples dissoc metric))
                              analytics/set-gauge! (fn [metric labels value]
                                                     (swap! samples assoc-in [metric labels] value))
                              search.engine/active-engines (constantly [:search.engine/appdb])]
    (thunk)))

(deftest completion-is-shared-and-survives-collector-restart-test
  (with-completion-index
    (fn [{:keys [coordinate] :as rebuild}]
      (is (nil? (search.db/active-index-completion coordinate)))
      (is (true? (search.index/complete-rebuild! rebuild)))
      (let [completed (search.db/active-index-completion coordinate)
            labels    (coordinate->labels coordinate)
            samples   (atom {})]
        (is (some? completed))
        (dotimes [_ 2]
          (do-with-samples! samples #'search.metrics/collect-freshness!)
          (is (= {:metabase-search/last-successful-reindex-timestamp-seconds
                  {labels (/ (.toEpochMilli ^java.time.Instant completed) 1000.0)}
                  :metabase-search/appdb-freshness-lookup-success
                  {labels 1}}
                 @samples)
              "collection never invents a newer success"))))))

(deftest unknown-completion-clears-old-labels-test
  (with-completion-index
    (fn [{:keys [coordinate]}]
      (let [labels  (coordinate->labels coordinate)
            samples (atom {:metabase-search/last-successful-reindex-timestamp-seconds
                           {{:engine "appdb", :locale "fr", :version "previous"} 123}
                           :metabase-search/appdb-freshness-lookup-success
                           {{:engine "appdb", :locale "fr", :version "previous"} 1}})]
        (do-with-samples! samples #'search.metrics/collect-freshness!)
        (is (= {:metabase-search/appdb-freshness-lookup-success {labels 1}} @samples))))))

(deftest inactive-engine-clears-registered-gauges-test
  (with-completion-index
    (fn [rebuild]
      (search.index/complete-rebuild! rebuild)
      (let [labels  (coordinate->labels (:coordinate rebuild))
            engines (atom [:search.engine/appdb])
            metrics [:metabase-search/last-successful-reindex-timestamp-seconds
                     :metabase-search/appdb-freshness-lookup-success]]
        (mt/with-prometheus-system! [_ system]
          (mt/with-dynamic-fn-redefs [search.engine/active-engines (fn [] @engines)]
            (let [values (fn []
                           (#'search.metrics/collect-freshness!)
                           (map #(mt/metric-value system % labels) metrics))]
              (is (every? pos? (values)))
              (reset! engines [:search.engine/semantic])
              (is (not-any? pos? (values)) "an inactive engine leaves no samples"))))))))

(defn- do-with-mysql-time-zone
  "Call `thunk` with the session time zone of `conn` set to `time-zone` on MySQL and MariaDB."
  [^Connection conn time-zone thunk]
  (if (= :mysql (mdb/db-type))
    (with-open [statement (.createStatement conn)]
      (.execute statement "SET @original_time_zone = @@session.time_zone")
      (try
        (.execute statement (format "SET time_zone = '%s'" time-zone))
        (thunk)
        (finally
          (.execute statement "SET time_zone = @original_time_zone"))))
    (thunk)))

(deftest completion-time-is-read-as-utc-test
  (with-completion-index
    (fn [{:keys [coordinate] :as rebuild}]
      (t2/with-connection [conn]
        (do-with-mysql-time-zone
         conn "+05:00"
         (fn []
           (search.db/record-active-completion! conn rebuild)
           (is (< (abs (t/time-between (search.db/active-index-completion coordinate) (t/instant) :seconds)) 60))))))))

(deftest wrong-destination-cannot-complete-test
  (with-completion-index
    (fn [{:keys [coordinate] :as rebuild}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no longer active"
                            (search.index/complete-rebuild! (assoc rebuild :table :another-table))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no longer active"
                            (search.index/invalidate-completion! (assoc rebuild :table :another-table))))
      (is (nil? (search.db/active-index-completion coordinate))))))

(deftest completion-rolls-back-with-transaction-test
  (with-completion-index
    (fn [{:keys [coordinate] :as rebuild}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"rollback"
                            (t2/with-transaction [conn]
                              (is (= 1 (search.db/record-active-completion! conn rebuild)))
                              (throw (ex-info "rollback" {})))))
      (is (nil? (search.db/active-index-completion coordinate))))))

(deftest empty-rebuild-still-reports-test
  (search.tu/with-temp-index-table
    (is (= {} (search.index/index-docs! :search/updating [])))))

(deftest failed-in-place-population-invalidates-and-retries-on-init-test
  (let [table (keyword (str "completion_test_" (random-uuid)))]
    ;; H2 DDL implicitly commits, so keep it outside with-temp's rollback-only transaction.
    (t2/query {:create-table table, :with-columns [[:id :integer]]})
    (try
      (with-completion-index table
        (fn [{:keys [coordinate] :as rebuild}]
          (t2/insert! table {:id 1})
          (search.index/complete-rebuild! rebuild)
          (let [attempts (atom 0)]
            (mt/with-dynamic-fn-redefs [search.index/active-table (constantly table)
                                        search.index/delete-obsolete-tables! (constantly nil)
                                        search.index/ensure-ready! (constantly false)
                                        search.index/when-index-created (constantly (t/offset-date-time))
                                        appdb/populate-index! (fn [& _]
                                                                (when (= 1 (swap! attempts inc))
                                                                  (t2/insert! table {:id 2})
                                                                  (throw (ex-info "population failed" {})))
                                                                (t2/insert! table {:id 3})
                                                                {})]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"population failed"
                                    (search.engine/reindex! :search.engine/appdb {:in-place? true})))
              (is (nil? (search.db/active-index-completion coordinate)))
              (is (= #{2} (t2/select-fn-set :id table)))
              (is (= {} (search.engine/init! :search.engine/appdb {})))
              (is (= #{3} (t2/select-fn-set :id table)) "recovery deletes the stale row before completing")
              (is (some? (search.db/active-index-completion coordinate)))
              (is (nil? (search.engine/init! :search.engine/appdb {})) "completed reuse does not populate again")
              (is (= 2 @attempts))))))
      (finally
        (t2/query {:drop-table [table]})))))

(deftest completion-read-failure-removes-stale-metric-test
  (with-completion-index
    (fn [{:keys [coordinate]}]
      (let [labels  (coordinate->labels coordinate)
            samples (atom {:metabase-search/last-successful-reindex-timestamp-seconds {labels 123}
                           :metabase-search/appdb-freshness-lookup-success {labels 1}})]
        (mt/with-dynamic-fn-redefs [search.db/active-index-completion (fn [_]
                                                                        (throw (ex-info "database unavailable" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"database unavailable"
                                (do-with-samples! samples #'search.metrics/collect-freshness!)))
          (is (= {:metabase-search/appdb-freshness-lookup-success {labels 0}} @samples)))))))

(deftest engine-resolution-failure-removes-stale-metric-test
  (let [labels  {:engine "appdb", :locale "en", :version "old"}
        samples (atom {:metabase-search/last-successful-reindex-timestamp-seconds {labels 123}
                       :metabase-search/appdb-freshness-lookup-success {labels 1}})]
    (mt/with-dynamic-fn-redefs [analytics/clear! (fn [metric] (swap! samples dissoc metric))
                                search.engine/active-engines (fn [] (throw (ex-info "settings unavailable" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"settings unavailable" (#'search.metrics/collect-freshness!)))
      (is (= {} @samples)))))
