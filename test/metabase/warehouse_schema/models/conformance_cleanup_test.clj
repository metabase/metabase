(ns metabase.warehouse-schema.models.conformance-cleanup-test
  "The cleanup that the write functions do for the conformance columns that have no foreign key. MySQL 9 limits the
  tables in a delete cascade to 30, and the Database, Table and Field tables are at that limit."
  (:require
   [clojure.test :refer :all]
   [metabase.test :as mt]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.table-conformance-group :as table-conformance-group]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest delete-database-deletes-rules-and-declarations-test
  (testing "the delete of a Database deletes its close rules and its group declarations, which have no foreign key to it"
    (mt/with-model-cleanup [:model/Database :model/TableCloseRule :model/TableGroupDeclaration]
      (let [database! #(t2/insert-returning-pk! :model/Database (mt/with-temp-defaults :model/Database))
            db-id     (database!)
            other-db  (database!)]
        (doseq [id [db-id other-db]]
          (t2/insert! :model/TableCloseRule {:db_id id :name_template "events_{DATE}" :mode "LAST_N" :value 3})
          (t2/insert! :model/TableGroupDeclaration {:db_id id :kind "SHARD" :name "Tenants" :members ["a" "b"]}))
        (database/delete-databases! [db-id])
        (is (= [other-db] (t2/select-fn-vec :db_id :model/TableCloseRule :db_id [:in [db-id other-db]])))
        (is (= [other-db] (t2/select-fn-vec :db_id :model/TableGroupDeclaration :db_id [:in [db-id other-db]])))))))

(deftest delete-fields-clears-conformance-pointers-test
  (testing "the delete of a Canonical Field clears the pointers of its Member Fields"
    (mt/with-temp [:model/Table {table-id :id}  {}
                   :model/Field {canonical :id} {:table_id table-id}
                   :model/Field {member :id}    {:table_id table-id}
                   :model/Field {other :id}     {:table_id table-id}]
      (t2/update! :model/Field :id member {:canonical_field_id canonical :values_source_field_id canonical})
      (t2/update! :model/Field :id other {:canonical_field_id member})
      (field/delete-fields! [canonical])
      (is (=? {:canonical_field_id nil :values_source_field_id nil} (t2/select-one :model/Field :id member)))
      (is (=? {:canonical_field_id member} (t2/select-one :model/Field :id other))))))

(deftest delete-groups-clears-table-pointers-test
  (testing "the delete of a TableConformanceGroup clears the conformance_group_id of its Tables"
    (mt/with-temp [:model/Database              {db-id :id}  {}
                   :model/Table                 {table-a :id} {:db_id db-id}
                   :model/Table                 {table-b :id} {:db_id db-id}
                   :model/TableConformanceGroup {group :id}   {:db_id db-id :schema_scope "INTRA_SCHEMA" :schema_name "s"
                                                               :name_template "a_{NUM}" :group_key "a"
                                                               :col_sig (apply str (repeat 64 "a"))}
                   :model/TableConformanceGroup {kept :id}    {:db_id db-id :schema_scope "INTRA_SCHEMA" :schema_name "s"
                                                               :name_template "b_{NUM}" :group_key "b"
                                                               :col_sig (apply str (repeat 64 "b"))}]
      (t2/update! :model/Table :id table-a {:conformance_group_id group})
      (t2/update! :model/Table :id table-b {:conformance_group_id kept})
      (table-conformance-group/delete-table-conformance-groups! [group])
      (is (nil? (t2/select-one-fn :conformance_group_id :model/Table :id table-a)))
      (is (= kept (t2/select-one-fn :conformance_group_id :model/Table :id table-b))))))
