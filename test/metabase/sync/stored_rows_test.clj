(ns metabase.sync.stored-rows-test
  "Sync, and the copy of metadata between Metabases, read and write the stored Table and Field rows also while the
  default worktree has copy records, which its users read on top of those rows."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
   [metabase.sync.core :as sync]
   [metabase.sync.db :as sync.db]
   [metabase.sync.metadata-sync.wire :as wire]
   [metabase.sync.sync-metadata.tables :as sync-tables]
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
  (table-workspace-copy/replace-table-copies!
   [{:table_id (mt/id :venues)
     :fields   [{:field_id (mt/id :venues :name), :name "name", :base_type :type/Integer
                 :database_type "INTEGER", :database_position 9
                 :semantic_type :type/Category, :has_field_values :none}]}]))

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
        (table-workspace-copy/replace-table-copies!
         [{:table_id orders
           :fields   [{:field_id total, :name "Total", :base_type :type/Integer
                       :database_type "INTEGER", :database_position 0}]}
          {:table_id new-table, :fields []}])
        (testing "premise: the default worktree reads the copies"
          (is (= #{["orders" #{"Total"}] ["new" #{}]}
                 (into #{} (map (fn [[id table-name]]
                                  [table-name (or (t2/select-fn-set :name :model/Field :table_id id :active true) #{})]))
                       (t2/select-pk->fn :name :model/Table :db_id db-id :active true)))))
        (is (= stored (columns-sent)))))))

(deftest archive-keeps-a-table-copied-while-it-runs-test
  (testing "the archive step of sync does not archive a Table whose copy record is written after it chose the Tables"
    (with-copy-worktrees []
      (let [old (t/minus (t/offset-date-time) (t/days 30))]
        (mt/with-temp [:model/Database {db-id :id}      {}
                       :model/Table    {copied :id}     {:db_id db-id, :name "copied", :active false, :deactivated_at old}
                       :model/Table    {not-copied :id} {:db_id db-id, :name "not_copied", :active false
                                                         :deactivated_at old}]
          (let [chosen                 (atom nil)
                orig-tables-to-archive (mt/original-fn #'sync.db/tables-to-archive)]
            (mt/with-dynamic-fn-redefs [sync.db/tables-to-archive
                                        (fn [& args]
                                          (let [tables (apply orig-tables-to-archive args)]
                                            (reset! chosen (set (map :id tables)))
                                            (table-workspace-copy/replace-table-copies! [{:table_id copied, :fields []}])
                                            tables))]
              (mdb/with-stored-rows-scope
                (#'sync-tables/archive-tables! (driver.u/lib-database db-id))))
            (testing "premise: the step chose both Tables before the copy record existed"
              (is (= #{copied not-copied} @chosen)))
            (let [stored (mdb/with-stored-rows-scope
                           (t2/select-pk->fn #(select-keys % [:name :archived_at]) :model/Table :db_id db-id))]
              (testing "premise: the Table without a copy is archived"
                (is (some? (get-in stored [not-copied :archived_at]))))
              (testing "the copied Table keeps its name and is not archived"
                (is (= {:name "copied", :archived_at nil} (get stored copied)))))))))))
