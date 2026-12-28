(ns ^:synchronized metabase-enterprise.remote-sync.table-remapping-queries-test
  "Tests of the queries of a worktree that has replacement tables."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as remote-sync-table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.metadata :as qp.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.warehouse-schema.field-values.distinct-batch :as distinct-batch]
   [metabase.warehouse-schema.metadata-from-qp :as metadata-from-qp]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(defn- do-in-worktree!
  "Calls `f` with the id of the test Table `replacement`, in a new worktree where it replaces the test Table
  `original`."
  [original replacement f]
  (let [[from to] (for [table [original replacement]]
                    (t2/select-one [:model/Table :schema :name] :id (mt/id table)))]
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (remote-sync-table-remapping/create-remote-sync-table-remappings!
         [{:database_id     (mt/id)
           :from_schema     (:schema from)
           :from_table_name (:name from)
           :to_schema       (:schema to)
           :to_table_name   (:name to)}])
        (f (mt/id replacement))))))

(defn- count-query [table-id]
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp table-id)) (lib/count))))

(defn- native-query [sql]
  (lib/native-query (mt/metadata-provider) sql))

(defn- row-count [query]
  (ffirst (mt/formatted-rows [int] (qp/process-query query))))

(deftest ^:mb/driver-tests queries-read-replacement-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:schemas]})
    ;; compiled in the main app, so that it has the name of the original
    (let [venues-sql (:query (qp.compile/compile (count-query (mt/id :venues))))
          users-sql  (:query (qp.compile/compile (count-query (mt/id :users))))]
      (do-in-worktree!
       :venues :categories
       (fn [replacement-id]
         (testing "a query on the original compiles to the same SQL as in the main app"
           (is (= venues-sql (:query (qp.compile/compile (count-query (mt/id :venues)))))))
         (testing "SQL and MBQL queries on the original read the replacement"
           (is (= 75 (row-count (native-query venues-sql))))
           (is (= 75 (row-count (count-query (mt/id :venues))))))
         (testing "a query on the replacement itself reads it too"
           (is (= 75 (row-count (count-query replacement-id)))))
         (testing "other tables are read as they are"
           (is (= 15 (row-count (native-query users-sql)))))))
      (testing "the main app reads the original"
        (is (= 100 (row-count (native-query venues-sql))))))))

(deftest shown-sql-keeps-names-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (is (str/includes? (get-in (mt/with-test-user :crowberto (qp/process-query (count-query (mt/id :venues))))
                                [:data :native_form :query])
                        "\"VENUES\"")))))

(deftest result-metadata-describes-replacement-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (testing "without running the query, as in the main app"
       (mt/with-dynamic-fn-redefs [qp/process-query (fn [& _] (throw (ex-info "The query ran" {})))]
         (is (= ["ID" "NAME"]
                (map :name (qp.metadata/result-metadata (native-query "SELECT * FROM venues"))))))))))

(deftest unparseable-sql-is-refused-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't find the remapped tables"
                           (qp/process-query (native-query "SELECT FROM venues WHERE ((")))))))

(deftest other-sql-is-kept-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (let [remap-sql #(remote-sync/remap-sql (mt/id) %)
           rename!   (fn [table-name]
                       (t2/update! :model/RemoteSyncTableRemapping :database_id (mt/id)
                                   {:from_table_name table-name}))]
       (testing "a native query that is not SQL"
         (is (= {:find "venues"} (remap-sql {:find "venues"}))))
       (testing "SQL that names no remapped table is not written again, nor parsed"
         (doseq [sql ["SELECT  1 -- note" "SELECT FROM users WHERE (("]]
           (is (= sql (remap-sql sql)))))
       (testing "the name counts in upper and lower case"
         (is (str/includes? (remap-sql "SELECT * FROM Venues") "CATEGORIES")))
       (testing "a name with Unicode escapes is refused, because it can be that of a remapped table"
         (is (thrown? clojure.lang.ExceptionInfo (remap-sql "SELECT * FROM U&\"VENU\\0045S\""))))
       (testing "a name that SQL escapes counts too"
         (rename! "we\"ird")
         (is (str/includes? (remap-sql "SELECT * FROM \"we\"\"ird\"") "CATEGORIES")))
       (testing "a name with a letter whose lower case depends on the letters before it"
         (rename! "Σ9")
         (is (str/includes? (remap-sql "SELECT * FROM public.Σ9") "CATEGORIES")))))))

(deftest main-app-looks-nothing-up-test
  (do-in-worktree!
   :venues :categories
   (fn [_replacement-id]
     (let [database-id (mt/id)
           lookups     #(events.tu/statement-count!
                         (fn []
                           (remote-sync/remap-sql database-id "SELECT * FROM venues")
                           (remote-sync/remapped-tables database-id)))]
       (is (pos? (lookups)))
       (mdb/with-default-worktree-scope
         (is (zero? (lookups))))
       (mdb/with-all-worktrees-scope
         (is (zero? (lookups))))))))

(deftest table-metadata-comes-from-replacement-test
  (do-in-worktree!
   :venues :categories
   (fn [replacement-id]
     (let [table  (t2/select-one :model/Table :id replacement-id)
           fields (t2/select-fn->fn (comp u/lower-case-en :name) identity :model/Field :table_id replacement-id)
           id     (fields "id")]
       (testing "counts of field analysis"
         (is (= 75 (metadata-from-qp/field-distinct-count id))))
       (testing "sampled rows"
         (is (= 75 (count (driver/table-rows-sample :h2 table [id] (constantly conj) nil)))))
       (testing "scanned field values"
         (is (contains? (set (map first (:values (field-values/distinct-values (fields "name"))))) "African")))
       (testing "field values scanned in a batch"
         (is (= 75 (get-in (distinct-batch/run-distinct-batch :h2 table [id]) [(:id id) :raw-count]))))
       (testing "linked filter values"
         (is (= 75 (count (:values (chain-filter/chain-filter (:id id) nil))))))
       (testing "the range of a linked filter"
         (is (=? {:distinct-count 75} (chain-filter/chain-filter-range (:id id) nil))))))))

(deftest cached-results-are-kept-apart-test
  (testing "the SQL is the same in the main app and in a worktree, but the results aren't"
    (let [run #(qp/process-query (assoc (native-query "SELECT count(*) FROM venues")
                                        :cache-strategy {:type             :ttl
                                                         :multiplier       1000
                                                         :avg-execution-ms 1000
                                                         :min_duration_ms  0}))]
      (run)
      (is (=? {:cache/details {:cached true}, :data {:rows [[100]]}} (run)))
      (do-in-worktree!
       :venues :categories
       (fn [_replacement-id]
         (is (= [[75]] (mt/rows (run))))
         (is (=? {:cache/details {:cached true}, :data {:rows [[75]]}} (run)))))
      (is (= [[100]] (mt/rows (run)))))))
