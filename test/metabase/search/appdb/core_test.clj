(ns metabase.search.appdb.core-test
  (:require
   [clojure.test :refer :all]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.events.audit-log]
   [metabase.events.core :as events]
   [metabase.global-system.mutable-component :as mc]
   [metabase.lib.core :as lib]
   [metabase.queries.models.card :as card]
   [metabase.search.appdb.core]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.core :as search]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.permissions :as search.permissions]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.test-util :as tracing.tu]
   [toucan2.connection :as t2.conn]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment metabase.audit-app.events.audit-log/keep-me)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- search-catching!
  "Search the appdb index with the tracking state `tracked`. Returns the results, or the exception that the search
  throws."
  [tracked]
  (mc/reset! (search.index/indexes-handle) tracked)
  (try
    (vec (search.tu/search-results "orders" {:search-engine "appdb"}))
    (catch Exception e
      e)))

(defn- search-with-tracking!
  "[[search-catching!]], where a sync of the tracking state finds `synced`."
  [tracked synced]
  (mt/with-dynamic-fn-redefs [search.index/sync-tracking-atoms! (fn [] (mc/reset! (search.index/indexes-handle) synced))]
    (search-catching! tracked)))

(deftest results-sync-the-tracking-state-test
  (search.tu/with-temp-index-table
    (let [table (search.index/active-table)
          gone  :search_index__gone]
      (testing "an index that a sync finds serves the query"
        (is (vector? (search-with-tracking! {:active nil} {:active table}))))
      (testing "when the tracked table is gone, the index that a sync finds serves the query"
        (is (vector? (search-with-tracking! {:active gone} {:active table}))))
      (testing "with no index after a sync, the search says that the index is not found"
        (let [e (search-with-tracking! {:active nil} {})]
          (is (search/index-not-found? e))
          (is (nil? (ex-cause e)))))
      (testing "when the tracked table is gone and a sync finds no index, the query failure is the cause"
        (let [e (search-with-tracking! {:active gone} {})]
          (is (search/index-not-found? e))
          (is (some? (ex-cause e)))))
      (testing "when the tracked table exists, a failed query is rethrown unchanged, even if a sync finds no index"
        (mt/with-dynamic-fn-redefs [search.db/scored-search-rows (fn [& _] (throw (ex-info "Boom" {})))]
          (let [e (search-with-tracking! {:active table} {})]
            (is (= "Boom" (ex-message e)))
            (is (not (search/index-not-found? e))))))
      (testing "when the sync after a failed query fails too, the query error is thrown, with the sync error suppressed"
        (mt/with-dynamic-fn-redefs [search.db/scored-search-rows       (fn [& _] (throw (ex-info "Boom" {})))
                                    search.index/sync-tracking-atoms! (fn [] (throw (ex-info "Sync failed" {})))]
          (let [^Throwable e (search-catching! {:active table})]
            (is (= "Boom" (ex-message e)))
            (is (= ["Sync failed"] (map ex-message (.getSuppressed e))))))))))

(deftest stale-index-recovery-inside-transaction-test
  (when (= :postgres (mdb/db-type))
    (search.tu/with-temp-index-table
      (let [table (search.index/active-table)]
        (t2/with-transaction [_conn]
          (is (vector? (search-with-tracking! {:active :search_index__gone} {:active table})))
          (is (= [{:ok 1}] (t2/query {:select [[[:inline 1] :ok]]}))))))))

(deftest ^:parallel keyword-queries-run-as-separate-searches-test
  (testing "appdb keeps Metabot's keyword queries apart, so each is searched, scored and prefixed on its own"
    (is (= ["orders" "monthly revenue"]
           (search.engine/disjunction :search.engine/appdb ["orders" "monthly revenue"]))))
  (testing "appdb has no disjunction of its own, whatever the app DB"
    (is (= (get-method search.engine/disjunction :default)
           (get-method search.engine/disjunction :search.engine/appdb)))))

