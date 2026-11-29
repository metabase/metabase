(ns metabase.sync.sync-metadata.conformance-test
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.core :as sync]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.conformance :as conformance]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.test :as mt]
   [metabase.test.data.one-off-dbs :as one-off-dbs]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                   Unit tests                                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- fields
  "Field rows of one Table for [[conformance/col-sig]], from pairs of name and base type."
  [& name+types]
  (map-indexed (fn [i [field-name base-type]] {:id i :name field-name :base_type base-type :parent_id nil})
               (partition 2 name+types)))

(deftest col-sig-test
  (testing "the signature is a 64-character hex digest"
    (is (re-matches #"[0-9a-f]{64}" (conformance/col-sig (fields "id" :type/Integer)))))
  (testing "the order and the case of the columns do not change the signature"
    (is (= (conformance/col-sig (fields "id" :type/Integer "Name" :type/Text))
           (conformance/col-sig (fields "NAME" :type/Text "ID" :type/Integer)))))
  (testing "another base type gives another signature"
    (is (not= (conformance/col-sig (fields "id" :type/Integer "name" :type/Text))
              (conformance/col-sig (fields "id" :type/Text "name" :type/Text)))))
  (testing "a nested Field counts with its full path"
    (is (not= (conformance/col-sig [{:id 1 :name "a" :base_type :type/Dictionary :parent_id nil}
                                    {:id 2 :name "x" :base_type :type/Text :parent_id 1}
                                    {:id 3 :name "b" :base_type :type/Dictionary :parent_id nil}])
              (conformance/col-sig [{:id 1 :name "a" :base_type :type/Dictionary :parent_id nil}
                                    {:id 2 :name "x" :base_type :type/Text :parent_id 3}
                                    {:id 3 :name "b" :base_type :type/Dictionary :parent_id nil}]))))
  (testing "a Table with no Fields has no signature"
    (is (nil? (conformance/col-sig [])))))

(deftest name-template-test
  (testing "dates, year-months and hex strings are masked for a single name"
    (are [table-name template] (= template (conformance/extract-name-template table-name []))
      "events_2026_01_01"                             "events_{DATE}"
      "events_2026-01-01"                             "events_{DATE}"
      "events_20260101"                               "events_{DATE}"
      "sales_2026_11"                                 "sales_{YYYY_MM}"
      "upload_550e8400e29b41d4a716446655440000"       "upload_{HEX}"
      ;; words that only look like hex strings stay
      "feedbacc"                                      "feedbacc"
      "orders"                                        "orders"
      ;; one number alone is not a slot
      "shard_01"                                      "shard_01"))
  (testing "a position that holds two or more numbers becomes {NUM}"
    (is (= {"shard_01" "shard_{NUM}" "shard_02" "shard_{NUM}" "shard01" "shard{NUM}" "shard02" "shard{NUM}"
            "orders" "orders"}
           (conformance/name-templates ["shard_01" "shard_02" "shard01" "shard02" "orders"]))))
  (testing "a position with more than 5 values next to a constant word becomes {VAR}"
    (is (= #{"{VAR}_orders"}
           (set (vals (conformance/name-templates (map #(str % "_orders") ["a" "b" "c" "d" "e" "f"])))))))
  (testing "5 values or fewer stay"
    (is (= #{"a_orders" "b_orders"}
           (set (vals (conformance/name-templates ["a_orders" "b_orders"]))))))
  (testing "template-matches?"
    (is (conformance/template-matches? "events_{DATE}" "events_2026_12_31"))
    (is (conformance/template-matches? "shard_{NUM}" "shard_21"))
    (is (not (conformance/template-matches? "shard_{NUM}" "shard_x")))
    (is (not (conformance/template-matches? "events_{DATE}" "orders_2026_12_31")))))

(defn- plan
  "[[conformance/plan-groups]] of Tables given as `[id schema name sig]`, all visible."
  ([tables] (plan tables {}))
  ([tables key->stored-canonical]
   (conformance/plan-groups (for [[id schema table-name sig] tables]
                              {:id id :schema schema :name table-name :sig sig :visible? true})
                            key->stored-canonical)))

(deftest conformance-test
  (testing "events_2026_01_01 .. events_2026_01_10 with the same columns are one events_{DATE} group"
    (let [tables (for [day (range 1 11)]
                   [day "public" (format "events_2026_01_%02d" day) "sig-a"])
          {:keys [groups] table-plans :tables} (plan tables)]
      (is (=? [{:schema_scope       "INTRA_SCHEMA"
                :schema_name        "public"
                :name_template      "events_{DATE}"
                :col_sig            "sig-a"
                :member_count       10
                ;; the largest name: the newest shard
                :canonical_table_id 10}]
              groups))
      (is (= {:fp-table 10 :values-table 10} (select-keys (table-plans 1) [:fp-table :values-table])))
      (is (= {:fp-table nil :values-table nil} (select-keys (table-plans 10) [:fp-table :values-table])))))
  (testing "two Tables with different column types do not merge"
    (is (= {:groups [] :tables {}}
           (plan [[1 "public" "events_2026_01_01" (conformance/col-sig (fields "id" :type/Integer))]
                  [2 "public" "events_2026_01_02" (conformance/col-sig (fields "id" :type/Text))]]))))
  (testing "a single Table is in no group"
    (is (= {:groups [] :tables {}} (plan [[1 "public" "orders" "sig-a"]]))))
  (testing "the election is deterministic"
    (let [tables (for [day (range 1 6)] [day "public" (str "shard_0" day) "sig-a"])]
      (is (= (plan tables) (plan (reverse tables)) (plan (shuffle tables))))))
  (testing "the stored Canonical Table stays when a newer shard appears"
    (let [tables (for [day (range 1 4)] [day "public" (str "shard_0" day) "sig-a"])
          k      (:group_key (first (:groups (plan tables))))]
      (is (= 2 (:canonical_table_id (first (:groups (plan tables {k 2}))))))
      (testing "but not when it is gone"
        (is (= 3 (:canonical_table_id (first (:groups (plan tables {k 99}))))))))))

(deftest cross-schema-plan-test
  (testing "one Table for each tenant schema: one CROSS_SCHEMA group, fingerprints shared, FieldValues never shared"
    (let [{:keys [groups] table-plans :tables} (plan [[1 "tenant_a" "customers" "sig-a"]
                                                      [2 "tenant_b" "customers" "sig-a"]
                                                      [3 "tenant_c" "customers" "sig-a"]])]
      (is (=? [{:schema_scope "CROSS_SCHEMA" :schema_name nil :canonical_table_id 1 :member_count 3}] groups))
      (is (= [nil 1 1] (map (comp :fp-table table-plans) [1 2 3])))
      (is (every? nil? (map (comp :values-table table-plans) [1 2 3])))))
  (testing "shards in each tenant schema: FieldValues are shared inside a schema only"
    (let [tables                               [[1 "tenant_a" "events_2026_01_01" "sig-a"]
                                                [2 "tenant_a" "events_2026_01_02" "sig-a"]
                                                [3 "tenant_b" "events_2026_01_01" "sig-a"]
                                                [4 "tenant_b" "events_2026_01_02" "sig-a"]]
          {:keys [groups] table-plans :tables} (plan tables)
          id->schema                           (into {} (map (juxt first second)) tables)]
      (is (= {"INTRA_SCHEMA" 2 "CROSS_SCHEMA" 1} (frequencies (map :schema_scope groups))))
      (testing "every Field reads its fingerprint from the one global Canonical Table, with one pointer"
        (is (= [2 nil 2 2] (map (comp :fp-table table-plans) [1 2 3 4]))))
      (testing "a values source is always a Table of the same schema"
        (is (= [2 nil 4 nil] (map (comp :values-table table-plans) [1 2 3 4])))
        (doseq [[id {:keys [values-table]}] table-plans
                :when values-table]
          (is (= (id->schema id) (id->schema values-table))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               Integration tests                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- exec!
  "Run the SQL `statements` against the one-off H2 database."
  [& statements]
  (doseq [statement statements]
    (jdbc/execute! one-off-dbs/*conn* [statement])))

(defn- create-shard!
  "Create the Table `table-name` (`id`, `name`, `category`) with one row for each of `categories`."
  [table-name & categories]
  (exec! (format "CREATE TABLE %s (\"id\" INTEGER, \"name\" VARCHAR, \"category\" VARCHAR);" table-name))
  (doseq [[i category] (map-indexed vector categories)]
    (exec! (format "INSERT INTO %s (\"id\", \"name\", \"category\") VALUES (%d, 'name %d', '%s');"
                   table-name i i category))))

(defn- warehouse-queries
  "Call `thunk` and return the native queries that the query processor ran against the warehouse."
  [thunk]
  (let [queries (atom [])
        execute qp.pipeline/*execute*]
    (binding [qp.pipeline/*execute* (fn [driver query respond]
                                      (swap! queries conj (pr-str (or (:native query) (:qp/compiled query) query)))
                                      (execute driver query respond))]
      (thunk))
    @queries))

(defn- table-id [schema table-name]
  (t2/select-one-pk :model/Table :db_id (mt/id) :schema schema :name table-name))

(defn- field [schema table-name field-name]
  (t2/select-one :model/Field :table_id (table-id schema table-name) :name field-name))

(defn- field-values [field-id]
  (:values (t2/select-one :model/FieldValues :field_id field-id :type :full)))

(defn- api-values [field-id]
  (:values (mt/user-http-request :crowberto :get 200 (format "field/%d/values" field-id))))

(defn- shard-name [n]
  (format "\"shard_%02d\"" n))

(deftest fingerprint-reduction-test
  (one-off-dbs/with-blank-db
    (doseq [n (range 1 21)]
      (create-shard! (shard-name n) "a" "b"))
    (let [queries (warehouse-queries #(sync/sync-database! (mt/id)))]
      (testing "analysis samples only shard_20, the Canonical Table, with one query"
        (is (= 1 (count queries)))
        (is (str/includes? (first queries) "shard_20")))
      (testing "the 20 Tables are one INTRA_SCHEMA group"
        (is (=? [{:schema_scope       "INTRA_SCHEMA"
                  :schema_name        "PUBLIC"
                  :name_template      "shard_{NUM}"
                  :member_count       20
                  :canonical_table_id (table-id "PUBLIC" "shard_20")}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id)))))
      (let [canonical (field "PUBLIC" "shard_20" "category")
            member    (field "PUBLIC" "shard_01" "category")]
        (testing "the Member Field stores no fingerprint and points to the Canonical Field"
          (is (some? (:fingerprint canonical)))
          (is (=? {:fingerprint            nil
                   :canonical_field_id     (:id canonical)
                   :values_source_field_id (:id canonical)}
                  member)))
        (testing "GET /api/field/:id returns the inherited fingerprint"
          (is (= (:fingerprint canonical)
                 (:fingerprint (mt/user-http-request :crowberto :get 200 (str "field/" (:id member)))))))
        (testing "the query processor metadata has the inherited fingerprint"
          (is (= (:fingerprint canonical)
                 (:fingerprint (t2/select-one :metadata/column :id (:id member))))))
        (testing "the Member Field takes the classification of the Canonical Field"
          (is (some? (:has_field_values canonical)))
          (is (= (select-keys canonical [:semantic_type :has_field_values])
                 (select-keys member [:semantic_type :has_field_values]))))
        (testing "a second sync changes nothing and runs no query"
          (is (= [] (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                            (analyze/analyze-db! (mt/id))))))
          (is (= (:id canonical) (:canonical_field_id (field "PUBLIC" "shard_01" "category")))))))))

(deftest tenant-isolation-security-test
  (one-off-dbs/with-blank-db
    (exec! "CREATE SCHEMA \"tenant_a\";"
           "CREATE SCHEMA \"tenant_b\";"
           "CREATE TABLE \"tenant_a\".\"customers\" (\"id\" INTEGER, \"name\" VARCHAR);"
           "CREATE TABLE \"tenant_b\".\"customers\" (\"id\" INTEGER, \"name\" VARCHAR);"
           "INSERT INTO \"tenant_a\".\"customers\" (\"id\", \"name\") VALUES (1, 'AliceCorp');"
           "INSERT INTO \"tenant_b\".\"customers\" (\"id\", \"name\") VALUES (1, 'BobCorp');")
    (let [queries (warehouse-queries #(sync/sync-database! (mt/id)))
          field-a (field "tenant_a" "customers" "name")
          field-b (field "tenant_b" "customers" "name")]
      (testing "the fingerprint is queried once for the two tenants"
        (is (= 1 (count queries))))
      (testing "the two Tables are one CROSS_SCHEMA group"
        (is (=? [{:schema_scope "CROSS_SCHEMA" :schema_name nil :member_count 2}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id)))))
      (testing "the tenant_b Field reads the fingerprint of the tenant_a Field"
        (is (= (:id field-a) (:canonical_field_id field-b))))
      (testing "FieldValues are not shared across schemas"
        (is (nil? (:values_source_field_id field-a)))
        (is (nil? (:values_source_field_id field-b)))
        (is (= [["AliceCorp"]] (api-values (:id field-a))))
        (is (= [["BobCorp"]] (api-values (:id field-b))))
        (sync.field-values/update-field-values! (mt/id))
        (is (= [["AliceCorp"]] (api-values (:id field-a))))
        (is (= [["BobCorp"]] (api-values (:id field-b))))
        (is (= ["AliceCorp"] (field-values (:id field-a))))
        (is (= ["BobCorp"] (field-values (:id field-b))))
        (testing "after another full sync too"
          (sync/sync-database! (mt/id))
          (is (not-any? #{["BobCorp"]} (api-values (:id field-a))))
          (is (not-any? #{["AliceCorp"]} (api-values (:id field-b))))
          (is (nil? (:values_source_field_id (field "tenant_a" "customers" "name"))))
          (is (nil? (:values_source_field_id (field "tenant_b" "customers" "name")))))))))

(deftest canonical-drop-promotion-test
  (one-off-dbs/with-blank-db
    (doseq [n [18 19 20]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (let [old-canonical (field "PUBLIC" "shard_20" "category")]
      (testing "a Member Field shows the FieldValues of the Canonical Field"
        (is (= [["a"] ["b"]] (api-values (:id (field "PUBLIC" "shard_19" "category")))))
        (is (= ["a" "b"] (field-values (:id old-canonical))))
        (is (nil? (field-values (:id (field "PUBLIC" "shard_19" "category"))))))
      (exec! "DROP TABLE \"shard_20\";")
      (let [queries       (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                                  (analyze/analyze-db! (mt/id))))
            new-canonical (field "PUBLIC" "shard_19" "category")
            member        (field "PUBLIC" "shard_18" "category")]
        (testing "no warehouse query runs"
          (is (= [] queries)))
        (testing "shard_19 is the Canonical Table"
          (is (=? [{:canonical_table_id (table-id "PUBLIC" "shard_19") :member_count 2}]
                  (t2/select :model/TableConformanceGroup :db_id (mt/id)))))
        (testing "it takes the fingerprint and the FieldValues of the old Canonical Field"
          (is (= (:fingerprint old-canonical) (:fingerprint new-canonical)))
          (is (some? (:fingerprint new-canonical)))
          (is (nil? (:canonical_field_id new-canonical)))
          (is (nil? (:values_source_field_id new-canonical)))
          (is (= ["a" "b"] (field-values (:id new-canonical)))))
        (testing "the remaining Member Field points to it"
          (is (=? {:canonical_field_id (:id new-canonical) :values_source_field_id (:id new-canonical)}
                  member)))
        (testing "a group with one Table left is deleted, and the Table keeps the analysis"
          (exec! "DROP TABLE \"shard_19\";")
          (is (= [] (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                            (analyze/analyze-db! (mt/id))))))
          (is (= [] (t2/select :model/TableConformanceGroup :db_id (mt/id))))
          (is (=? {:canonical_field_id     nil
                   :values_source_field_id nil
                   :fingerprint            (:fingerprint old-canonical)}
                  (field "PUBLIC" "shard_18" "category")))
          (is (nil? (t2/select-one-fn :conformance_group_id :model/Table :id (table-id "PUBLIC" "shard_18"))))
          (is (= ["a" "b"] (field-values (:id (field "PUBLIC" "shard_18" "category"))))))))))

(deftest admin-override-test
  (one-off-dbs/with-blank-db
    (doseq [n [1 2 3]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (let [member (field "PUBLIC" "shard_01" "category")]
      (is (false? (:is_customized member)))
      (is (some? (:values_source_field_id member)))
      (mt/user-http-request :crowberto :put 200 (str "field/" (:id member)) {:semantic_type "type/Company"})
      (testing "the edit marks the Field as customized, and it stops showing the FieldValues of the Canonical Field"
        (is (=? {:is_customized true :semantic_type :type/Company :values_source_field_id nil}
                (t2/select-one :model/Field :id (:id member)))))
      (sync/sync-database! (mt/id))
      (testing "sync does not overwrite the edit"
        (is (=? {:is_customized          true
                 :semantic_type          :type/Company
                 :values_source_field_id nil
                 ;; the fingerprint is still shared
                 :canonical_field_id     (:id (field "PUBLIC" "shard_03" "category"))}
                (t2/select-one :model/Field :id (:id member)))))
      (testing "the other Member Fields are not customized"
        (is (false? (:is_customized (field "PUBLIC" "shard_02" "category"))))))))

(deftest schema-drift-test
  (one-off-dbs/with-blank-db
    (doseq [n [1 2 3]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (testing "ALTER TABLE on a Member Table: the Table leaves the group and analysis fingerprints only that Table"
      (exec! "ALTER TABLE \"shard_01\" ADD COLUMN \"extra\" VARCHAR;")
      (let [queries (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                            (analyze/analyze-db! (mt/id))))]
        (is (= 1 (count queries)))
        (is (str/includes? (first queries) "shard_01"))
        (is (=? {:canonical_field_id nil :values_source_field_id nil :fingerprint some?}
                (field "PUBLIC" "shard_01" "category")))
        (is (nil? (t2/select-one-fn :conformance_group_id :model/Table :id (table-id "PUBLIC" "shard_01"))))
        (is (=? [{:member_count 2}] (t2/select :model/TableConformanceGroup :db_id (mt/id))))))))

(deftest shard-union-scan-test
  (one-off-dbs/with-blank-db
    (create-shard! (shard-name 1) "from-1")
    (create-shard! (shard-name 2) "from-2")
    (create-shard! (shard-name 3) "from-3")
    (create-shard! (shard-name 4) "from-4")
    (sync/sync-database! (mt/id))
    (let [canonical (field "PUBLIC" "shard_04" "category")
          member    (field "PUBLIC" "shard_01" "category")]
      (testing "the first read of a Member Field creates the FieldValues of the Canonical Field"
        (is (= [["from-4"]] (api-values (:id member))))
        (is (nil? (field-values (:id member)))))
      (testing "the scan stores the union of the values of the 3 newest shards on the Canonical Field"
        (sync.field-values/update-field-values! (mt/id))
        (is (= ["from-2" "from-3" "from-4"] (field-values (:id canonical))))
        (is (nil? (field-values (:id member))))
        (is (= [["from-2"] ["from-3"] ["from-4"]] (api-values (:id member))))))))

(deftest attach-new-table-test
  (one-off-dbs/with-blank-db
    (doseq [n [1 2]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (create-shard! (shard-name 3) "a" "b")
    (let [database  (driver.u/lib-database (mt/id))
          table     (sync-tables/create-or-reactivate-table! database {:name "shard_03" :schema "PUBLIC"})
          queries   (warehouse-queries #(sync/sync-new-table! table))
          canonical (field "PUBLIC" "shard_02" "category")]
      (testing "a new Table that fits a group is attached with no warehouse query"
        (is (= [] queries))
        (is (=? {:canonical_field_id     (:id canonical)
                 :values_source_field_id (:id canonical)
                 :has_field_values       (:has_field_values canonical)}
                (field "PUBLIC" "shard_03" "category")))
        (is (=? [{:member_count 3 :canonical_table_id (table-id "PUBLIC" "shard_02")}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id)))))
      (testing "the stored Canonical Table stays at the next full sync, which runs no query"
        (is (= [] (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                          (analyze/analyze-db! (mt/id))))))
        (is (=? [{:member_count 3 :canonical_table_id (table-id "PUBLIC" "shard_02")}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id))))))
    (testing "a new Table that fits no group is analyzed as before"
      (exec! "CREATE TABLE \"other\" (\"id\" INTEGER, \"label\" VARCHAR);"
             "INSERT INTO \"other\" (\"id\", \"label\") VALUES (1, 'x');")
      (let [table   (sync-tables/create-or-reactivate-table! (driver.u/lib-database (mt/id))
                                                             {:name "other" :schema "PUBLIC"})
            queries (warehouse-queries #(sync/sync-new-table! table))]
        (is (= 1 (count queries)))
        (is (some? (:fingerprint (field "PUBLIC" "other" "label"))))))))
