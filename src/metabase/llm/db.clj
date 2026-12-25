(ns ^{:instrument/args true} metabase.llm.db
  "Application database queries for the LLM module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module never talks to `toucan2.core` itself."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(mu/defn database-engine
  "The engine of the Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one-fn :engine :model/Database :id database-id))

(defn- table-match-clause
  "Match a Table by name and, when given, schema, both case-insensitively."
  [{:keys [schema table]}]
  (let [table-lower (u/lower-case-en table)]
    (if schema
      [:and
       [:= [:lower :name] table-lower]
       [:= [:lower :schema] (u/lower-case-en schema)]]
      [:= [:lower :name] table-lower])))

(mu/defn active-tables-matching
  "The active Tables of the Database with `database-id` matching one of `tables` (each a map of `:table` and
  optional `:schema`), by case-insensitive name/schema."
  [database-id :- ::lib.schema.id/database
   tables      :- [:sequential [:map {:closed true}
                                [:table  :string]
                                [:schema {:optional true} [:maybe :string]]]]]
  (into []
        (distinct)
        (mdb/select-batched #(t2/select :model/Table
                                        {:where [:and
                                                 [:= :db_id database-id]
                                                 [:= :active true]
                                                 (into [:or] (map table-match-clause) %)]})
                            tables)))

(mu/defn visible-tables
  "The active, visible Tables among `table-ids` of the Database with `database-id` that `user-id` (or a
  superuser) can access for querying, requiring unrestricted view-data and query-builder-or-native create
  permissions."
  [table-ids   :- [:set ::lib.schema.id/table]
   database-id :- ::lib.schema.id/database
   user-id     :- [:maybe ::lib.schema.id/user]
   superuser?  :- :boolean]
  (let [visible-clause (perms/visible-tables-filter-clause
                        :id
                        (assoc (perms/user-info user-id) :is-superuser? superuser?)
                        {:perms/view-data      :unrestricted
                         :perms/create-queries :query-builder-and-native}
                        {:active-only? false, :include-published-via-collection? false})]
    (mdb/select-batched #(t2/select :model/Table
                                    :id [:in %]
                                    :db_id database-id
                                    :active true
                                    :data_layer [:not= :hidden]
                                    {:where visible-clause})
                        table-ids)))

(mu/defn unarchived-cards
  "The unarchived Cards with `card-ids`."
  [card-ids :- [:set ::lib.schema.id/card]]
  (mdb/select-batched #(t2/select :model/Card :id [:in %] :archived false) card-ids))

(mu/defn field-names-and-tables
  "The id, name, and Table id of the Fields with `field-ids`."
  [field-ids :- [:set ::lib.schema.id/field]]
  (mdb/select-batched #(t2/select [:model/Field :id :name :table_id] :id [:in %]) field-ids))