(deftest locale-change-reindexes-after-commit-test
  (when (contains? #{:mysql :postgres} (mdb/db-type))
    (let [reindex-connectable (promise)]
      (with-redefs [search.engine/reindex! (fn [& _] (deliver reindex-connectable t2.conn/*current-connectable*))]
        (t2/with-transaction [_conn]
          (events/publish-event! :event/setting-update {:details {:key :site-locale}})
          (is (not (realized? reindex-connectable))))
        (is (nil? (deref reindex-connectable 5000 ::timed-out)))))))

(deftest locale-change-rebuilds-the-index-in-the-new-language-test
  (when (= :postgres (mdb/db-type))
    (search.tu/with-temp-index-table
      (mt/with-temp [:model/Card _ {:name "Häuser"}]
        (search.engine/reindex! :search.engine/appdb {:in-place? true})
        (let [english-index (search.index/active-table)]
          (is (empty? (search.index/search "haus")))
          (mt/with-temporary-setting-values [site-locale "de"]
            (is (not= english-index (search.index/active-table)))
            (is (= [["card" "Häuser"]] (search.index/search "haus")))))))))

(defn- timing-search-context []
  (search.impl/search-context {:current-user-id             (mt/user->id :crowberto)
                               :is-superuser?               true
                               :is-impersonated-user?       false
                               :is-sandboxed-user?          false
                               :is-routed-user?             false
                               :models                     #{"card"}
                               :search-string              "ibis"
                               :search-engine              "appdb"
                               :calculate-available-models? true
                               :limit                      2}))

(deftest indexed-keyword-table-permission-probe-test
  (let [ctx    (assoc (timing-search-context) :is-superuser? false :is-data-analyst? false)
        column [:cast :search_index.model_id :integer]
        probe? (fn [ctx]
                 (boolean (some #{[:= :mt.id column]}
                                (tree-seq coll? seq (search.permissions/permitted-tables-clause ctx column)))))]
    (is (= (= :postgres (mdb/db-type)) (probe? ctx)))
    (is (false? (probe? (assoc ctx :search-string nil))))
    (is (false? (probe? (assoc ctx :search-engine :search.engine/in-place))))
    (is (false? (probe? (assoc ctx :is-superuser? true))))))

(deftest search-stage-timings-test
  (search.tu/with-temp-index-table
    (mt/with-model-cleanup [:model/Card]
      (mt/with-current-user (mt/user->id :crowberto)
        (card/create-cards! (for [bird-name ["ibis one" "ibis two" "ibis three" "ibis four"]]
                              {:name                   bird-name
                               :creator_id             (mt/user->id :crowberto)
                               :database_id            (mt/id)
                               :display                :table
                               :visualization_settings {}
                               :dataset_query          (lib/native-query (mt/metadata-provider) "SELECT 1")}))
        (let [observed (atom [])]
          (tracing.tu/with-span-exporter [exporter]
            (mt/with-dynamic-fn-redefs [analytics/observe! (fn [& args] (swap! observed conj (vec args)))
                                        tracing/group-enabled? (fn [group] (= group :search))]
              (is (= 2 (count (:data (search.impl/search (timing-search-context))))))
              (is (= #{"query" "rank" "page" "model-set" "request"}
                     (into #{} (comp (filter #(= :metabase-search/stage-duration-ms (first %)))
                                     (map #(get-in % [1 :stage])))
                           @observed)))
              (is (= {"query" 4, "rank" 4, "page" 2, "request" 2}
                     (into {} (comp (filter #(= :metabase-search/stage-rows (first %)))
                                    (map (fn [[_ labels rows]] [(:stage labels) rows])))
                           @observed)))
              (is (every? #(= "success" (get-in % [1 :outcome]))
                          (filter #(= :metabase-search/stage-duration-ms (first %)) @observed)))
              (is (=? {"search.query" {:search.engine "appdb", :search.row_count 4}
                       "search.rank" {:search.row_count 4}
                       "search.page" {:search.row_count 2}}
                      (into {} (map (fn [{:keys [name attrs]}] [name (update-keys attrs keyword)]))
                            (tracing.tu/finished-spans exporter)))))))))))

(deftest failed-query-timing-test
  (search.tu/with-temp-index-table
    (mt/with-current-user (mt/user->id :crowberto)
      (let [observed (atom [])
            failure  (ex-info "query failed" {})]
        (mt/with-dynamic-fn-redefs [analytics/observe! (fn [& args] (swap! observed conj (vec args)))
                                    search.db/scored-search-rows (fn [& _] (throw failure))]
          (is (identical? failure (try (search.impl/search (timing-search-context))
                                       (catch Exception e e))))
          (is (=? [[:metabase-search/stage-duration-ms {:stage "query", :outcome "error"} #(<= 0 %)]
                   [:metabase-search/stage-duration-ms {:stage "rank", :outcome "error"} #(<= 0 %)]
                   [:metabase-search/stage-duration-ms {:stage "request", :outcome "error"} #(<= 0 %)]]
                  @observed)))))))
