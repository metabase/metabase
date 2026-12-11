(ns metabase.search.appdb.core-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.events.audit-log]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.global-system.mutable-component :as mc]
   [metabase.lib.core :as lib]
   [metabase.queries.models.card :as card]
   [metabase.search.appdb.core]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.core :as search]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.permissions :as search.permissions]
   [metabase.search.test-util :as search.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.test-util :as tracing.tu]
   [toucan2.connection :as t2.conn]
   [toucan2.core :as t2])
  (:import
   (java.sql SQLException)))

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
      (let [table (search.index/active-table)
            gone  :search_index__gone]
        (testing "a search that queries a gone index recovers, and the transaction goes on"
          (t2/with-transaction [_conn]
            (is (vector? (search-with-tracking! {:active gone} {:active table})))
            (is (= [{:ok 1}] (t2/query {:select [[[:inline 1] :ok]]})))))
        (testing "any caller of do-with-active-table recovers from a gone index, and the transaction goes on"
          (t2/with-transaction [_conn]
            (mc/reset! (search.index/indexes-handle) {:active gone})
            (mt/with-dynamic-fn-redefs [search.index/sync-tracking-atoms!
                                        (fn [] (mc/reset! (search.index/indexes-handle) {:active table}))]
              (is (= {:count [{:n 0}], :ok [{:ok 1}]}
                     {:count (search.index/do-with-active-table
                              #(t2/query {:select [[[:count :*] :n]], :from [%], :where [:= :model "no-such-model"]}))
                      :ok    (t2/query {:select [[[:inline 1] :ok]]})})))))))))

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

(deftest locale-change-in-a-worktree-reindexes-the-default-worktree-test
  (when (and config/ee-available? (contains? #{:mysql :postgres} (mdb/db-type)))
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "locale-change-test-branch"}]
      (let [reindexed-in-a-worktree? (promise)]
        (with-redefs [search.engine/reindex! (fn [& _]
                                               (deliver reindexed-in-a-worktree? (mdb/non-default-worktree?)))]
          ;; synchronous, since the transaction of `mt/with-temp` rolls back, which drops an after-commit reindex
          (binding [search.ingestion/*force-sync* true]
            (mdb/with-worktree-scope worktree-id
              (events/publish-event! :event/setting-update {:details {:key :site-locale}})))
          (is (false? (deref reindexed-in-a-worktree? 5000 ::timed-out))))))))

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
                               :limit-int                  2}))

(deftest indexed-keyword-table-permission-grant-sets-test
  (let [ctx        (assoc (timing-search-context) :is-superuser? false :models #{"table"})
        column     [:cast :search_index.model_id :integer]
        grant-set? (fn [ctx]
                     (let [clause (search.permissions/permitted-tables-clause ctx column)]
                       (boolean (some #(and (vector? %)
                                            (= [:in :mt.id] (take 2 %))
                                            (= [:dp.table_id] (:select (nth % 2 nil))))
                                      (tree-seq coll? seq clause)))))]
    (testing "PostgreSQL indexed keyword search uses grant sets"
      (is (= (= :postgres (mdb/db-type)) (grant-set? ctx))))
    (testing "other paths keep their existing permission clauses"
      (is (false? (grant-set? (assoc ctx :search-string nil))))
      (is (false? (grant-set? (assoc ctx :search-engine :search.engine/in-place))))
      (is (false? (grant-set? (assoc ctx :is-superuser? true)))))))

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
        (tracing.tu/with-span-exporter [exporter]
          (mt/with-dynamic-fn-redefs [tracing/group-enabled? #(= % :search)]
            (is (= 2 (count (:data (search.impl/search (timing-search-context))))))
            (is (=? {"search.query" {:search.engine "appdb", :search.row_count 4, :search.outcome "success"}
                     "search.rank" {:search.row_count 4, :search.outcome "success"}
                     "search.page" {:search.row_count 2, :search.outcome "success"}}
                    (into {} (map (fn [{:keys [name attrs]}] [name (update-keys attrs keyword)]))
                          (tracing.tu/finished-spans exporter))))))))))

(deftest failed-query-timing-test
  (search.tu/with-temp-index-table
    (mt/with-current-user (mt/user->id :crowberto)
      (let [failure (ex-info "query failed" {})]
        (tracing.tu/with-span-exporter [exporter]
          (mt/with-dynamic-fn-redefs [tracing/group-enabled? #(= % :search)
                                      search.db/scored-search-rows (fn [& _] (throw failure))]
            (is (identical? failure (try (search.impl/search (timing-search-context))
                                         (catch Exception e e))))
            (is (= {"search.query" "error", "search.rank" "error", "search.execute" "error"}
                   (into {} (keep (fn [{:keys [name attrs]}]
                                    (when-let [outcome (get attrs "search.outcome")]
                                      [name outcome])))
                         (tracing.tu/finished-spans exporter))))))))))

(deftest rebuilds-in-a-worktree-index-main-rows-test
  (when config/ee-available?
    (search.tu/with-temp-index-table
      (let [term "Worktree rebuild test card"]
        (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id}  {:branch "rebuild-test-branch"}
                       :model/Card               {main-card-id :id} {:name term}]
          (let [indexed-cards (fn []
                                (mdb/with-default-worktree-scope
                                  (t2/select-fn-set :model_id (search.index/active-table)
                                                    :model "card"
                                                    :name  term)))]
            (mdb/with-worktree-scope worktree-id
              (mt/with-temp [:model/Card _ {:name term}]
                (testing "a reindex started in a worktree indexes the rows of the default worktree"
                  @(search/reindex!)
                  (is (= #{(str main-card-id)} (indexed-cards))))
                (testing "a forced reset started in a worktree indexes the rows of the default worktree"
                  (search/init-index! {:force-reset? true})
                  (is (= #{(str main-card-id)} (indexed-cards))))))))))))

(deftest except-writes-skips-a-batch-it-cannot-write-test
  (search.tu/with-temp-index-table
    (let [table     (search.index/active-table)
          upsert!   specialization/batch-upsert!
          documents (for [id [1 2]]
                      (#'search.ingestion/->document {:model "card", :id id, :name (str "Card " id)}))
          deadlock  (SQLException. "Deadlock" "40001" (if (= :mysql (mdb/db-type)) 1213 40001))
          index!    (fn [policy error]
                      (t2/delete! table)
                      ;; The specialization is a multimethod, which with-dynamic-fn-redefs cannot proxy.
                      (with-redefs [search.index/insert-batch-size 1
                                    specialization/batch-upsert!   (fn [conn t entries]
                                                                     (if (some #(= "1" (str (:model_id %))) entries)
                                                                       (throw error)
                                                                       (upsert! conn t entries)))]
                        (try
                          (binding [search.ingestion/*fail-on-error* policy]
                            (search.index/index-docs! :search/reindexing
                                                      documents
                                                      (search.index/rebuild-context table)))
                          (t2/select-fn-set :model_id table)
                          (catch Exception e
                            (ex-message e)))))]
      (testing "a batch that can never be written is skipped, and later batches are written"
        (is (= #{"2"} (index! :except-writes (ex-info "MySQL rejected max_allowed_packet" {})))))
      (testing "a deadlock or lock timeout still aborts, since it can roll back the caller's transaction"
        (is (= "Deadlock" (index! :except-writes deadlock))))
      (testing "a strict rebuild aborts on any failed write"
        (is (= "MySQL rejected max_allowed_packet" (index! true (ex-info "MySQL rejected max_allowed_packet" {}))))))))
