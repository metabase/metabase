(ns metabase.sync.sync-metadata.conformance-test
  "Sync without the `:conformance-sync` feature: no Conformance Groups, and the groups of an earlier run are dissolved.
  The tests of the feature are in `metabase-enterprise.conformance-sync.core-test`."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.one-off-dbs :as one-off-dbs]
   [metabase.warehouse-schema.models.table-group-declaration :as table-group-declaration]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- exec!
  "Run the SQL `statements` against the one-off H2 database."
  [& statements]
  (doseq [statement statements]
    (jdbc/execute! one-off-dbs/*conn* [statement])))

(defn- create-shards!
  "Create the Tables `shard_01` .. `shard_0n` with the same columns and rows."
  [n]
  (doseq [i (range 1 (inc n))]
    (exec! (format "CREATE TABLE \"shard_%02d\" (\"id\" INTEGER, \"category\" VARCHAR);" i)
           (format "INSERT INTO \"shard_%02d\" (\"id\", \"category\") VALUES (1, 'a'), (2, 'b');" i))))

(defn- table-id [table-name]
  (t2/select-one-pk :model/Table :db_id (mt/id) :name table-name))

(defn- category-field [table-name]
  (t2/select-one :model/Field :table_id (table-id table-name) :name "category"))

(deftest no-groups-without-the-feature-test
  (mt/with-premium-features #{}
    (one-off-dbs/with-blank-db
      (create-shards! 3)
      (sync/sync-database! (mt/id))
      (testing "sync makes no Conformance Group"
        (is (= [] (t2/select :model/TableConformanceGroup :db_id (mt/id))))
        (is (= #{nil} (t2/select-fn-set :conformance_group_id :model/Table :db_id (mt/id)))))
      (testing "each Field has its own fingerprint"
        (doseq [table-name ["shard_01" "shard_02" "shard_03"]]
          (is (=? {:canonical_field_id nil :values_source_field_id nil :fingerprint some?}
                  (category-field table-name))))))))

(deftest dissolve-groups-test
  (mt/with-premium-features #{}
    (one-off-dbs/with-blank-db
      (create-shards! 3)
      (sync/sync-database! (mt/id))
      ;; the state an earlier sync with the feature left: shard_03 is the Canonical Table, the other Fields point to it
      ;; and have no fingerprint
      (let [canonical (category-field "shard_03")
            group-id  (t2/insert-returning-pk! :model/TableConformanceGroup
                                               {:db_id              (mt/id)
                                                :schema_scope       "INTRA_SCHEMA"
                                                :schema_name        "PUBLIC"
                                                :name_template      "shard_{NUM}"
                                                :col_sig            (apply str (repeat 64 "a"))
                                                :group_key          "k"
                                                :canonical_table_id (table-id "shard_03")
                                                :member_count       3
                                                :axis               "PARTITION"})
            members   (mapv category-field ["shard_01" "shard_02"])]
        (t2/update! :model/Table :db_id (mt/id) {:conformance_group_id group-id})
        (t2/update! :model/Field :id [:in (map :id members)] {:canonical_field_id     (:id canonical)
                                                              :values_source_field_id (:id canonical)
                                                              :is_shared              true
                                                              :fingerprint            nil
                                                              :fingerprint_version    0
                                                              :last_analyzed          nil})
        (sync/sync-database! (mt/id))
        (testing "the group is deleted and the Tables point to no group"
          (is (= [] (t2/select :model/TableConformanceGroup :db_id (mt/id))))
          (is (= #{nil} (t2/select-fn-set :conformance_group_id :model/Table :db_id (mt/id)))))
        (testing "the former Member Fields have no pointers, and analysis gave them fingerprints"
          (doseq [table-name ["shard_01" "shard_02"]]
            (is (=? {:canonical_field_id     nil
                     :values_source_field_id nil
                     :fingerprint            some?
                     ;; the mark stays, for when the feature comes on again
                     :is_shared              true}
                    (category-field table-name)))))))))

(deftest put-is-shared-needs-the-feature-test
  (testing "PUT /api/field/:id with is_shared"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "t"}
                     :model/Field {field-id :id} {:table_id table-id :name "f" :base_type :type/Text}]
        (mt/assert-has-premium-feature-error
         "Conformance sync"
         (mt/user-http-request :crowberto :put 402 (str "field/" field-id) {:is_shared true :display_name "New"}))
        (testing "nothing is written"
          (is (=? {:is_shared false :display_name "F"} (t2/select-one :model/Field :id field-id))))
        (testing "a body that repeats the stored mark needs no feature"
          (is (=? {:is_shared false :display_name "New"}
                  (mt/user-http-request :crowberto :put 200 (str "field/" field-id) {:is_shared false :display_name "New"}))))))))

(deftest query-metadata-has-no-conformance-group-test
  (testing "GET /api/table/:id/query_metadata has no conformance_group without the feature"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Table {table-id :id} {:db_id (mt/id) :name "shard_01"}
                     :model/TableConformanceGroup {group-id :id} {:db_id              (mt/id)
                                                                  :schema_scope       "INTRA_SCHEMA"
                                                                  :schema_name        "PUBLIC"
                                                                  :name_template      "shard_{NUM}"
                                                                  :col_sig            (apply str (repeat 64 "a"))
                                                                  :group_key          "k"
                                                                  :canonical_table_id table-id
                                                                  :member_count       2}]
        (t2/update! :model/Table :id table-id {:conformance_group_id group-id})
        (is (not (contains? (mt/user-http-request :crowberto :get 200 (format "table/%d/query_metadata" table-id))
                            :conformance_group)))))))

(deftest dissolve-groups-opens-closed-tables-test
  (mt/with-premium-features #{}
    (one-off-dbs/with-blank-db
      (create-shards! 3)
      (sync/sync-database! (mt/id))
      ;; the state an earlier sync with the feature left: shard_01 is closed
      (t2/update! :model/Table :id (table-id "shard_01") {:closed_at :%now})
      (exec! "ALTER TABLE \"shard_01\" ADD COLUMN \"late\" VARCHAR;")
      (sync/sync-database! (mt/id))
      (testing "the sync skips the closed Table, then clears closed_at, with no group to dissolve"
        (is (nil? (t2/select-one :model/Field :table_id (table-id "shard_01") :name "late")))
        (is (= #{nil} (t2/select-fn-set :closed_at :model/Table :db_id (mt/id)))))
      (testing "the next sync reads the Table again"
        (sync/sync-database! (mt/id))
        (is (=? {:fingerprint some?}
                (t2/select-one :model/Field :table_id (table-id "shard_01") :name "late")))))))

(deftest dissolve-groups-keeps-declarations-test
  (mt/with-premium-features #{}
    (one-off-dbs/with-blank-db
      (create-shards! 2)
      (sync/sync-database! (mt/id))
      (mt/with-model-cleanup [:model/TableGroupDeclaration]
        (let [[declaration] (table-group-declaration/create-table-group-declarations!
                             [{:db_id       (mt/id)
                               :kind        "PARTITION"
                               :name        "Shards"
                               :schema_name "PUBLIC"
                               :members     [(table-id "shard_01") (table-id "shard_02")]}])
              group-id      (t2/insert-returning-pk! :model/TableConformanceGroup
                                                     {:db_id          (mt/id)
                                                      :schema_scope   "INTRA_SCHEMA"
                                                      :schema_name    "PUBLIC"
                                                      :name_template  "Shards"
                                                      :col_sig        (apply str (repeat 64 "a"))
                                                      :group_key      "k"
                                                      :member_count   2
                                                      :axis           "PARTITION"
                                                      :declaration_id (:id declaration)})]
          (t2/update! :model/Table :db_id (mt/id) {:conformance_group_id group-id})
          (sync/sync-database! (mt/id))
          (testing "the groups of the declaration are deleted"
            (is (= [] (t2/select :model/TableConformanceGroup :db_id (mt/id)))))
          (testing "the declaration stays, for when the feature comes on again"
            (is (=? {:name "Shards" :members [(table-id "shard_01") (table-id "shard_02")]}
                    (t2/select-one :model/TableGroupDeclaration :id (:id declaration))))))))))
