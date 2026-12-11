(ns metabase.sync.stored-rows-test
  "Sync, and the copy of metadata between Metabases, read and write the stored Table and Field rows also while the
  default worktree has copy records, which its users read on top of those rows."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.sync.core :as sync]
   [metabase.sync.metadata-sync.wire :as wire]
   [metabase.sync.task.sync-database :as task.sync-database]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copy-worktrees]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(defn- record-odd-copy!
  "Record a copy of VENUES that has no column but NAME, as a number, under another case, so that a reader of the
  records sees nothing that the warehouse has."
  []
  (table-workspace-copy/replace-table-copy! (mt/id :venues)
                                            [{:field_id (mt/id :venues :name), :name "name", :base_type :type/Integer
                                              :database_type "INTEGER", :database_position 9
                                              :semantic_type :type/Category, :has_field_values :none}]))

(defn- comparable
  "The columns of a stored `row` that another sync leaves as they are."
  [row]
  (dissoc (into {} row) :updated_at :last_analyzed))

(defn- stored-rows []
  (mdb/with-stored-rows-scope
    [(into {} (map (juxt :id comparable)) (t2/select :model/Table :db_id (mt/id)))
     (into {} (map (juxt :id comparable)) (t2/select :model/Field :table_id [:in (t2/select-pks-vec :model/Table :db_id (mt/id))]))
     (t2/select-fn-set (juxt :field_id :values) :model/FieldValues
                       :type :full
                       :field_id [:in (t2/select-pks-vec :model/Field :table_id (mt/id :venues))])]))

(deftest sync-ignores-copy-records-test
  (mt/test-driver :h2
    (with-copy-worktrees []
      (mt/with-temp-copy-of-db
        (sync/sync-database! (mt/id))
        (let [before (stored-rows)]
          (record-odd-copy!)
          (testing "premise: the default worktree reads the copy"
            (is (= #{"name"} (t2/select-fn-set :name :model/Field :table_id (mt/id :venues) :active true))))
          (doseq [[what sync!] {"a full sync"                      #(sync/sync-database! (mt/id))
                                "a sync of the Table"              #(sync/sync-table! (t2/select-one :model/Table :id (mt/id :venues)))
                                "a sync of the Table's Fields"     #(sync/sync-fields-for-table! (t2/select-one :model/Table :id (mt/id :venues)))
                                "a scan of the Table's values"     #(sync/update-field-values-for-table! (t2/select-one :model/Table :id (mt/id :venues)))
                                "a scan of the Database's values"  #(sync/update-field-values! (mt/id))
                                "the job that syncs one Database"  #(#'task.sync-database/sync-database! (mt/id))
                                "the job that syncs on a schedule" #(#'task.sync-databases/sync-and-analyze-database*! (mt/id))}]
            (testing what
              (sync!)
              (is (= before (stored-rows)))))
          (testing "and the copy is still what the default worktree reads"
            (is (= #{"name"} (t2/select-fn-set :name :model/Field :table_id (mt/id :venues) :active true)))))))))

(deftest metadata-copy-sends-stored-rows-test
  (with-copy-worktrees []
    (mt/with-temp [:model/Database {db-id :id, db-name :name} {:initial_sync_status "complete"}
                   :model/Table    {orders :id}               {:db_id db-id, :schema "public", :name "orders"}
                   :model/Table    {new-table :id}            {:db_id db-id, :schema "public", :name "new", :active false}
                   :model/Field    {total :id}                {:table_id orders, :name "total", :base_type :type/Text
                                                               :database_type "TEXT"}
                   :model/Field    _                          {:table_id orders, :name "id", :base_type :type/Text
                                                               :database_type "TEXT"}]
      (let [columns-sent (fn []
                           (into {}
                                 (for [{:keys [tables]} (:batches (mt/user-http-request
                                                                   :crowberto :post 200 "warehouse/metadata/changes"
                                                                   {:database        db-name, :engine "h2", :receiver_database_id 1
                                                                    :format_versions [wire/format-version]}))
                                       table            tables
                                       field            (:fields table)]
                                   [(into [(:name table)] (:path field)) (:base_type field)])))
            stored       (columns-sent)]
        (is (= {["orders" "total"] "type/Text", ["orders" "id"] "type/Text"} stored))
        (table-workspace-copy/replace-table-copy! orders [{:field_id total, :name "Total", :base_type :type/Integer
                                                           :database_type "INTEGER", :database_position 0}])
        (table-workspace-copy/replace-table-copy! new-table [])
        (testing "premise: the default worktree reads the copies"
          (is (= #{["orders" #{"Total"}] ["new" #{}]}
                 (into #{} (map (fn [[id table-name]]
                                  [table-name (or (t2/select-fn-set :name :model/Field :table_id id :active true) #{})]))
                       (t2/select-pk->fn :name :model/Table :db_id db-id :active true)))))
        (is (= stored (columns-sent)))))))
