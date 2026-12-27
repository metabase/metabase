(ns metabase-enterprise.table-remapping.core-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.metadata :as qp.metadata]
   [metabase.query-processor.middleware.cache :as cache]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.table-remapping.core :as table-remapping]
   [metabase.test :as mt]
   [metabase.warehouse-schema.metadata-from-qp :as metadata-from-qp]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (worktree.tu/with-worktree [worktree-id]
                        (mt/with-additional-premium-features #{:table-remapping}
                          (mdb/with-worktree-scope worktree-id
                            (thunk))))))

(defn- remapping
  "A row that remaps the test Table `from` to the test Table `to`."
  [from to]
  (let [{from-schema :schema, from-name :name} (t2/select-one :model/Table :id (mt/id from))
        {to-schema :schema, to-name :name}     (t2/select-one :model/Table :id (mt/id to))]
    {:database_id     (mt/id)
     :from_schema     from-schema
     :from_table_name from-name
     :to_schema       to-schema
     :to_table_name   to-name}))

(defn- table-query [table]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table)))))

(defn- venues-query []
  (table-query :venues))

(defn- native-count-query [table]
  (lib/native-query (mt/metadata-provider)
                    (format "SELECT count(*) FROM %s" (t2/select-one-fn :name :model/Table :id (mt/id table)))))

(defn- qualified-native-count-query
  "Like [[native-count-query]], in SQL that every driver can run: some need the schema of the table, or quotes."
  [table]
  (lib/native-query (mt/metadata-provider)
                    (:query (qp.compile/compile (lib/aggregate (table-query table) (lib/count))))))

(defn- row-count [query]
  (mt/formatted-rows [int] (qp/process-query query)))

(deftest ^:mb/driver-tests ^:synchronized queries-read-replacement-test
  (mt/test-drivers (into #{} (filter #(isa? driver/hierarchy % :sql)) (mt/normal-drivers))
    (mt/with-temp [:model/TableRemapping _ (remapping :venues :categories)]
      (testing "native and MBQL queries read the replacement"
        (is (= [[75]] (row-count (qualified-native-count-query :venues))))
        (is (= [[75]] (row-count (lib/aggregate (venues-query) (lib/count))))))
      (testing "other tables are read as they are"
        (is (= [[15]] (row-count (qualified-native-count-query :users))))))
    (testing "the original is read again without the remapping"
      (is (= [[100]] (row-count (qualified-native-count-query :venues)))))))

(deftest ^:synchronized feature-is-required-test
  (mt/with-temp [:model/TableRemapping _ (remapping :venues :categories)]
    (mt/with-premium-features #{:remote-sync}
      (is (= [[100]] (row-count (native-count-query :venues)))))))

(deftest ^:synchronized written-sql-is-kept-test
  (mt/with-temp [:model/TableRemapping _ (remapping :venues :categories)]
    (let [query (lib/aggregate (venues-query) (lib/count))]
      (is (str/includes? (get-in (mt/with-test-user :crowberto (qp/process-query query)) [:data :native_form :query])
                         "VENUES"))
      (testing "the compiler returns the SQL as written"
        (is (str/includes? (:query (qp.compile/compile query)) "VENUES"))))))

(deftest ^:synchronized result-metadata-describes-replacement-test
  (mt/with-temp [:model/TableRemapping _ (remapping :venues :categories)]
    (is (= ["ID" "NAME"]
           (map :name (qp.metadata/result-metadata
                       (lib/native-query (mt/metadata-provider) "SELECT * FROM venues")))))))

(deftest ^:synchronized unknown-replacement-test
  (testing "a replacement that Metabase has no Table for is read all the same"
    (mt/with-temp [:model/TableRemapping _ (assoc (remapping :venues :categories) :to_table_name "NOT_THERE")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"NOT_THERE"
                            (qp/process-query (native-count-query :venues)))))))

(deftest ^:synchronized unparseable-sql-is-refused-test
  (mt/with-temp [:model/TableRemapping _ (remapping :venues :categories)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't parse this SQL"
                          (qp/process-query (lib/native-query (mt/metadata-provider) "SELECT FROM WHERE (("))))))

(deftest ^:synchronized worktrees-have-their-own-remappings-test
  (mt/with-temp [:model/TableRemapping _ (remapping :venues :categories)
                 :model/RemoteSyncWorktree {other-worktree-id :id} {:branch "other-branch"}]
    (is (= [[75]] (row-count (native-count-query :venues))))
    (testing "other worktrees and the default one read the original"
      (mdb/with-worktree-scope other-worktree-id
        (is (= [[100]] (row-count (native-count-query :venues)))))
      (mdb/with-default-worktree-scope
        (is (= [[100]] (row-count (native-count-query :venues))))))))

(deftest ^:synchronized default-worktree-looks-up-no-remappings-test
  (let [database-id (mt/id)
        lookups     (fn []
                      (events.tu/statement-count!
                       #(do (table-remapping/remap-sql database-id "SELECT 1")
                            (table-remapping/remapped-database? database-id)
                            (table-remapping/cache-key database-id))))]
    (is (pos? (lookups)))
    (is (zero? (mdb/with-default-worktree-scope (lookups))))))

(deftest ^:synchronized table-metadata-comes-from-original-test
  (mt/with-temp [:model/TableRemapping _ (remapping :venues :categories)]
    (let [table (t2/select-one :model/Table :id (mt/id :venues))
          field (t2/select-one :model/Field :id (mt/id :venues :id))]
      (testing "counts of field analysis"
        (is (= 100 (metadata-from-qp/field-distinct-count field))))
      (testing "sampled rows"
        (is (= 100 (count (driver/table-rows-sample :h2 table [field] (constantly conj) nil)))))
      (testing "scanned field values"
        (is (contains? (set (map first (:values (field-values/distinct-values
                                                 (t2/select-one :model/Field :id (mt/id :venues :name))))))
                       "20th Century Cafe")))
      (testing "linked filter values"
        (is (= 100 (count (:values (chain-filter/chain-filter (mt/id :venues :id) nil))))))
      (testing "the range of a linked filter"
        (is (=? {:distinct-count 100} (chain-filter/chain-filter-range (mt/id :venues :id) nil)))))))

(deftest ^:synchronized cached-results-are-kept-apart-test
  (let [query      (venues-query)
        cache-hash #(vec (#'cache/cache-hash query))
        original   (cache-hash)]
    (mt/with-temp [:model/TableRemapping {:keys [id]} (remapping :venues :categories)]
      (let [remapped (cache-hash)]
        (is (not= original remapped))
        (t2/update! :model/TableRemapping :id id {:to_table_name "USERS"})
        (is (distinct? original remapped (cache-hash)))))
    (is (= original (cache-hash)))))
