(ns ^{:instrument/args true} metabase-enterprise.transform-table-remapping.db
  "App DB queries of the table remapping module."
  (:require
   [metabase-enterprise.transform-table-remapping.schema :as transform-table-remapping.schema]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

;;; --------------------------------------------- TransformTableRemapping ---------------------------------------------

(mu/defn transform-table-remapping :- [:maybe (ms/InstanceOf :model/TransformTableRemapping)]
  "The TransformTableRemapping with `id`, or nil."
  [id :- ::transform-table-remapping.schema/id]
  (t2/select-one :model/TransformTableRemapping :id id))

(mu/defn transform-table-remappings :- [:sequential (ms/InstanceOf :model/TransformTableRemapping)]
  "The TransformTableRemappings of the current worktree, by ID."
  []
  (t2/select :model/TransformTableRemapping {:order-by [[:id :asc]]}))

(mu/defn transform-table-remappings-of-databases :- [:sequential (ms/InstanceOf :model/TransformTableRemapping)]
  "The TransformTableRemappings of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/select-batched #(t2/select :model/TransformTableRemapping :database_id [:in %]) database-ids))

(mu/defn remapped-in-any-worktree? :- :boolean
  "Whether the Database with `database-id` has a TransformTableRemapping in any worktree."
  [database-id :- ::lib.schema.id/database]
  (app-db/with-all-worktrees-scope
    (t2/exists? :model/TransformTableRemapping :database_id database-id)))

;;; ------------------------------------------------- Other models ---------------------------------------------------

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
