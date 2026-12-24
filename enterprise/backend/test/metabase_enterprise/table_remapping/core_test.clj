(ns metabase-enterprise.table-remapping.core-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.metadata :as qp.metadata]
   [metabase.query-processor.middleware.cache :as cache]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.core :as search]
   [metabase.search.engine :as search.engine]
   [metabase.search.test-util :as search.tu]
   [metabase.table-remapping.core :as table-remapping]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- do-with-venues-remapped-to-categories!
  "Calls `f` with the id of a worktree in which CATEGORIES is the copy of VENUES."
  [f]
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (mt/with-temp [:model/TableRemapping _ {:table_id  (mt/id :venues)
                                              :to_schema "PUBLIC"
                                              :to_table  "CATEGORIES"}]
        (f worktree-id)))))

(defn- native-query [sql]
  (lib/native-query (mt/metadata-provider) sql))

(defn- count-query []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/aggregate (lib/count)))))

(deftest queries-read-copies-in-worktree-test
  (mt/test-driver :h2
    (do-with-venues-remapped-to-categories!
     (fn [_worktree-id]
       (testing "native and MBQL queries read the copy"
         (is (= [[75]] (mt/rows (qp/process-query (native-query "SELECT count(*) FROM venues")))))
         (is (= [[75]] (mt/rows (qp/process-query (count-query))))))
       (testing "tables without a copy are read as they are"
         (is (= [[15]] (mt/rows (qp/process-query (native-query "SELECT count(*) FROM users"))))))
       (testing "results show the SQL as written"
         (is (str/includes? (get-in (mt/with-test-user :crowberto (qp/process-query (count-query)))
                                    [:data :native_form :query])
                            "VENUES")))
       (testing "result metadata describes the copy"
         (is (= ["ID" "NAME"] (map :name (qp.metadata/result-metadata (native-query "SELECT * FROM venues"))))))
       (testing "SQL that can't be parsed is refused"
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot parse"
                               (qp/process-query (native-query "SELECT FROM WHERE ((")))))
       (testing "main app reads the table"
         (mdb/with-default-worktree-scope
           (is (= [[100]] (mt/rows (qp/process-query (native-query "SELECT count(*) FROM venues")))))))))))

(deftest sql-naming-isolation-schema-is-refused-test
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (doseq [schema ["mb__isolation__1" "MB__ISOLATION__1"]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't name the schema of a worktree"
                              (table-remapping/remap-sql (mt/id) (str "SELECT * FROM " schema ".t")))))
      (is (= "SELECT 1" (table-remapping/remap-sql (mt/id) "SELECT 1"))))))

(deftest cached-results-are-kept-apart-test
  (let [query      (count-query)
        cache-hash #(vec (#'cache/cache-hash query))
        main-hash  (cache-hash)]
    (do-with-venues-remapped-to-categories!
     (fn [_worktree-id]
       (let [remapped-hash (cache-hash)]
         (worktree.tu/with-worktree [other-worktree-id]
           (mdb/with-worktree-scope other-worktree-id
             (testing "main app, worktree with a copy and worktree without one never share results"
               (is (distinct? main-hash remapped-hash (cache-hash))))))
         (testing "a new copy starts new results"
           (mt/with-temp [:model/TableRemapping _ {:table_id  (mt/id :users)
                                                   :to_schema "PUBLIC"
                                                   :to_table  "CATEGORIES"}]
             (is (not= remapped-hash (cache-hash))))))))))

(deftest table-with-copy-is-active-in-worktree-test
  (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :active false}]
    (let [active? #(t2/select-one-fn :active :model/Table :id table-id)]
      (worktree.tu/with-worktree [worktree-id]
        (mdb/with-worktree-scope worktree-id
          (is (false? (active?)))
          (mt/with-temp [:model/TableRemapping _ {:table_id table-id, :to_schema "mb__isolation__1", :to_table "copy"}]
            (is (true? (active?)))
            (testing "also as a filter"
              (is (t2/exists? :model/Table :id table-id :active true)))
            (testing "but not in the main app"
              (mdb/with-default-worktree-scope
                (is (false? (active?)))))))))))

(deftest ^:synchronized search-finds-table-with-copy-in-worktree-test
  (when (search.engine/supported-engine? :search.engine/appdb)
    (search.index/ensure-ready!)
    (let [;; committed, as the metadata of the worktree's index is written on a connection of its own
          worktree-id (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch (str (random-uuid))})]
      (try
        (search.tu/with-sync-search-indexing
          (mt/with-premium-features #{:remote-sync}
            (mt/with-temp [:model/Table {inactive-id :id} {:db_id (mt/id) :active false}
                           :model/Table {active-id :id}   {:db_id (mt/id) :active true}]
              (mdb/with-worktree-scope worktree-id
                (search/build-worktree-index!)
                (doseq [[table-id copy] {inactive-id "copy_1", active-id "copy_2"}]
                  (table-remapping/record-copy! table-id {:schema "mb__isolation__1", :name copy, :recorded? false} #{}))
                (testing "the worktree's index has the Table that is active only there"
                  (is (= #{(str inactive-id)}
                         (t2/select-fn-set :model_id (search.index/active-table)
                                           :model "table"
                                           :model_id [:in [(str inactive-id) (str active-id)]]))))))))
        (finally
          (t2/delete! :model/RemoteSyncWorktree :id worktree-id)
          (search.index/delete-obsolete-tables!))))))
