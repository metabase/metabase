(ns metabase-enterprise.conformance-sync.core-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.conformance-sync.core :as conformance]
   [metabase-enterprise.conformance-sync.test-util :as tu]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.core :as sync]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.test :as mt]
   [metabase.warehouse-schema.models.table-close-rule :as table-close-rule]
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
    (are [table-name template] (= template (get (conformance/name-templates [table-name]) table-name))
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
  (testing "a word that differs between names is never a placeholder, however many names there are"
    (let [table-names (map #(str "dim_" %) ["color" "size" "brand" "region" "channel" "segment" "status"])]
      (is (= (zipmap table-names table-names)
             (conformance/name-templates table-names))))
    (is (= #{"a_orders" "b_orders"}
           (set (vals (conformance/name-templates ["a_orders" "b_orders"]))))))
  (testing "template-matches?"
    (is (conformance/template-matches? "events_{DATE}" "events_2026_12_31"))
    (is (conformance/template-matches? "shard_{NUM}" "shard_21"))
    (is (not (conformance/template-matches? "shard_{NUM}" "shard_x")))
    (is (not (conformance/template-matches? "events_{DATE}" "orders_2026_12_31")))))

(deftest name-template-long-number-test
  (testing "a numbered sequence keeps one {NUM} template past 7 digits"
    (is (= {"batch_9999999" "batch_{NUM}" "batch_10000000" "batch_{NUM}"}
           (conformance/name-templates ["batch_9999999" "batch_10000000"]))))
  (testing "8-digit numbers that are not dates have an ordered parameter"
    (let [templates (conformance/name-templates ["batch_20000001" "batch_20000002"])]
      (is (= "NUM" (conformance/ordered-parameter (templates "batch_20000001")))))))

(defn- plan
  "[[conformance/plan-groups]] of Tables given as `[id schema name sig]`, all visible."
  ([tables] (plan tables {}))
  ([tables key->stored-canonical]
   (-> (conformance/plan-groups (for [[id schema table-name sig] tables]
                                  {:id id :schema schema :name table-name :sig sig :visible? true})
                                key->stored-canonical)
       (dissoc :closed))))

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

(defn- create-shard!
  "Create the Table `table-name` (`id`, `name`, `category`) with one row for each of `categories`."
  [table-name & categories]
  (tu/exec! (format "CREATE TABLE %s (\"id\" INTEGER, \"name\" VARCHAR, \"category\" VARCHAR);" table-name))
  (doseq [[i category] (map-indexed vector categories)]
    (tu/exec! (format "INSERT INTO %s (\"id\", \"name\", \"category\") VALUES (%d, 'name %d', '%s');"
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

(defn- shard-name [n]
  (format "\"shard_%02d\"" n))

(deftest fingerprint-reduction-test
  (tu/with-blank-db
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
                  :canonical_table_id (tu/table-id "PUBLIC" "shard_20")}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id)))))
      (let [canonical (tu/field "PUBLIC" "shard_20" "category")
            member    (tu/field "PUBLIC" "shard_01" "category")]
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
          (is (= (:id canonical) (:canonical_field_id (tu/field "PUBLIC" "shard_01" "category")))))))))

