(ns ^{:instrument/args true} metabase-enterprise.table-remapping.db
  "App DB queries of the table remapping module."
  (:require
   [metabase-enterprise.table-remapping.schema :as table-remapping.schema]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

;;; ------------------------------------------------- TableRemapping -------------------------------------------------

(mu/defn table-remapping :- [:maybe (ms/InstanceOf :model/TableRemapping)]
  "The TableRemapping with `id`, or nil."
  [id :- ::table-remapping.schema/id]
  (t2/select-one :model/TableRemapping :id id))

(mu/defn table-remappings :- [:sequential (ms/InstanceOf :model/TableRemapping)]
  "Every TableRemapping."
  []
  (t2/select :model/TableRemapping {:order-by [[:id :asc]]}))

(mu/defn table-remappings-of-databases :- [:sequential (ms/InstanceOf :model/TableRemapping)]
  "The TableRemappings of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/select-batched #(t2/select :model/TableRemapping :database_id [:in %]) database-ids))

(mu/defn table-names :- [:sequential ::table-remapping.schema/table-names]
  "The table names of every TableRemapping of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select [:model/TableRemapping :from_schema :from_table_name :to_schema :to_table_name]
             :database_id database-id
             {:order-by [[:id :asc]]}))

(mu/defn remapped-in-any-worktree? :- :boolean
  "Whether the Database with `database-id` has a TableRemapping in any worktree."
  [database-id :- ::lib.schema.id/database]
  (app-db/with-all-worktrees-scope
    (t2/exists? :model/TableRemapping :database_id database-id)))

;;; ------------------------------------------------- Other models ---------------------------------------------------

(mu/defn database :- [:maybe (ms/InstanceOf :model/Database)]
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn databases :- [:map-of ::lib.schema.id/database (ms/InstanceOf :model/Database)]
  "The Databases with `database-ids`, by ID."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (u/index-by :id (app-db/select-batched #(t2/select :model/Database :id [:in %]) database-ids)))

(mu/defn active-table-names-in-schema :- [:set :string]
  "The set of those of `candidate-names` that name an active Table of the Database with `database-id` in `schema`."
  [database-id     :- ::lib.schema.id/database
   schema          :- :string
   candidate-names :- [:sequential :string]]
  (set (app-db/select-batched-set #(t2/select-fn-set :name :model/Table
                                                     :db_id database-id :schema schema :active true :name [:in %])
                                  candidate-names)))
