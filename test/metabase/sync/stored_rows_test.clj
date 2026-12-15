(ns metabase.sync.stored-rows-test
  "Sync, and the copy of metadata between Metabases, read and write the stored Table and Field rows that describe the
  warehouse also while a remapping is linked, when other readers see the copy in the place of its table, and no row of
  a copy."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.sync.core :as sync]
   [metabase.sync.metadata-sync.wire :as wire]
   [metabase.sync.task.sync-database :as task.sync-database]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [link-tables! with-copies-read]]
   [metabase.workspaces.table-remapping :as ws.table-remapping]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users :web-server))

(def ^:private copy-place
  "Where the remapping says that the warehouse has the copy of VENUES: a place of its own, as a workspace gives a copy."
  {:schema "WS", :name "PUBLIC__VENUES"})

(defn- drop-remappings-cache!
  "Drop this process's cache of the Databases that have a remapping, as the write functions of a remapping do.
  [[link-tables!]] inserts its remapping without them, and sync would then learn of the remapping up to a minute later."
  []
  (when config/ee-available?
    ((requiring-resolve 'metabase-enterprise.workspaces.models.table-remapping/invalidate-database-ids!))))

(defn- link-odd-copy!
  "Give VENUES a copy that has only its columns ID and NAME, so that a reader sees of VENUES only those, and return the
  id of the Table of the copy. Like every copy, it has the schema and the name of its table. The remapping names
  [[copy-place]] as the place of the copy, and this process knows of the remapping from then on."
  []
  (let [venues  (t2/select-one :model/Table :id (mt/id :venues))
        copy-id (mdb/with-copy-rows-scope mdb/default-worktree-id
                  (u/prog1 (t2/insert-returning-pk! :model/Table (select-keys venues [:db_id :schema :name :active]))
                    (t2/insert! :model/Field (for [[position column base-type] [[0 "ID" :type/BigInteger]
                                                                                [1 "NAME" :type/Text]]]
                                               {:table_id          <>
                                                :name              column
                                                :base_type         base-type
                                                :database_type     (name base-type)
                                                :database_position position}))))]
    (link-tables! venues (assoc copy-place :id copy-id))
    (drop-remappings-cache!)
    copy-id))

(defn- comparable
  "The columns of a stored `row` that another sync leaves as they are."
  [row]
  ;; a full sync clears `is_writable` of the Table of a remapping: it compares that Table a second time, with a tuple
  ;; that has only its schema and name
  (dissoc (into {} row) :updated_at :last_analyzed :is_writable))

(defn- stored-rows []
  (mdb/with-stored-rows-scope
    [(into {} (map (juxt :id comparable)) (t2/select :model/Table :db_id (mt/id)))
     (into {}
           (map (juxt :id comparable))
           (t2/select :model/Field :table_id [:in (t2/select-pks-vec :model/Table :db_id (mt/id))]))
     (t2/select-fn-set (juxt :field_id :values) :model/FieldValues
                       :type :full
                       :field_id [:in (t2/select-pks-vec :model/Field :table_id (mt/id :venues))])]))

(defn- copy-rows
  "The rows of the copy whose Table has `copy-id`, as they are stored."
  [copy-id]
  (mdb/with-all-worktrees-scope
    [(comparable (t2/select-one (t2/table-name :model/Table) :id copy-id))
     (mapv comparable (t2/select (t2/table-name :model/Field) :table_id copy-id {:order-by [[:id :asc]]}))]))

(defn- venues []
  (t2/select-one :model/Table :id (mt/id :venues)))

(deftest sync-ignores-linked-copies-test
  (mt/test-driver :h2
    (with-copies-read
      (mt/with-temp-copy-of-db
        (sync/sync-database! (mt/id))
        (let [copy-id     (link-odd-copy!)
              before      (stored-rows)
              copy-before (copy-rows copy-id)]
          (testing "premise: the default worktree reads the copy, which has rows of its own that no reader lists"
            (is (= #{"ID" "NAME"} (t2/select-fn-set :name :model/Field :table_id (mt/id :venues) :active true)))
            (is (=? [{:name "VENUES", :active true, :remapping_target_table_id (mt/id :venues)}
                     [{:name "ID"} {:name "NAME"} {:active false} {:active false} {:active false} {:active false}]]
                    copy-before))
            (is (nil? (t2/select-one :model/Table :id copy-id)))
            (is (not (contains? (first before) copy-id)) "the stored rows that describe the warehouse have none"))
          (when config/ee-available?
            (testing "premise: sync knows of the remapping, and leaves only the copy's place out of its table list"
              (let [venues-place {:schema "PUBLIC", :name "VENUES"}]
                (is (= #{venues-place}
                       (ws.table-remapping/filter-workspace-side-tables (hash-set venues-place copy-place)
                                                                        (mt/id)))))))
          (doseq [[what sync!] {"a full sync"
                                #(sync/sync-database! (mt/id))

                                "a sync of the Table"
                                #(sync/sync-table! (venues))

                                "a sync of the Table's Fields"
                                #(sync/sync-fields-for-table! (venues))

                                "a scan of the Table's values"
                                #(sync/update-field-values-for-table! (venues))

                                "a scan of the Database's values"
                                #(sync/update-field-values! (mt/id))

                                "the job that syncs one Database"
                                #(#'task.sync-database/sync-database! (mt/id))

                                "the job that syncs on a schedule"
                                #(#'task.sync-databases/sync-and-analyze-database*! (mt/id))}]
            (testing what
              (sync!)
              (is (= before (stored-rows)))
              (is (= copy-before (copy-rows copy-id)) "and writes no row of the copy")))
          (testing "and the copy is still what the default worktree reads"
            (is (= #{"ID" "NAME"}
                   (t2/select-fn-set :name :model/Field :table_id (mt/id :venues) :active true)))))))))

(deftest metadata-copy-sends-stored-rows-test
  (with-copies-read
    (mt/with-temp [:model/Database {db-id :id, db-name :name} {:initial_sync_status "complete"}
                   :model/Table    orders                     {:db_id db-id, :schema "public", :name "orders"}
                   :model/Table    new-table                  {:db_id db-id, :schema "public", :name "new"
                                                               :active false}
                   :model/Field    _                          {:table_id (:id orders), :name "total"
                                                               :base_type :type/Text, :database_type "TEXT"}
                   :model/Field    _                          {:table_id (:id orders), :name "id"
                                                               :base_type :type/Text, :database_type "TEXT"}]
      (let [columns-sent (fn []
                           (into {}
                                 (for [{:keys [tables]} (:batches (mt/user-http-request
                                                                   :crowberto :post 200 "warehouse/metadata/changes"
                                                                   {:database             db-name
                                                                    :engine               "h2"
                                                                    :receiver_database_id 1
                                                                    :format_versions      [wire/format-version]}))
                                       table            tables
                                       field            (:fields table)]
                                   [(into [(:name table)] (:path field)) (:base_type field)])))
            stored       (columns-sent)]
        (is (= {["orders" "total"] "type/Text", ["orders" "id"] "type/Text"} stored))
        (mt/with-temp [:model/Table orders-copy {:db_id db-id, :schema "ws", :name "public__orders"}
                       :model/Table new-copy    {:db_id db-id, :schema "ws", :name "public__new"}
                       :model/Field _           {:table_id (:id orders-copy), :name "total", :base_type :type/Integer
                                                 :database_type "INTEGER"}]
          (link-tables! orders orders-copy)
          (link-tables! new-table new-copy)
          (testing "premise: the default worktree reads the copies"
            (is (= #{["orders" #{"total"}] ["new" #{}]}
                   (into #{}
                         (map (fn [[id table-name]]
                                [table-name
                                 (or (t2/select-fn-set :name :model/Field :table_id id :active true) #{})]))
                         (t2/select-pk->fn :name :model/Table :db_id db-id :active true)))))
          (testing "a table is sent as stored, and its copy, which is no warehouse table of its own, is not sent"
            (is (= stored (columns-sent)))))))))
