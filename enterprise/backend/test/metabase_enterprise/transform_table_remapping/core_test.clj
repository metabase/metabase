(ns ^:synchronized metabase-enterprise.transform-table-remapping.core-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.action-v2.data-editing :as data-editing]
   [metabase.actions.execution :as actions.execution]
   [metabase.actions.models :as action]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.parameters.chain-filter :as chain-filter]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.metadata :as qp.metadata]
   [metabase.query-processor.middleware.cache :as cache]
   [metabase.query-processor.middleware.persistence :as persistence]
   [metabase.query-processor.parameters.values :as params.values]
   [metabase.query-processor.test :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.transform-table-remapping.core :as transform-table-remapping]
   [metabase.warehouse-schema.field-values.distinct-batch :as distinct-batch]
   [metabase.warehouse-schema.metadata-from-qp :as metadata-from-qp]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      (mt/with-additional-premium-features #{:transform-table-remapping}
                        (mt/with-temporary-setting-values [transform-table-remapping-enabled true]
                          (thunk)))))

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

(deftest ^:mb/driver-tests queries-read-replacement-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql, :+features [:schemas]})
    (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
      (testing "native and MBQL queries read the replacement"
        (is (= [[75]] (row-count (qualified-native-count-query :venues))))
        (is (= [[75]] (row-count (lib/aggregate (venues-query) (lib/count))))))
      (testing "other tables are read as they are"
        (is (= [[15]] (row-count (qualified-native-count-query :users))))))
    (testing "the original is read again without the remapping"
      (is (= [[100]] (row-count (qualified-native-count-query :venues)))))))

(deftest feature-is-required-test
  (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
    (mt/with-premium-features #{:remote-sync}
      (is (= [[100]] (row-count (native-count-query :venues)))))))

(deftest written-sql-is-kept-test
  (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
    (let [query (lib/aggregate (venues-query) (lib/count))]
      (is (str/includes? (get-in (mt/with-test-user :crowberto (qp/process-query query)) [:data :native_form :query])
                         "VENUES"))
      (testing "the compiler returns the SQL as written"
        (is (str/includes? (:query (qp.compile/compile query)) "VENUES"))))))

(deftest result-metadata-describes-replacement-test
  (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
    (is (= ["ID" "NAME"]
           (map :name (qp.metadata/result-metadata
                       (lib/native-query (mt/metadata-provider) "SELECT * FROM venues")))))))

(deftest unknown-replacement-test
  (testing "a replacement that Metabase has no Table for is read all the same"
    (mt/with-temp [:model/TransformTableRemapping _ (assoc (remapping :venues :categories) :to_table_name "NOT_THERE")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"NOT_THERE"
                            (qp/process-query (native-count-query :venues)))))))

(deftest unparseable-sql-is-refused-test
  (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't find the remapped tables"
                          (qp/process-query (lib/native-query (mt/metadata-provider) "SELECT FROM venues WHERE (("))))))

(deftest other-sql-is-kept-test
  (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
    (let [remap-sql #(transform-table-remapping/remap-sql (mt/id) %)]
      (testing "a native query that is not SQL"
        (is (= {:find "venues"} (remap-sql {:find "venues"}))))
      (testing "SQL that names no remapped table is not written again, nor parsed"
        (doseq [sql ["SELECT  1 -- note" "SELECT FROM users WHERE (("]]
          (is (= sql (remap-sql sql)))))
      (testing "the name counts in upper and lower case"
        (is (str/includes? (remap-sql "SELECT * FROM Venues") "CATEGORIES")))
      (testing "a name that SQL escapes counts too"
        (mt/with-temp [:model/TransformTableRemapping _ (assoc (remapping :users :categories)
                                                               :from_table_name "we\"ird")]
          (is (str/includes? (remap-sql "SELECT * FROM \"we\"\"ird\"") "CATEGORIES"))))
      (testing "a name with a letter whose lower case depends on the letters before it"
        (mt/with-temp [:model/TransformTableRemapping _ (assoc (remapping :users :categories) :from_table_name "Σ9")]
          (is (str/includes? (remap-sql "SELECT * FROM public.Σ9") "CATEGORIES"))))
      (testing "a name with Unicode escapes is refused, because it can be that of a remapped table"
        (is (thrown? clojure.lang.ExceptionInfo (remap-sql "SELECT * FROM U&\"VENU\\0045S\"")))))))

(deftest worktrees-have-their-own-remappings-test
  (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
    (is (= [[75]] (row-count (native-count-query :venues))))
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (is (= [[100]] (row-count (native-count-query :venues))))))))

(deftest thread-in-every-worktree-reads-the-main-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mdb/with-worktree-scope worktree-id
      (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
        (is (= [[75]] (row-count (native-count-query :venues))))
        (mdb/with-all-worktrees-scope
          (is (= [[100]] (row-count (native-count-query :venues)))))))))

