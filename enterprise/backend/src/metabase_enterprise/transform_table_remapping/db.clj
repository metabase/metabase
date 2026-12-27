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

;; While only the default worktree exists, a request works in every worktree. A worktree created during a long transform
;; run would otherwise add its remappings to those of the main app.
(defmacro ^:private with-own-worktree-scope
  "Runs `body` in the worktree this thread works in, or in the default one when it works in every worktree."
  [& body]
  `(app-db/with-worktree-scope (or (app-db/worktree-id) app-db/default-worktree-id) ~@body))

(mu/defn transform-table-remapping :- [:maybe (ms/InstanceOf :model/TransformTableRemapping)]
  "The TransformTableRemapping with `id`, or nil."
  [id :- ::transform-table-remapping.schema/id]
  (t2/select-one :model/TransformTableRemapping :id id))

(mu/defn transform-table-remappings :- [:sequential (ms/InstanceOf :model/TransformTableRemapping)]
  "The TransformTableRemappings of the current worktree, by ID."
  []
  (with-own-worktree-scope
    (t2/select :model/TransformTableRemapping {:order-by [[:id :asc]]})))

(mu/defn transform-table-remappings-of-databases :- [:sequential (ms/InstanceOf :model/TransformTableRemapping)]
  "The TransformTableRemappings of the Databases with `database-ids` in the current worktree."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (with-own-worktree-scope
    (app-db/select-batched #(t2/select :model/TransformTableRemapping :database_id [:in %]) database-ids)))

(mu/defn table-names :- [:sequential ::transform-table-remapping.schema/table-names]
  "The table names of the TransformTableRemappings of the Database with `database-id` in the current worktree, by ID."
  [database-id :- ::lib.schema.id/database]
  (with-own-worktree-scope
    (t2/select [:model/TransformTableRemapping :from_schema :from_table_name :to_schema :to_table_name]
               :database_id database-id
               {:order-by [[:id :asc]]})))

(mu/defn remapped-in-any-worktree? :- :boolean
  "Whether the Database with `database-id` has a TransformTableRemapping in any worktree."
  [database-id :- ::lib.schema.id/database]
  (app-db/with-all-worktrees-scope
    (t2/exists? :model/TransformTableRemapping :database_id database-id)))

;;; ------------------------------------------------- Other models ---------------------------------------------------

(mu/defn database :- [:maybe (ms/InstanceOf :model/Database)]
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn databases :- [:map-of ::lib.schema.id/database (ms/InstanceOf :model/Database)]
  "The Databases with `database-ids`, by ID."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (u/index-by :id (app-db/select-batched #(t2/select :model/Database :id [:in %]) database-ids)))

(mu/defn worktree-branch :- [:maybe :string]
  "The branch of the worktree with `worktree-id`, or nil."
  [worktree-id :- ms/PositiveInt]
  (t2/select-one-fn :branch :model/RemoteSyncWorktree :id worktree-id))

(mu/defn active-table-names-in-schema :- [:set :string]
  "The set of those of `candidate-names` that name an active Table of the Database with `database-id` in `schema`."
  [database-id     :- ::lib.schema.id/database
   schema          :- :string
   candidate-names :- [:sequential :string]]
  (set (app-db/select-batched-set #(t2/select-fn-set :name :model/Table
                                                     :db_id database-id :schema schema :active true :name [:in %])
                                  candidate-names)))