(deftest tenant-isolation-security-test
  (tu/with-blank-db
    (tu/exec! "CREATE SCHEMA \"tenant_a\";"
              "CREATE SCHEMA \"tenant_b\";"
              "CREATE TABLE \"tenant_a\".\"customers\" (\"id\" INTEGER, \"name\" VARCHAR);"
              "CREATE TABLE \"tenant_b\".\"customers\" (\"id\" INTEGER, \"name\" VARCHAR);"
              "INSERT INTO \"tenant_a\".\"customers\" (\"id\", \"name\") VALUES (1, 'AliceCorp');"
              "INSERT INTO \"tenant_b\".\"customers\" (\"id\", \"name\") VALUES (1, 'BobCorp');")
    (let [queries (warehouse-queries #(sync/sync-database! (mt/id)))
          field-a (tu/field "tenant_a" "customers" "name")
          field-b (tu/field "tenant_b" "customers" "name")]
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
        (is (= [["AliceCorp"]] (tu/api-values (:id field-a))))
        (is (= [["BobCorp"]] (tu/api-values (:id field-b))))
        (sync.field-values/update-field-values! (mt/id))
        (is (= [["AliceCorp"]] (tu/api-values (:id field-a))))
        (is (= [["BobCorp"]] (tu/api-values (:id field-b))))
        (is (= ["AliceCorp"] (tu/field-values (:id field-a))))
        (is (= ["BobCorp"] (tu/field-values (:id field-b))))
        (testing "after another full sync too"
          (sync/sync-database! (mt/id))
          (is (not-any? #{["BobCorp"]} (tu/api-values (:id field-a))))
          (is (not-any? #{["AliceCorp"]} (tu/api-values (:id field-b))))
          (is (nil? (:values_source_field_id (tu/field "tenant_a" "customers" "name"))))
          (is (nil? (:values_source_field_id (tu/field "tenant_b" "customers" "name")))))))))

(deftest canonical-drop-promotion-test
  (tu/with-blank-db
    (doseq [n [18 19 20]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (let [old-canonical (tu/field "PUBLIC" "shard_20" "category")]
      (testing "a Member Field shows the FieldValues of the Canonical Field"
        (is (= [["a"] ["b"]] (tu/api-values (:id (tu/field "PUBLIC" "shard_19" "category")))))
        (is (= ["a" "b"] (tu/field-values (:id old-canonical))))
        (is (nil? (tu/field-values (:id (tu/field "PUBLIC" "shard_19" "category"))))))
      (tu/exec! "DROP TABLE \"shard_20\";")
      (let [queries       (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                                  (analyze/analyze-db! (mt/id))))
            new-canonical (tu/field "PUBLIC" "shard_19" "category")
            member        (tu/field "PUBLIC" "shard_18" "category")]
        (testing "no warehouse query runs"
          (is (= [] queries)))
        (testing "shard_19 is the Canonical Table"
          (is (=? [{:canonical_table_id (tu/table-id "PUBLIC" "shard_19") :member_count 2}]
                  (t2/select :model/TableConformanceGroup :db_id (mt/id)))))
        (testing "it takes the fingerprint and the FieldValues of the old Canonical Field"
          (is (= (:fingerprint old-canonical) (:fingerprint new-canonical)))
          (is (some? (:fingerprint new-canonical)))
          (is (nil? (:canonical_field_id new-canonical)))
          (is (nil? (:values_source_field_id new-canonical)))
          (is (= ["a" "b"] (tu/field-values (:id new-canonical)))))
        (testing "the remaining Member Field points to it"
          (is (=? {:canonical_field_id (:id new-canonical) :values_source_field_id (:id new-canonical)}
                  member)))
        (testing "a group with one Table left is deleted, and the Table keeps the analysis"
          (tu/exec! "DROP TABLE \"shard_19\";")
          (is (= [] (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                            (analyze/analyze-db! (mt/id))))))
          (is (= [] (t2/select :model/TableConformanceGroup :db_id (mt/id))))
          (is (=? {:canonical_field_id     nil
                   :values_source_field_id nil
                   :fingerprint            (:fingerprint old-canonical)}
                  (tu/field "PUBLIC" "shard_18" "category")))
          (is (nil? (t2/select-one-fn :conformance_group_id :model/Table :id (tu/table-id "PUBLIC" "shard_18"))))
          (is (= ["a" "b"] (tu/field-values (:id (tu/field "PUBLIC" "shard_18" "category"))))))))))

(deftest admin-override-test
  (tu/with-blank-db
    (doseq [n [1 2 3]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (let [member (tu/field "PUBLIC" "shard_01" "category")]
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
                 :canonical_field_id     (:id (tu/field "PUBLIC" "shard_03" "category"))}
                (t2/select-one :model/Field :id (:id member)))))
      (testing "the other Member Fields are not customized"
        (is (false? (:is_customized (tu/field "PUBLIC" "shard_02" "category"))))))))

(deftest long-name-template-test
  (tu/with-blank-db
    (let [long-name (apply str (repeat 240 "x"))]
      (doseq [suffix ["_1_2_3_4" "_5_6_7_8"]]
        (create-shard! (format "\"%s%s\"" long-name suffix) "a"))
      (doseq [day [1 2]]
        (create-shard! (format "\"events_2026_11_%02d\"" day) "a"))
      (sync-metadata/sync-db-metadata! (mt/id))
      (testing "a pair of Tables whose Name Template is longer than the Table names does not stop other groups"
        (is (=? [{:name_template "events_{DATE}" :member_count 2}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id) :name_template "events_{DATE}")))))))

(deftest schema-drift-test
  (tu/with-blank-db
    (doseq [n [1 2 3]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (testing "ALTER TABLE on a Member Table: the Table leaves the group and analysis fingerprints only that Table"
      (tu/exec! "ALTER TABLE \"shard_01\" ADD COLUMN \"extra\" VARCHAR;")
      (let [queries (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                            (analyze/analyze-db! (mt/id))))]
        (is (= 1 (count queries)))
        (is (str/includes? (first queries) "shard_01"))
        (is (=? {:canonical_field_id nil :values_source_field_id nil :fingerprint some?}
                (tu/field "PUBLIC" "shard_01" "category")))
        (is (nil? (t2/select-one-fn :conformance_group_id :model/Table :id (tu/table-id "PUBLIC" "shard_01"))))
        (is (=? [{:member_count 2}] (t2/select :model/TableConformanceGroup :db_id (mt/id))))))))

(deftest shard-union-scan-test
  (tu/with-blank-db
    (create-shard! (shard-name 1) "from-1")
    (create-shard! (shard-name 2) "from-2")
    (create-shard! (shard-name 3) "from-3")
    (create-shard! (shard-name 4) "from-4")
    (sync/sync-database! (mt/id))
    (let [canonical (tu/field "PUBLIC" "shard_04" "category")
          member    (tu/field "PUBLIC" "shard_01" "category")]
      (testing "the first read of a Member Field creates the FieldValues of the Canonical Field"
        (is (= [["from-4"]] (tu/api-values (:id member))))
        (is (nil? (tu/field-values (:id member)))))
      (testing "the scan stores the union of the values of the 3 newest shards on the Canonical Field"
        (sync.field-values/update-field-values! (mt/id))
        (is (= ["from-2" "from-3" "from-4"] (tu/field-values (:id canonical))))
        (is (nil? (tu/field-values (:id member))))
        (is (= [["from-2"] ["from-3"] ["from-4"]] (tu/api-values (:id member))))))))

(deftest attach-new-table-test
  (tu/with-blank-db
    (doseq [n [1 2]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (create-shard! (shard-name 3) "a" "b")
    (let [database  (driver.u/lib-database (mt/id))
          table     (sync-tables/create-or-reactivate-table! database {:name "shard_03" :schema "PUBLIC"})
          queries   (warehouse-queries #(sync/sync-new-table! table))
          canonical (tu/field "PUBLIC" "shard_02" "category")]
      (testing "a new Table that fits a group is attached with no warehouse query"
        (is (= [] queries))
        (is (=? {:canonical_field_id     (:id canonical)
                 :values_source_field_id (:id canonical)
                 :has_field_values       (:has_field_values canonical)}
                (tu/field "PUBLIC" "shard_03" "category")))
        (is (=? [{:member_count 3 :canonical_table_id (tu/table-id "PUBLIC" "shard_02")}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id)))))
      (testing "the stored Canonical Table stays at the next full sync, which runs no query"
        (is (= [] (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                          (analyze/analyze-db! (mt/id))))))
        (is (=? [{:member_count 3 :canonical_table_id (tu/table-id "PUBLIC" "shard_02")}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id))))))
    (testing "a new Table that fits no group is analyzed as before"
      (tu/exec! "CREATE TABLE \"other\" (\"id\" INTEGER, \"label\" VARCHAR);"
                "INSERT INTO \"other\" (\"id\", \"label\") VALUES (1, 'x');")
      (let [table   (sync-tables/create-or-reactivate-table! (driver.u/lib-database (mt/id))
                                                             {:name "other" :schema "PUBLIC"})
            queries (warehouse-queries #(sync/sync-new-table! table))]
        (is (= 1 (count queries)))
        (is (some? (:fingerprint (tu/field "PUBLIC" "other" "label"))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 Shared Fields                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- create-tenant-orders!
  "Create the schema `tenant` with an `orders` Table of one row."
  [tenant status customer]
  (tu/exec! (format "CREATE SCHEMA \"%s\";" tenant)
            (format "CREATE TABLE \"%s\".\"orders\" (\"id\" INTEGER, \"status\" VARCHAR, \"customer\" VARCHAR);" tenant)
            (format "INSERT INTO \"%s\".\"orders\" (\"id\", \"status\", \"customer\") VALUES (1, '%s', '%s');"
                    tenant status customer)))

(defn- update-field! [user status field-id body]
  (mt/user-http-request user :put status (str "field/" field-id) body))

(deftest axis-test
  (tu/with-blank-db
    (create-tenant-orders! "tenant_a" "paid" "AliceCorp")
    (create-tenant-orders! "tenant_b" "pending" "BobCorp")
    (doseq [n [19 20]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (is (= {"CROSS_SCHEMA" "SHARD" "INTRA_SCHEMA" "PARTITION"}
           (t2/select-fn->fn :schema_scope :axis :model/TableConformanceGroup :db_id (mt/id))))))

(deftest shared-field-test
  (tu/with-blank-db
    (create-tenant-orders! "tenant_a" "paid" "AliceCorp")
    (create-tenant-orders! "tenant_b" "pending" "BobCorp")
    (create-tenant-orders! "tenant_c" "void" "CarolCorp")
    (sync/sync-database! (mt/id))
    (let [status   (fn [tenant] (tu/field tenant "orders" "status"))
          customer (fn [tenant] (tu/field tenant "orders" "customer"))
          a-id     (:id (status "tenant_a"))]
      (testing "a user who cannot manage the metadata of every Table of the group cannot mark the Field"
        (update-field! :rasta 403 (:id (status "tenant_b")) {:is_shared true})
        (is (false? (:is_shared (status "tenant_b")))))
      (testing "a mark on a Member Field marks the Fields of all the Tables of the group"
        (is (=? {:is_shared true} (update-field! :crowberto 200 (:id (status "tenant_b")) {:is_shared true})))
        (is (=? {:is_shared true :values_source_field_id nil} (status "tenant_a")))
        (is (=? {:is_shared true :values_source_field_id a-id} (status "tenant_b")))
        (is (=? {:is_shared true :values_source_field_id a-id} (status "tenant_c"))))
      (testing "the Table response names the SHARD group, for the data model page"
        (is (=? {:conformance_group {:axis         "SHARD"
                                     :member_count 3
                                     :tenant_group {:member_count       3
                                                    :canonical_table_id (tu/table-id "tenant_a" "orders")}}}
                (mt/user-http-request :crowberto :get 200
                                      (format "table/%d/query_metadata" (tu/table-id "tenant_b" "orders"))))))
      (testing "the other Fields of the Tables stay Per-Table Fields"
        (doseq [tenant ["tenant_a" "tenant_b" "tenant_c"]]
          (is (=? {:is_shared false :values_source_field_id nil} (customer tenant)))))
      (testing "the first read of a Member Field stores the values of the Canonical Table only"
        (is (= [["paid"]] (tu/api-values (:id (status "tenant_c")))))
        (is (= [["AliceCorp"]] (tu/api-values (:id (customer "tenant_a")))))
        (is (= [["BobCorp"]] (tu/api-values (:id (customer "tenant_b"))))))
      (testing "the scan stores the values of the three schemas on the Canonical Field"
        (sync.field-values/update-field-values! (mt/id))
        (is (= ["paid" "pending" "void"] (tu/field-values a-id)))
        (is (nil? (tu/field-values (:id (status "tenant_c")))))
        (testing "and a Member Field shows them with no warehouse query"
          (is (= [] (warehouse-queries
                     #(is (= [["paid"] ["pending"] ["void"]] (tu/api-values (:id (status "tenant_c")))))))))
        (testing "and the Per-Table Fields keep the values of their own schema"
          (is (= ["AliceCorp"] (tu/field-values (:id (customer "tenant_a")))))
          (is (= [["BobCorp"]] (tu/api-values (:id (customer "tenant_b")))))
          (is (= ["BobCorp"] (tu/field-values (:id (customer "tenant_b")))))))
      (testing "a change of the presentation of one Field changes all of them, and none is customized"
        (update-field! :crowberto 200 (:id (status "tenant_c")) {:display_name "Order status"
                                                                 :settings     {:view_as "link"}})
        (doseq [tenant ["tenant_a" "tenant_b" "tenant_c"]]
          (is (=? {:display_name           "Order status"
                   :settings               {:view_as "link"}
                   :is_customized          false
                   :is_shared              true
                   :values_source_field_id (when (not= "tenant_a" tenant) a-id)}
                  (status tenant)))))
      (testing "a full sync keeps the marks and the presentation"
        (sync/sync-database! (mt/id))
        (is (=? {:is_shared true :values_source_field_id a-id :display_name "Order status"} (status "tenant_b")))
        (is (=? {:is_shared false :values_source_field_id nil} (customer "tenant_b"))))
      (testing "a new Table of the group takes the mark and the presentation with no warehouse query"
        (create-tenant-orders! "tenant_d" "refunded" "DaveCorp")
        (is (= [] (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                          (analyze/analyze-db! (mt/id))))))
        (is (=? {:is_shared true :values_source_field_id a-id :display_name "Order status" :is_customized false}
                (status "tenant_d")))
        (is (=? {:is_shared false :values_source_field_id nil} (customer "tenant_d"))))
      (testing "when the Canonical Table is dropped, the next one holds the Shared Field"
        (tu/exec! "DROP TABLE \"tenant_a\".\"orders\";")
        (sync-metadata/sync-db-metadata! (mt/id))
        (let [b-id (:id (status "tenant_b"))]
          (is (=? {:is_shared true :values_source_field_id nil} (status "tenant_b")))
          (is (=? {:is_shared true :values_source_field_id b-id} (status "tenant_c")))
          (is (= ["paid" "pending" "void"] (tu/field-values b-id)))
          (testing "and the Per-Table Fields still share nothing"
            (is (=? {:is_shared false :values_source_field_id nil} (customer "tenant_c"))))))
      (testing "without the mark, each Field has its own values again"
        (update-field! :crowberto 200 (:id (status "tenant_c")) {:is_shared false})
        (doseq [tenant ["tenant_b" "tenant_c" "tenant_d"]]
          (is (=? {:is_shared false :values_source_field_id nil} (status tenant))))
        (is (= [["void"]] (tu/api-values (:id (status "tenant_c")))))))))

(deftest shared-field-needs-shard-group-test
  (tu/with-blank-db
    (doseq [n [19 20]]
      (create-shard! (shard-name n) "a" "b"))
    (tu/exec! "CREATE TABLE \"plans\" (\"id\" INTEGER, \"name\" VARCHAR);")
    (sync/sync-database! (mt/id))
    (testing "a Field of a Table in no group"
      (update-field! :crowberto 400 (:id (tu/field "PUBLIC" "plans" "name")) {:is_shared true}))
    (testing "a Field of a PARTITION group, whose Tables share everything already"
      (update-field! :crowberto 400 (:id (tu/field "PUBLIC" "shard_19" "category")) {:is_shared true})
      (is (false? (:is_shared (tu/field "PUBLIC" "shard_19" "category")))))))

(deftest shared-field-attach-new-table-test
  (tu/with-blank-db
    (create-tenant-orders! "tenant_a" "paid" "AliceCorp")
    (create-tenant-orders! "tenant_b" "pending" "BobCorp")
    (sync/sync-database! (mt/id))
    (update-field! :crowberto 200 (:id (tu/field "tenant_a" "orders" "status")) {:is_shared true :display_name "Order status"})
    (create-tenant-orders! "tenant_c" "void" "CarolCorp")
    (let [database (driver.u/lib-database (mt/id))
          table    (sync-tables/create-or-reactivate-table! database {:name "orders" :schema "tenant_c"})]
      (is (= [] (warehouse-queries #(sync/sync-new-table! table))))
      (is (=? {:is_shared              true
               :values_source_field_id (:id (tu/field "tenant_a" "orders" "status"))
               :display_name           "Order status"}
              (tu/field "tenant_c" "orders" "status")))
      (is (=? {:is_shared false :values_source_field_id nil} (tu/field "tenant_c" "orders" "customer"))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 Closed Tables                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest ordered-parameter-test
  (are [template kind] (= kind (conformance/ordered-parameter template))
    "events_{DATE}"         "DATE"
    "sales_{YYYY_MM}"       "YYYY_MM"
    "shard_{NUM}"           "NUM"
    "{NUM}_shard"           "NUM"
    "upload_{HEX}"          nil
    "events_{DATE}_{NUM}"   nil
    "orders"                nil
    ;; a declared pattern with {KEY} has no order, so no close rule
    "orders_{KEY}"          nil))

(deftest parameter-value-test
  (testing "dates in the forms the masks accept"
    (are [table-name] (= (java.time.LocalDate/of 2026 11 30) (conformance/parameter-value "events_{DATE}" table-name))
      "events_2026_11_30"
      "events_2026-11-30"
      "events_20261130"))
  (testing "a date that does not exist gives nil"
    (is (nil? (conformance/parameter-value "events_{DATE}" "events_2026_02_30"))))
  (testing "year-months"
    (is (= (java.time.YearMonth/of 2026 11) (conformance/parameter-value "sales_{YYYY_MM}" "sales_2026_11")))
    (is (= (java.time.YearMonth/of 2026 1) (conformance/parameter-value "sales_{YYYY_MM}" "sales_2026-01"))))
  (testing "numbers, also with leading zeros and past the range of a long"
    (is (= 7 (int (conformance/parameter-value "shard_{NUM}" "shard_007"))))
    (is (= (biginteger "123456789012345678901234567890")
           (conformance/parameter-value "shard_{NUM}" "shard_123456789012345678901234567890"))))
  (testing "a name that does not fit, or a template with no ordered parameter"
    (is (nil? (conformance/parameter-value "shard_{NUM}" "orders_1")))
    (is (nil? (conformance/parameter-value "upload_{HEX}" "upload_deadbeef1")))))

(defn- open-names
  "The names among `table-names` that [[conformance/open-table-ids]] keeps open under `rule` on `today`."
  [rule template table-names today]
  (let [tables (map-indexed (fn [i table-name] {:id i :name table-name}) table-names)
        open   (conformance/open-table-ids rule template tables today)]
    (set (keep (fn [{:keys [id name]}] (when (open id) name)) tables))))

(deftest open-table-ids-test
  (let [today (java.time.LocalDate/of 2026 11 29)
        days  ["events_2026_11_20" "events_2026_11_21" "events_2026_11_22" "events_2026_11_29" "events_2026_12_01"]]
    (testing "LAST_N on {DATE}: the N newest dates"
      (is (= #{"events_2026_11_29" "events_2026_12_01"}
             (open-names {:mode "LAST_N" :value 2} "events_{DATE}" days today))))
    (testing "LAST_N counts distinct values, and keeps open a Table whose name gives no value"
      (is (= #{"events_2026_12_01" "events_2026_02_30"}
             (open-names {:mode "LAST_N" :value 1} "events_{DATE}" ["events_2026_11_20" "events_2026_12_01" "events_2026_02_30"]
                         today))))
    (testing "LAST_N larger than the number of Tables keeps all open"
      (is (= (set days) (open-names {:mode "LAST_N" :value 10} "events_{DATE}" days today))))
    (testing "LOOKBACK on {DATE}: on or after today minus N days, UTC"
      (is (= #{"events_2026_11_22" "events_2026_11_29" "events_2026_12_01"}
             (open-names {:mode "LOOKBACK" :value 7} "events_{DATE}" days today)))
      (is (= #{"events_2026_11_29" "events_2026_12_01"}
             (open-names {:mode "LOOKBACK" :value 1} "events_{DATE}" days today))))
    (testing "LAST_N and LOOKBACK on {YYYY_MM}: months"
      (let [months ["sales_2026_07" "sales_2026_08" "sales_2026_09" "sales_2026_10" "sales_2026_11"]]
        (is (= #{"sales_2026_10" "sales_2026_11"} (open-names {:mode "LAST_N" :value 2} "sales_{YYYY_MM}" months today)))
        (is (= #{"sales_2026_09" "sales_2026_10" "sales_2026_11"}
               (open-names {:mode "LOOKBACK" :value 2} "sales_{YYYY_MM}" months today)))))
    (testing "LAST_N on {NUM}: numeric order, not name order"
      (is (= #{"shard_10" "shard_9"}
             (open-names {:mode "LAST_N" :value 2} "shard_{NUM}" ["shard_1" "shard_2" "shard_9" "shard_10"] today))))
    (testing "LOOKBACK is invalid on {NUM}: all Tables stay open"
      (is (= #{"shard_1" "shard_2"}
             (open-names {:mode "LOOKBACK" :value 1} "shard_{NUM}" ["shard_1" "shard_2"] today))))
    (testing "no rule, or a template with no ordered parameter: all Tables stay open"
      (is (= (set days) (open-names nil "events_{DATE}" days today)))
      (is (= #{"a_orders" "b_orders"}
             (open-names {:mode "LAST_N" :value 1} "upload_{HEX}" ["a_orders" "b_orders"] today))))))

(deftest plan-groups-elects-an-open-table-test
  (let [tables    (for [n (range 1 5)] {:id n :schema "public" :name (format "shard_%02d" n) :sig "sig-a" :visible? true})
        k         (:group_key (first (:groups (conformance/plan-groups tables {}))))
        closed-fn (fn [_template group-tables] (into #{} (comp (map :id) (filter #{2 4})) group-tables))]
    (testing "the stored Canonical Table stays while it is open"
      (is (=? {:closed #{2 4} :groups [{:canonical_table_id 3}]}
              (conformance/plan-groups tables {k 3} closed-fn))))
    (testing "a closed stored Canonical Table gives way to the newest open Table"
      (is (=? {:groups [{:canonical_table_id 3}]}
              (conformance/plan-groups tables {k 4} closed-fn))))
    (testing "when every Table is closed, the stored Canonical Table stays"
      (is (=? {:groups [{:canonical_table_id 2}]}
              (conformance/plan-groups tables {k 2} (fn [_ ts] (set (map :id ts)))))))))

(deftest last-n-counts-every-column-version-test
  (testing "LAST_N 3 keeps 3 Tables of a Name Template open when a column is added to the newest partitions"
    (let [tables     (for [day (range 1 14)]
                       {:id day :schema "public" :name (format "events_2026_11_%02d" day)
                        :sig (if (<= day 10) "sig-a" "sig-b") :visible? true})
          closed-ids (#'conformance/closed-ids-fn {"events_{DATE}" {:mode "LAST_N" :value 3}}
                                                  (java.time.LocalDate/of 2026 11 30))
          {:keys [closed]} (conformance/plan-groups tables {} closed-ids)]
      (is (= #{11 12 13} (into #{} (comp (map :id) (remove closed)) tables))))))

(defn- set-close-rule!
  "Store the close rule `mode` `value` for `template` in the one-off database, or delete it when `mode` is nil."
  [template mode value]
  (let [stored (t2/select-one :model/TableCloseRule :db_id (mt/id) :name_template template)]
    (cond
      (nil? mode) (when stored (table-close-rule/delete-table-close-rules! [(:id stored)]))
      stored      (table-close-rule/update-table-close-rules! [{:id (:id stored) :mode mode :value value}])
      :else       (table-close-rule/create-table-close-rules! [{:db_id (mt/id) :name_template template
                                                                :mode mode :value value}]))))

(defn- closed-names
  "The names of the closed Tables of the one-off database."
  []
  (or (t2/select-fn-set :name :model/Table :db_id (mt/id) :closed_at [:not= nil]) #{}))

(defn- full-sync-queries!
  "Run metadata sync, analysis and the FieldValues scan, and return the warehouse queries they ran."
  []
  (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                          (analyze/analyze-db! (mt/id))
                          (sync.field-values/update-field-values! (mt/id)))))

(deftest close-tables-test
  (tu/with-blank-db
    (doseq [n (range 1 5)]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (set-close-rule! "shard_{NUM}" "LAST_N" 2)
    (testing "the sync that closes a Table reads its metadata one last time, then sets closed_at"
      (doseq [n (range 1 5)]
        (tu/exec! (format "ALTER TABLE %s ADD COLUMN \"extra\" VARCHAR;" (shard-name n))))
      (sync/sync-database! (mt/id))
      (is (= #{"shard_01" "shard_02"} (closed-names)))
      (is (some? (tu/field "PUBLIC" "shard_01" "extra")))
      (testing "the closed Tables stay in the group, and the Canonical Table is open"
        (is (=? [{:member_count 4 :canonical_table_id (tu/table-id "PUBLIC" "shard_04")}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id))))
        (is (= (:id (tu/field "PUBLIC" "shard_04" "extra")) (:canonical_field_id (tu/field "PUBLIC" "shard_01" "extra"))))))
    (testing "a later sync does not read a closed Table"
      (let [closed-at (t2/select-one-fn :closed_at :model/Table :id (tu/table-id "PUBLIC" "shard_01"))]
        (tu/exec! "ALTER TABLE \"shard_01\" ADD COLUMN \"late\" VARCHAR;"
                  "INSERT INTO \"shard_01\" (\"id\", \"name\", \"category\") VALUES (9, 'name 9', 'z');")
        (let [queries (full-sync-queries!)]
          (is (not-any? #(or (str/includes? % "shard_01") (str/includes? % "shard_02")) queries)))
        (is (nil? (tu/field "PUBLIC" "shard_01" "late")))
        (is (= closed-at (t2/select-one-fn :closed_at :model/Table :id (tu/table-id "PUBLIC" "shard_01"))))
        (is (= #{"shard_01" "shard_02"} (closed-names)))))
    (testing "GET /api/database/:id/schema/:schema carries closed_at"
      (is (=? {"shard_01" some? "shard_04" nil?}
              (into {} (map (juxt :name :closed_at))
                    (mt/user-http-request :crowberto :get 200 (format "database/%d/schema/PUBLIC" (mt/id)))))))
    (testing "a manual sync of one Table reads a closed Table"
      (sync/sync-table! (t2/select-one :model/Table :id (tu/table-id "PUBLIC" "shard_01")))
      (is (some? (tu/field "PUBLIC" "shard_01" "late"))))))

(deftest closed-canonical-table-moves-test
  (tu/with-blank-db
    (doseq [n [1 2]]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (create-shard! (shard-name 3) "a" "b")
    (sync/sync-database! (mt/id))
    (let [old-canonical (tu/field "PUBLIC" "shard_02" "category")]
      (is (=? [{:canonical_table_id (tu/table-id "PUBLIC" "shard_02")}]
              (t2/select :model/TableConformanceGroup :db_id (mt/id))))
      (set-close-rule! "shard_{NUM}" "LAST_N" 1)
      (testing "when the Canonical Table closes, the newest open Table is elected with no warehouse query"
        (is (= [] (warehouse-queries #(do (sync-metadata/sync-db-metadata! (mt/id))
                                          (analyze/analyze-db! (mt/id))))))
        (is (= #{"shard_01" "shard_02"} (closed-names)))
        (is (=? [{:canonical_table_id (tu/table-id "PUBLIC" "shard_03")}]
                (t2/select :model/TableConformanceGroup :db_id (mt/id))))
        (is (=? {:canonical_field_id nil :fingerprint (:fingerprint old-canonical)}
                (tu/field "PUBLIC" "shard_03" "category")))
        (is (= (:id (tu/field "PUBLIC" "shard_03" "category"))
               (:canonical_field_id (tu/field "PUBLIC" "shard_02" "category"))))))))

(deftest reopen-tables-test
  (tu/with-blank-db
    (doseq [n (range 1 5)]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (set-close-rule! "shard_{NUM}" "LAST_N" 1)
    (sync-metadata/sync-db-metadata! (mt/id))
    (is (= #{"shard_01" "shard_02" "shard_03"} (closed-names)))
    (testing "a wider rule opens Tables at the next sync"
      (set-close-rule! "shard_{NUM}" "LAST_N" 3)
      (is (= #{"shard_01" "shard_02" "shard_03"} (closed-names)))
      (sync-metadata/sync-db-metadata! (mt/id))
      (is (= #{"shard_01"} (closed-names))))
    (testing "without the rule, all Tables open at the next sync"
      (set-close-rule! "shard_{NUM}" nil nil)
      (sync-metadata/sync-db-metadata! (mt/id))
      (is (= #{} (closed-names))))
    (testing "a reopened Table is read again"
      (tu/exec! "ALTER TABLE \"shard_01\" ADD COLUMN \"late\" VARCHAR;")
      (sync-metadata/sync-db-metadata! (mt/id))
      (is (some? (tu/field "PUBLIC" "shard_01" "late"))))))

(deftest dropped-closed-table-is-retired-test
  (tu/with-blank-db
    (doseq [n (range 1 4)]
      (create-shard! (shard-name n) "a" "b"))
    (sync/sync-database! (mt/id))
    (set-close-rule! "shard_{NUM}" "LAST_N" 1)
    (sync-metadata/sync-db-metadata! (mt/id))
    (is (= #{"shard_01" "shard_02"} (closed-names)))
    (tu/exec! "DROP TABLE \"shard_01\";")
    (sync-metadata/sync-db-metadata! (mt/id))
    (is (false? (t2/select-one-fn :active :model/Table :id (tu/table-id "PUBLIC" "shard_01"))))
    (is (=? [{:member_count 2 :canonical_table_id (tu/table-id "PUBLIC" "shard_03")}]
            (t2/select :model/TableConformanceGroup :db_id (mt/id))))))

(deftest group-outside-open-set-is-analyzed-test
  (tu/with-blank-db
    (doseq [day [1 2 3]]
      (create-shard! (format "\"e_2020_01_%02d\"" day) "a" "b"))
    (set-close-rule! "e_{DATE}" "LOOKBACK" 7)
    (sync/sync-database! (mt/id))
    (let [canonical-id (t2/select-one-fn :canonical_table_id :model/TableConformanceGroup :db_id (mt/id))
          canonical    (t2/select-one :model/Table :id canonical-id)]
      (testing "the first sync of old partitions groups them"
        (is (some? canonical)))
      (testing "the Canonical Table stays open, and analysis reads it"
        (is (nil? (:closed_at canonical)))
        (is (some? (:fingerprint (tu/field "PUBLIC" (:name canonical) "category"))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               Declared patterns                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest pattern-key-kind-test
  (are [pattern kind] (= kind (conformance/pattern-key-kind pattern))
    "orders_{KEY}"        "KEY"
    "events_{DATE}"       "DATE"
    "sales_{YYYY_MM}"     "YYYY_MM"
    "{NUM}_shard"         "NUM"
    "upload_{HEX}"        nil
    "orders"              nil
    "a_{KEY}_{NUM}"       nil
    "orders_{KEY"         nil
    "orders_{KEY}}"       nil))

(deftest pattern-error-test
  (is (nil? (conformance/pattern-error "PARTITION" "orders_{KEY}")))
  (is (string? (conformance/pattern-error "PARTITION" "orders")))
  (is (string? (conformance/pattern-error "PARTITION" "orders_{VAR}")))
  (is (nil? (conformance/pattern-error "SHARD" "tenant_*")))
  (is (string? (conformance/pattern-error "SHARD" "tenant")))
  (is (string? (conformance/pattern-error "SHARD" "*")))
  (is (string? (conformance/pattern-error "SHARD" "*_*"))))

(deftest pattern-key-test
  (are [kind pattern a-name k] (= k (conformance/pattern-key kind pattern a-name))
    "PARTITION" "orders_{KEY}"    "orders_acme"       "acme"
    "PARTITION" "orders_{KEY}"    "orders_acme_2"     nil
    "PARTITION" "orders_{KEY}"    "customers_acme"    nil
    "PARTITION" "events_{DATE}"   "events_2026_11_30" "2026_11_30"
    "PARTITION" "events_{DATE}"   "events_x"          nil
    "PARTITION" "sales_{YYYY_MM}" "sales_2026_11"     "2026_11"
    "PARTITION" "shard_{NUM}"     "shard_07"          "07"
    "PARTITION" "a.b_{KEY}"       "aXb_c"             nil
    "SHARD"     "tenant_*"        "tenant_acme"       "acme"
    "SHARD"     "tenant_*"        "tenant_"           nil
    "SHARD"     "*_prod"          "eu_prod"           "eu"
    "SHARD"     "tenant"          "tenant"            nil))

(deftest suggest-pattern-test
  (testing "PARTITION"
    (are [names pattern] (= pattern (conformance/suggest-pattern "PARTITION" names))
      ["events_2026_01_01" "events_2026_01_02"]     "events_{DATE}"
      ["events_20260101" "events_20260102"]         "events_{DATE}"
      ["sales_2026_10" "sales_2026_11"]             "sales_{YYYY_MM}"
      ["shard_01" "shard_02" "shard_10"]            "shard_{NUM}"
      ["orders_acme" "orders_beta"]                 "orders_{KEY}"
      ["acme_orders" "beta_orders"]                 "{KEY}_orders"
      ["orders_acme" "orders_2"]                    "orders_{KEY}"
      ;; more than one position differs
      ["orders_acme_eu" "orders_beta_us"]           nil
      ;; another number of words
      ["orders_acme" "orders_acme_eu"]              nil
      ;; two placeholders
      ["events_2026_01_01_1" "events_2026_01_02_2"] nil
      ["orders" "customers"]                        "{KEY}"))
  (testing "SHARD"
    (are [names pattern] (= pattern (conformance/suggest-pattern "SHARD" names))
      ["tenant_acme" "tenant_beta"]  "tenant_*"
      ["eu_prod" "us_prod"]          "*_prod"
      ["t1" "t2"]                    nil
      ["acme" "beta"]                nil
      ["tenant" "tenant_b"]          "tenan*")))

(defn- declared-plan
  "[[conformance/plan-groups]] of Tables given as `[id schema name sig]`, all visible, with `declarations`."
  [tables declarations]
  (conformance/plan-groups (for [[id schema table-name sig] tables]
                             {:id id :schema schema :name table-name :sig sig :visible? true})
                           {}
                           (constantly nil)
                           declarations))

(deftest plan-declared-partition-test
  (let [tables [[1 "public" "orders_acme" "sig-a"]
                [2 "public" "orders_beta" "sig-a"]
                [3 "public" "orders_gamma" "sig-a"]
                [4 "public" "orders_delta" "sig-b"]
                [5 "public" "shard_01" "sig-s"]
                [6 "public" "shard_02" "sig-s"]
                [7 "other" "orders_zeta" "sig-a"]]
        decl   {:id 9 :kind "PARTITION" :name "Orders" :schema_name "public" :pattern "orders_{KEY}" :auto_add false
                :members [1 2 4] :sample_table_id 1}]
    (testing "the declared Tables with the columns of the sample are one group, made before automatic grouping"
      (let [{:keys [groups] table-plans :tables} (declared-plan tables [decl])]
        (is (=? [{:schema_scope       "INTRA_SCHEMA"
                  :schema_name        "public"
                  :name_template      "orders_{KEY}"
                  :member_count       2
                  :axis               "PARTITION"
                  :declaration_id     9
                  :canonical_table_id 1
                  :group_key          (conformance/declared-group-key 9 "INTRA_SCHEMA" "public" "orders_{KEY}" "sig-a")}
                 {:name_template "shard_{NUM}" :declaration_id nil}]
                groups))
        (testing "a declared Table with other columns stays out, and is not grouped automatically"
          (is (nil? (table-plans 4))))
        (testing "the sample is the Canonical Table"
          (is (= {:fp-table 1 :values-table 1} (select-keys (table-plans 2) [:fp-table :values-table]))))))
    (testing "with auto_add, Tables of the schema that fit the pattern join"
      (is (=? [{:member_count 3 :declaration_id 9} {:declaration_id nil}]
              (:groups (declared-plan tables [(assoc decl :auto_add true)])))))
    (testing "with no sample, the newest Table with the most common columns is the Canonical Table"
      (is (=? [{:canonical_table_id 2} {}] (:groups (declared-plan tables [(assoc decl :sample_table_id nil)])))))
    (testing "the name is the Name Template of a declaration with no pattern"
      (is (=? [{:name_template "Orders"} {}] (:groups (declared-plan tables [(assoc decl :pattern nil)])))))
    (testing "a Table is in one declaration only: the first one claims it"
      (is (=? [{:declaration_id 9 :member_count 2}
               {:name_template "shard_{NUM}"}]
              (:groups (declared-plan tables [decl (assoc decl :id 10 :members [1 2 3])])))))
    (testing "fewer than 2 Tables with the columns of the sample make no group"
      (is (=? [{:declaration_id nil}] (:groups (declared-plan tables [(assoc decl :members [1 4])])))))))

(deftest plan-declared-shards-test
  (let [tables [[1 "tenant_a" "orders" "sig-o"]
                [2 "tenant_b" "orders" "sig-o"]
                [3 "tenant_c" "orders" "sig-o"]
                [4 "other_x" "orders" "sig-o"]
                [5 "tenant_a" "invoices_2026_10" "sig-i"]
                [6 "tenant_a" "invoices_2026_11" "sig-i"]
                [7 "tenant_b" "invoices_2026_10" "sig-i"]
                [8 "tenant_b" "invoices_2026_11" "sig-i"]]
        decl   {:id 4 :kind "SHARD" :name "Tenants" :pattern "tenant_*" :auto_add false
                :members ["tenant_a" "tenant_b"] :sample_schema "tenant_b"}
        groups (:groups (declared-plan tables [decl]))
        by     (fn [pred] (filterv pred groups))]
    (testing "the declared schemas have their own SHARD groups, with the declaration id and the sample schema"
      (is (=? [{:name_template "orders" :member_count 2 :canonical_table_id 2
                :group_key (conformance/declared-group-key 4 "CROSS_SCHEMA" nil "orders" "sig-o")}]
              (by #(and (= 4 (:declaration_id %)) (= "orders" (:name_template %)))))))
    (testing "the other schemas are grouped as before, without the declared ones"
      (is (=? [{:schema_scope "CROSS_SCHEMA" :axis "SHARD" :member_count 2 :canonical_table_id 4}]
              (by #(nil? (:declaration_id %))))))
    (testing "partition groups inside the shards continue, under the SHARD group of the declaration"
      (is (=? [{:schema_scope "CROSS_SCHEMA" :axis "SHARD" :member_count 4 :canonical_table_id 8}
               {:schema_scope "INTRA_SCHEMA" :schema_name "tenant_a" :axis "PARTITION"}
               {:schema_scope "INTRA_SCHEMA" :schema_name "tenant_b" :axis "PARTITION"}]
              (sort-by (juxt :schema_scope :schema_name)
                       (by #(and (= 4 (:declaration_id %)) (= "invoices_{YYYY_MM}" (:name_template %))))))))
    (testing "with auto_add, the schemas that fit the pattern join"
      (is (=? [{:name_template "orders" :member_count 3}]
              (filterv #(and (= 4 (:declaration_id %)) (= "orders" (:name_template %)))
                       (:groups (declared-plan tables [(assoc decl :auto_add true)]))))))))
