(ns metabase.app-db.custom-migrations.sandbox-rollback
  "Before a downgrade, block access for sandboxes with no source question, which older versions read as
  attribute-only."
  (:require
   [toucan2.core :as t2]))

(defn- sandboxes-without-source-question []
  (t2/query {:select [:s.id :s.group_id :s.table_id :t.db_id]
             :from   [[:sandboxes :s]]
             :join   [[:metabase_table :t] [:= :t.id :s.table_id]]
             :where  [:and
                      [:= :s.card_id nil]
                      [:or
                       [:not= :s.dataset_query nil]
                       [:= :s.conversion_state "failed"]]]}))

(defn- go-granular!
  "Replace the group's database-level `db-row` with one row per table of the database, carrying its value."
  [{:keys [id group_id perm_type db_id perm_value]}]
  (t2/query {:delete-from :data_permissions, :where [:= :id id]})
  (doseq [batch (->> (t2/query {:select [:id :schema] :from [:metabase_table] :where [:= :db_id db_id]})
                     (partition-all 1000))]
    (t2/query {:insert-into :data_permissions
               :values      (for [table batch]
                              {:group_id    group_id
                               :perm_type   perm_type
                               :db_id       db_id
                               :schema_name (:schema table)
                               :table_id    (:id table)
                               :perm_value  perm_value})})))

(defn- set-table-permission! [{:keys [group_id db_id table_id]} perm-type value]
  (let [rows      (t2/query {:select [:*]
                             :from   [:data_permissions]
                             :where  [:and [:= :group_id group_id] [:= :db_id db_id] [:= :perm_type perm-type]]})
        db-row    (some #(when (nil? (:table_id %)) %) rows)
        table-row (fn [] (t2/query-one {:select [:id]
                                        :from   [:data_permissions]
                                        :where  [:and
                                                 [:= :group_id group_id]
                                                 [:= :perm_type perm-type]
                                                 [:= :table_id table_id]]}))]
    (when-not (= value (:perm_value db-row))
      (when db-row
        (go-granular! db-row))
      (if-let [{row-id :id} (table-row)]
        (t2/query {:update :data_permissions, :set {:perm_value value}, :where [:= :id row-id]})
        (t2/query {:insert-into :data_permissions
                   :values      [{:group_id    group_id
                                  :perm_type   perm-type
                                  :db_id       db_id
                                  :schema_name (:schema (t2/query-one {:select [:schema]
                                                                       :from   [:metabase_table]
                                                                       :where  [:= :id table_id]}))
                                  :table_id    table_id
                                  :perm_value  value}]})))))

(defn block-sandboxes-without-source-question!
  "Block the group's access to the table of every sandbox that has no source question, and remove the sandbox."
  []
  (doseq [sandbox (sandboxes-without-source-question)]
    (set-table-permission! sandbox "perms/view-data" "blocked")
    (set-table-permission! sandbox "perms/create-queries" "no")
    (set-table-permission! sandbox "perms/download-results" "no")
    (t2/query {:delete-from :sandboxes, :where [:= :id (:id sandbox)]})))