(deftest remapping-is-off-by-setting-test
  (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
    (let [database-id (mt/id)
          lookups     (fn []
                        (events.tu/statement-count!
                         #(do (transform-table-remapping/remap-sql database-id "SELECT 1")
                              (transform-table-remapping/remapped-database? database-id)
                              (transform-table-remapping/cache-key database-id))))]
      (is (pos? (lookups)))
      (mt/with-temporary-setting-values [transform-table-remapping-enabled false]
        (is (= [[100]] (row-count (native-count-query :venues))))
        (is (zero? (lookups)))))))

(deftest only-admins-change-the-setting-test
  (mt/with-additional-premium-features #{:advanced-permissions}
    (mt/with-user-in-groups [group {:name "Settings managers"}
                             user  [group]]
      (perms/grant-application-permissions! group :setting)
      (let [change! #(mt/user-http-request %1 :put %2 "setting/transform-table-remapping-enabled" {:value false})]
        (is (= "You don't have permissions to do that." (change! user 403)))
        (is (transform-table-remapping/enabled?))
        (change! :crowberto 204)
        (is (not (transform-table-remapping/enabled?)))))))

(deftest persisted-models-are-not-used-test
  (testing "a persisted model is built from the original tables"
    (let [query      {:database (mt/id)
                      :stages   [{:persisted-info/native "SELECT * FROM persisted"}]}
          persisted? #(str/includes? (pr-str (persistence/substitute-persisted-query query)) "FROM persisted")
          ;; a model that SQL names as `{{#id}}` doesn't go through the middleware
          allowed?   #(#'params.values/persisted-cache-allowed-for-current-user? (mt/id))]
      (is (persisted?))
      (is (allowed?))
      (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
        (is (not (persisted?)))
        (is (not (allowed?)))))))

(deftest table-metadata-comes-from-original-test
  (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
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
      (testing "field values scanned in a batch"
        (is (= 100 (get-in (distinct-batch/run-distinct-batch :h2 table [field]) [(:id field) :raw-count]))))
      (testing "linked filter values"
        (is (= 100 (count (:values (chain-filter/chain-filter (mt/id :venues :id) nil))))))
      (testing "the range of a linked filter"
        (is (=? {:distinct-count 100} (chain-filter/chain-filter-range (mt/id :venues :id) nil)))))))

(deftest writes-start-from-original-test
  (mt/test-helpers-set-global-values!
    (mt/with-actions-enabled
      (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
        (testing "the row that the form of an action shows"
          (mt/with-actions [_                   {:type :model, :dataset_query (venues-query)}
                            {:keys [action-id]} {:type :implicit, :kind "row/update"}]
            (is (=? {"name" "Red Medicine"}
                    (actions.execution/fetch-values (action/select-action :id action-id) {"id" 1})))))
        (testing "the rows that table editing returns"
          (let [pk-field (t2/select-one :model/Field :id (mt/id :venues :id))]
            (is (= 1 (count (data-editing/query-db-rows (mt/id :venues) [pk-field] [{(:name pk-field) 100}]))))))))))

(deftest api-accepts-the-skip-option-test
  (testing "POST /api/dataset, which table editing uses to show the original rows"
    (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
      (let [query (lib/aggregate (venues-query) (lib/count))
            rows  #(mt/rows (mt/user-http-request :crowberto :post 202 "dataset" (assoc query :middleware %)))]
        (is (= [[75]] (rows {})))
        (is (= [[100]] (rows {:skip-transform-table-remapping? true})))))))

(deftest replacement-schema-counts-test
  (mt/with-temp [:model/TransformTableRemapping {:keys [id]} (assoc (remapping :venues :categories)
                                                                    :to_schema "OTHER")]
    (is (str/includes? (transform-table-remapping/remap-sql (mt/id) "SELECT * FROM venues") "\"OTHER\".\"CATEGORIES\""))
    (let [cache-key (transform-table-remapping/cache-key (mt/id))]
      (t2/update! :model/TransformTableRemapping :id id {:to_schema "ANOTHER"})
      (is (not= cache-key (transform-table-remapping/cache-key (mt/id)))))))

(deftest cached-original-results-are-not-served-test
  (let [run #(qp/process-query (assoc (lib/aggregate (venues-query) (lib/count))
                                      :cache-strategy {:type             :ttl
                                                       :multiplier       1000
                                                       :avg-execution-ms 1000
                                                       :min_duration_ms  0}))]
    (run)
    (is (=? {:cache/details {:cached true}, :data {:rows [[100]]}} (run)))
    (mt/with-temp [:model/TransformTableRemapping _ (remapping :venues :categories)]
      (is (= [[75]] (mt/rows (run)))))))

(deftest cached-results-are-kept-apart-test
  (let [query      (venues-query)
        cache-hash #(vec (#'cache/cache-hash query))
        original   (cache-hash)]
    (mt/with-temp [:model/TransformTableRemapping {:keys [id]} (remapping :venues :categories)]
      (let [remapped (cache-hash)]
        (is (not= original remapped))
        (testing "a query that skips remapping shares results with the original only"
          (is (= original
                 (vec (#'cache/cache-hash (assoc-in query [:middleware :skip-transform-table-remapping?] true))))))
        (t2/update! :model/TransformTableRemapping :id id {:to_table_name "USERS"})
        (is (distinct? original remapped (cache-hash)))))
    (is (= original (cache-hash)))))
