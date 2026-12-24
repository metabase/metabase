(ns ^{:instrument/args true} metabase-enterprise.table-remapping.db
  "App DB queries of the table remapping module."
  (:require
   [metabase-enterprise.table-remapping.schema :as table-remapping.schema]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn database :- [:maybe :map]
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn copies :- [:sequential ::table-remapping.schema/copy]
  "The tables of the Database with `database-id` that have a copy in the current worktree, and their copies."
  [database-id :- ::lib.schema.id/database]
  (mapv #(into {} %)
        (t2/select [:model/TableRemapping
                    :table_remapping.table_id
                    [:t.schema :from_schema]
                    [:t.name :from_table]
                    :table_remapping.to_schema
                    :table_remapping.to_table]
                   {:join     [[(t2/table-name :model/Table) :t] [:= :t.id :table_remapping.table_id]]
                    :where    [:= :t.db_id database-id]
                    :order-by [[:table_remapping.id :asc]]})))

(mu/defn copy-only-table-ids :- [:set ::lib.schema.id/table]
  "The ids of the inactive Tables that the worktree with `worktree-id` has a copy of."
  [worktree-id :- pos-int?]
  (into #{}
        (map :table_id)
        (t2/select [:model/TableRemapping :table_remapping.table_id]
                   {:join  [[(t2/table-name :model/Table) :t] [:= :t.id :table_remapping.table_id]]
                    :where [:and [:= :table_remapping.worktree_id worktree-id] [:= :t.active false]]})))

(mu/defn isolation-schemas :- [:sequential ::table-remapping.schema/isolation-schema]
  "The schemas that hold the copies of the current worktree, one for each Database that has some."
  []
  (mapv #(into {} %)
        (t2/select [:model/TableRemapping [:t.db_id :database_id] :table_remapping.to_schema]
                   {:join     [[(t2/table-name :model/Table) :t] [:= :t.id :table_remapping.table_id]]
                    :group-by [:t.db_id :table_remapping.to_schema]
                    :order-by [[:t.db_id :asc]]})))

(mu/defn remapping :- [:maybe [:map [:id pos-int?] [:to_schema :string] [:to_table :string]]]
  "The remapping of the Table with `table-id` in the current worktree, or nil."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one :model/TableRemapping :table_id table-id))

(mu/defn insert-remapping! :- pos-int?
  "Insert `row`, returning its id."
  [row :- ::table-remapping.schema/table-remapping.create]
  (t2/insert-returning-pk! :model/TableRemapping row))

(mu/defn remapping-field-ids :- [:set ::lib.schema.id/field]
  "The ids of the Fields of the columns of the copy with `remapping-id`."
  [remapping-id :- pos-int?]
  (or (t2/select-fn-set :field_id :model/TableRemappingField :table_remapping_id remapping-id) #{}))

(mu/defn delete-remapping-fields! :- :nil
  "Delete the rows of the Fields with `field-ids` from the copy with `remapping-id`."
  [remapping-id :- pos-int?
   field-ids    :- [:set ::lib.schema.id/field]]
  (doseq [ids (partition-all 1000 field-ids)]
    (t2/delete! :model/TableRemappingField :table_remapping_id remapping-id :field_id [:in ids])))

(mu/defn insert-remapping-fields! :- :nil
  "Insert a row for each of the Fields with `field-ids` in the copy with `remapping-id`."
  [remapping-id :- pos-int?
   field-ids    :- [:set ::lib.schema.id/field]]
  (doseq [ids (partition-all 1000 field-ids)]
    (t2/insert! :model/TableRemappingField (for [id ids] {:table_remapping_id remapping-id, :field_id id}))))

(mu/defn active-table-names-in-schema :- [:set :string]
  "The set of those of `table-names` that name an active Table of the Database with `database-id` in `schema`."
  [database-id :- ::lib.schema.id/database
   schema      :- :string
   table-names :- [:sequential :string]]
  (set (app-db/select-batched-set #(t2/select-fn-set :name :model/Table
                                                     :db_id database-id :schema schema :active true :name [:in %])
                                  table-names)))
