(ns ^{:instrument/args true} metabase-enterprise.workspaces.db
  "Application database queries for the workspaces module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself."
  (:require
   [malli.util :as mut]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouses.schema :as warehouses.schema]
   [toucan2.core :as t2]))

(mr/def ::status
  [:enum :unprovisioned :provisioning :provisioned :deprovisioning :teardown_failed :never_started])

(mr/def ::workspace-database.update
  "What an update of a WorkspaceDatabase takes: its `:id` and the columns to change, each optional."
  [:map {:closed true}
   [:id               ms/PositiveInt]
   [:workspace_id     {:optional true} ms/PositiveInt]
   [:database_id      {:optional true} ::lib.schema.id/database]
   [:input_schemas    {:optional true} [:sequential :string]]
   [:database_details {:optional true} ::warehouses.schema/database.connection-details]
   [:output_namespace {:optional true} :string]
   [:status           {:optional true} ::status]
   [:updated_at       {:optional true} (ms/InstanceOfClass java.time.OffsetDateTime)]])

(mr/def ::workspace-database.create
  "What creating a WorkspaceDatabase takes: the columns of an update without the `:id`, and its Workspace, Database,
  input schemas, connection details and output namespace."
  [:merge
   (mut/dissoc ::workspace-database.update :id)
   [:map
    [:workspace_id     ms/PositiveInt]
    [:database_id      ::lib.schema.id/database]
    [:input_schemas    [:sequential :string]]
    [:database_details ::warehouses.schema/database.connection-details]
    [:output_namespace :string]]])

(mr/def ::table-spec
  [:map {:closed true}
   [:schema {:optional true} [:maybe :string]]
   [:table  :string]])

;;; ------------------------------------------------- Database -------------------------------------------------

(mu/defn database
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn database-engine
  "The `:engine` of the Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one-fn :engine :model/Database :id database-id))

(mu/defn databases
  "The Databases with ids in `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/select-batched #(t2/select :model/Database :id [:in %]) database-ids))

(mu/defn database-id->database
  "Map of id to Database for the ids in `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/select-batched-map #(t2/select-pk->fn identity :model/Database :id [:in %]) database-ids))

(mu/defn database-ids-by-name-and-engine :- [:map-of [:tuple :string :keyword] [:sequential ::lib.schema.id/database]]
  "The ids of the Databases with one of `database-names`, by `[name engine]`, without database routing destinations."
  [database-names :- [:sequential :string]]
  (u/group-by (juxt :name :engine) :id
              (app-db/select-batched #(t2/select [:model/Database :id :name :engine]
                                                 :name [:in %] :router_database_id nil)
                                     database-names)))

(mu/defn active-table-schemas
  "The set of schemas of the active Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select-fn-set :schema :model/Table :db_id database-id :active true))

(mu/defn active-table-names-in-schema
  "The set of those of `table-names` that name an active Table of the Database with `database-id` in `schema`."
  [database-id :- ::lib.schema.id/database
   schema      :- :string
   table-names :- [:sequential :string]]
  (set (app-db/select-batched-set #(t2/select-fn-set :name :model/Table
                                                     :db_id database-id :schema schema :active true :name [:in %])
                                  table-names)))

(mu/defn sample-database-exists?
  "Whether the sample Database exists."
  []
  (t2/exists? :model/Database :is_sample true))

(mu/defn stub-candidate-databases
  "Databases other than the sample, audit and routing-destination ones whose ids are not in `excluded-ids`."
  [excluded-ids :- [:sequential ::lib.schema.id/database]]
  (t2/select :model/Database
             {:where [:and
                      [:= :is_sample false]
                      [:= :is_audit  false]
                      [:= :router_database_id nil]
                      (if (seq excluded-ids)
                        [:not-in :id excluded-ids]
                        true)]}))

;;; ------------------------------------------------- Workspace ------------------------------------------------

;; A Workspace with a `worktree_id` was given to a worktree of this instance, which does not own its warehouse objects.
;; The functions here that take a workspace id or a name find only the ones without, which this instance made.

(mu/defn workspace-exists?
  "Whether this instance made a Workspace with `workspace-id`."
  [workspace-id :- ms/PositiveInt]
  (t2/exists? :model/Workspace :id workspace-id :worktree_id nil))

(mu/defn workspace
  "The Workspace with `workspace-id` that this instance made, or nil."
  [workspace-id :- ms/PositiveInt]
  (t2/select-one :model/Workspace :id workspace-id :worktree_id nil))

(mu/defn workspace-by-name
  "The lowest-id Workspace named `workspace-name` that this instance made, or nil."
  [workspace-name :- :string]
  (t2/select-one :model/Workspace :name workspace-name :worktree_id nil {:order-by [[:id :asc]]}))

(mu/defn workspaces
  "Every Workspace that this instance made, ordered by id."
  []
  (t2/select :model/Workspace :worktree_id nil {:order-by [[:id :asc]]}))

(mu/defn worktree-exists?
  "Whether a remote sync worktree with `worktree-id` exists."
  [worktree-id :- ms/PositiveInt]
  (t2/exists? :model/RemoteSyncWorktree :id worktree-id))

(mu/defn lock-worktree! :- :nil
  "Lock the row of the remote sync worktree with `worktree-id` for update until the transaction ends."
  [worktree-id :- ms/PositiveInt]
  (t2/query {:select [:id]
             :from   [(t2/table-name :model/RemoteSyncWorktree)]
             :where  [:= :id worktree-id]
             :for    [:update]})
  nil)

(mu/defn worktree-workspace
  "The Workspace of the remote sync worktree with `worktree-id`, or nil."
  [worktree-id :- ms/PositiveInt]
  (t2/select-one :model/Workspace :worktree_id worktree-id))

(defn- worktree-workspace-id-query
  "The query for the id of the Workspace of the remote sync worktree with `worktree-id`."
  [worktree-id]
  ^:allow-subquery {:select [:id]
                    :from   [(t2/table-name :model/Workspace)]
                    :where  [:= :worktree_id worktree-id]})

(mu/defn worktree-workspace-databases :- [:sequential [:map {:closed true}
                                                       [:database_id      ::lib.schema.id/database]
                                                       [:output_namespace :string]
                                                       [:database_details :map]]]
  "The id, output namespace and login of each Database in the Workspace of the remote sync worktree with `worktree-id`."
  [worktree-id :- ms/PositiveInt]
  (t2/select [:model/WorkspaceDatabase :database_id :output_namespace :database_details]
             :workspace_id [:in (worktree-workspace-id-query worktree-id)]))

(mu/defn insert-worktree-workspace! :- ms/PositiveInt
  "Insert the Workspace of the remote sync worktree with `worktree-id` and return its id."
  [worktree-id    :- ms/PositiveInt
   workspace-name :- :string
   creator-id     :- [:maybe ::lib.schema.id/user]]
  (t2/insert-returning-pk! :model/Workspace {:name        workspace-name
                                             :creator_id  creator-id
                                             :worktree_id worktree-id}))

(mu/defn delete-worktree-workspace!
  "Delete the Workspace of the remote sync worktree with `worktree-id`, and with it its WorkspaceDatabases."
  [worktree-id :- ms/PositiveInt]
  (t2/delete! :model/Workspace :worktree_id worktree-id))

(mu/defn workspace-id-by-idempotency-key :- [:maybe ms/PositiveInt]
  "The id of the Workspace that `creator-id` created with `idempotency-key`, or nil."
  [creator-id      :- ::lib.schema.id/user
   idempotency-key :- :string]
  (t2/select-one-pk :model/Workspace :creator_id creator-id :idempotency_key idempotency-key))

(mu/defn insert-workspace!
  "Insert a Workspace and return its id. Throws a duplicate-key error when its creator already has a Workspace with
  its idempotency key."
  [workspace :- [:map {:closed true}
                 [:name              :string]
                 [:creator_id        [:maybe ::lib.schema.id/user]]
                 [:idempotency_key   [:maybe :string]]
                 [:base_workspace_id [:maybe ms/PositiveInt]]]]
  (t2/insert-returning-pk! :model/Workspace workspace))

(mu/defn ids-of-workspaces-built-on :- [:maybe [:sequential ms/PositiveInt]]
  "The ids of the Workspaces whose base is the Workspace with `workspace-id`, in order, or nil when there are none."
  [workspace-id :- ms/PositiveInt]
  (t2/select-pks-vec :model/Workspace :base_workspace_id workspace-id {:order-by [[:id :asc]]}))

(mu/defn provisioned-workspace-database
  "The `:provisioned` WorkspaceDatabase of the Workspace with `workspace-id` for the Database with `database-id`, or
  nil."
  [workspace-id :- ms/PositiveInt
   database-id  :- ::lib.schema.id/database]
  (t2/select-one :model/WorkspaceDatabase :workspace_id workspace-id :database_id database-id :status :provisioned))

(mu/defn update-workspace-name!
  "Rename the Workspace with `workspace-id` that this instance made."
  [workspace-id   :- ms/PositiveInt
   workspace-name :- :string]
  (t2/update! :model/Workspace {:id workspace-id :worktree_id nil} {:name workspace-name}))

(mu/defn delete-workspace!
  "Delete the Workspace with `workspace-id` that this instance made."
  [workspace-id :- ms/PositiveInt]
  (t2/delete! :model/Workspace :id workspace-id :worktree_id nil))

(mu/defn creators
  "The Users with ids in `user-ids`, with the columns a Workspace's `:creator` exposes."
  [user-ids :- [:sequential ::lib.schema.id/user]]
  (app-db/select-batched #(t2/select [:model/User :id :first_name :last_name :email :common_name] :id [:in %])
                         user-ids))

;;; --------------------------------------------- WorkspaceDatabase --------------------------------------------

(mu/defn workspace-database
  "The WorkspaceDatabase with `workspace-database-id`, or nil."
  [workspace-database-id :- ms/PositiveInt]
  (t2/select-one :model/WorkspaceDatabase :id workspace-database-id))

(mu/defn workspace-databases
  "The WorkspaceDatabases of the Workspace with `workspace-id`, ordered by id."
  [workspace-id :- ms/PositiveInt]
  (t2/select :model/WorkspaceDatabase :workspace_id workspace-id {:order-by [[:id :asc]]}))

(mu/defn workspace-databases-of-workspaces
  "The WorkspaceDatabases of the Workspaces with ids in `workspace-ids`, ordered by id."
  [workspace-ids :- [:sequential ms/PositiveInt]]
  (vec (sort-by :id (app-db/select-batched #(t2/select :model/WorkspaceDatabase :workspace_id [:in %]
                                                       {:order-by [[:id :asc]]})
                                           workspace-ids))))

(mu/defn workspace-databases-with-details
  "The id and the connection details of every WorkspaceDatabase, as the app DB stores them: the details are encrypted
  JSON text. It reads the table, not the WorkspaceDatabase model, so the caller decrypts each row by itself."
  []
  (t2/select [(t2/table-name :model/WorkspaceDatabase) :id :database_details]))

(mu/defn workspace-database-ids-with-status
  "The ids of the WorkspaceDatabases of the Workspace with `workspace-id` whose status is `status`."
  [workspace-id :- ms/PositiveInt
   status       :- ::status]
  (t2/select-pks-vec :model/WorkspaceDatabase :workspace_id workspace-id :status status))

(mu/defn insert-workspace-databases!
  "Insert `rows`."
  [rows :- [:sequential ::workspace-database.create]]
  (t2/insert! :model/WorkspaceDatabase rows))

(mu/defn update-workspace-database!
  "Apply `changes` to the WorkspaceDatabase with `workspace-database-id`."
  [workspace-database-id :- ms/PositiveInt
   changes               :- (mut/select-keys ::workspace-database.update
                                             [:input_schemas :output_namespace :database_details :status :updated_at])]
  (t2/update! :model/WorkspaceDatabase {:id workspace-database-id} changes))

(mu/defn transition-workspace-database!
  "Set the status of the WorkspaceDatabase with `workspace-database-id` to `to-status` if it is `from-status`, and its
  `updated_at` to this instance's current time. Returns the number of rows updated."
  [workspace-database-id :- ms/PositiveInt
   from-status           :- ::status
   to-status             :- ::status]
  (t2/update! :model/WorkspaceDatabase {:id workspace-database-id :status from-status}
              {:status to-status :updated_at (mi/current-timestamp)}))

(mu/defn transition-workspace-database-at!
  "Set the status of the WorkspaceDatabase with `workspace-database-id` to `to-status`, and its `updated_at` to
  `updated-at`, if its status is `from-status`. The `UPDATE` statement carries the status condition, so of two
  concurrent calls from the same status only one updates the row. Returns the number of rows updated."
  [workspace-database-id :- ms/PositiveInt
   from-status           :- ::status
   to-status             :- ::status
   updated-at            :- (ms/InstanceOfClass java.time.OffsetDateTime)]
  (t2/update! :model/WorkspaceDatabase
              {:id workspace-database-id :status from-status}
              {:status to-status :updated_at updated-at}))

(mu/defn transition-workspace-databases!
  "Set the status of every WorkspaceDatabase of the Workspace with `workspace-id` that is `from-status` to
  `to-status`, and its `updated_at` to this instance's current time. Returns the number of rows updated."
  [workspace-id :- ms/PositiveInt
   from-status  :- ::status
   to-status    :- ::status]
  (t2/update! :model/WorkspaceDatabase {:workspace_id workspace-id :status from-status}
              {:status to-status :updated_at (mi/current-timestamp)}))

(mu/defn delete-workspace-database!
  "Delete the WorkspaceDatabase with `workspace-database-id`."
  [workspace-database-id :- ms/PositiveInt]
  (t2/delete! :model/WorkspaceDatabase :id workspace-database-id))

(mu/defn delete-workspace-databases!
  "Delete the WorkspaceDatabases with ids in `workspace-database-ids`."
  [workspace-database-ids :- [:sequential ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/WorkspaceDatabase :id [:in %]) workspace-database-ids))

(mu/defn workspace-has-active-databases?
  "Whether the Workspace with `workspace-id` has a WorkspaceDatabase that is not `:unprovisioned`."
  [workspace-id :- ms/PositiveInt]
  (t2/exists? :model/WorkspaceDatabase :workspace_id workspace-id :status [:not= :unprovisioned]))

(mu/defn workspace-has-in-flight-databases?
  "Whether the Workspace with `workspace-id` has a WorkspaceDatabase that is `:provisioning` or `:deprovisioning`, and
  any of its WorkspaceDatabases, whatever its status, was last updated after `since`."
  [workspace-id :- ms/PositiveInt
   since        :- (ms/InstanceOfClass java.time.OffsetDateTime)]
  (t2/exists? :model/WorkspaceDatabase
              :workspace_id workspace-id
              :status       [:in [:provisioning :deprovisioning]]
              {:where [:exists ^:allow-subquery {:select [1]
                                                 :from   [[(t2/table-name :model/WorkspaceDatabase) :any_wsd]]
                                                 :where  [:and
                                                          [:= :any_wsd.workspace_id workspace-id]
                                                          [:> :any_wsd.updated_at since]]}]}))

(mu/defn workspace-has-unfinished-databases-since?
  "Whether the Workspace with `workspace-id` has a WorkspaceDatabase that is `:unprovisioned`, `:provisioning` or
  `:deprovisioning`, and any of its WorkspaceDatabases, whatever its status, was last updated after `since`."
  [workspace-id :- ms/PositiveInt
   since        :- (ms/InstanceOfClass java.time.OffsetDateTime)]
  (t2/exists? :model/WorkspaceDatabase
              :workspace_id workspace-id
              :status       [:in [:unprovisioned :provisioning :deprovisioning]]
              {:where [:exists ^:allow-subquery {:select [1]
                                                 :from   [[(t2/table-name :model/WorkspaceDatabase) :any_wsd]]
                                                 :where  [:and
                                                          [:= :any_wsd.workspace_id workspace-id]
                                                          [:> :any_wsd.updated_at since]]}]}))

(mu/defn database-has-workspace-databases?
  "Whether any WorkspaceDatabase references the Database with `database-id`, whatever its status."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/WorkspaceDatabase :database_id database-id))

(defn- workspace-ids-query
  "A subquery of the ids of the Workspaces that `where` keeps."
  [where]
  ^:allow-subquery {:select [:id] :from [(t2/table-name :model/Workspace)] :where where})

(mu/defn database-id-with-active-workspace-databases :- [:maybe ::lib.schema.id/database]
  "The id of one of the Databases with `database-ids` that has a WorkspaceDatabase that is not `:unprovisioned`, in a
  Workspace that this instance made, or nil."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (first (sort (app-db/select-batched #(some-> (t2/select-one-fn :database_id :model/WorkspaceDatabase
                                                                 :database_id [:in %]
                                                                 :status [:not= :unprovisioned]
                                                                 :workspace_id [:in (workspace-ids-query [:= :worktree_id nil])]
                                                                 {:order-by [[:database_id :asc]]})
                                               vector)
                                      database-ids))))

(mu/defn delete-ownerless-workspace-databases-of-databases!
  "Delete the WorkspaceDatabases of the Databases with `database-ids` that name no warehouse objects of this instance:
  the `:unprovisioned` ones, and the ones of the Workspaces of remote sync worktrees."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/sum-batched app-db/delete-partition-size
                      #(t2/delete! :model/WorkspaceDatabase
                                   :database_id [:in %]
                                   {:where [:or
                                            [:= :status "unprovisioned"]
                                            [:in :workspace_id (workspace-ids-query [:not= :worktree_id nil])]]})
                      database-ids))

;;; ---------------------------------------------- TableRemapping ----------------------------------------------

(mu/defn table-remapping-database-ids :- [:set ::lib.schema.id/database]
  "The ids of the Databases that have a TableRemapping."
  []
  ;; `select-fn-set` returns nil, not #{}, when there are no rows
  (set (t2/select-fn-set :database_id :model/TableRemapping)))

(mu/defn table-remappings-exist?
  "Whether the Database with `database-id` has a TableRemapping."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/TableRemapping :database_id database-id))

(mu/defn table-remappings-of-database
  "The TableRemappings of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select :model/TableRemapping :database_id database-id))

(mu/defn table-remapping
  "The TableRemapping of the Database with `database-id` whose source is `from-spec`, or nil."
  [database-id :- ::lib.schema.id/database
   from-spec   :- ::table-spec]
  (t2/select-one :model/TableRemapping
                 :database_id     database-id
                 :from_schema     (:schema from-spec)
                 :from_table_name (:table from-spec)))

(mu/defn upsert-table-remapping!
  "Make the TableRemapping from `from-spec` point at `to-spec`: insert it, or update one that points elsewhere, such as
  a row left from an earlier workspace schema. Leaves a row that already points at `to-spec` untouched. Keyed on the
  unique constraint `(database_id, from_schema, from_table_name, worktree_id)`: [[app-db/update-or-insert!]] retries
  the lookup when a concurrent insert wins the race."
  [database-id :- ::lib.schema.id/database
   from-spec   :- ::table-spec
   to-spec     :- ::table-spec]
  (let [to-columns {:to_schema     (:schema to-spec)
                    :to_table_name (:table to-spec)}]
    (app-db/update-or-insert!
     :model/TableRemapping
     {:database_id     database-id
      :from_schema     (:schema from-spec)
      :from_table_name (:table from-spec)}
     (fn [existing]
       (when (not= to-columns (select-keys existing (keys to-columns)))
         ;; the Table that it was linked to describes the copy at the earlier place
         (assoc to-columns :to_table_id nil))))))

(mu/defn link-table-remapping! :- :int
  "Set the Table ids of the TableRemapping of the Database with `database-id` from `from-spec` to `to-spec`, returning
  the number of rows found: 0 when there is no such remapping, or it points elsewhere."
  [database-id   :- ::lib.schema.id/database
   from-spec     :- ::table-spec
   to-spec       :- ::table-spec
   from-table-id :- ::lib.schema.id/table
   to-table-id   :- ::lib.schema.id/table]
  (t2/update! :model/TableRemapping
              :database_id     database-id
              :from_schema     (:schema from-spec)
              :from_table_name (:table from-spec)
              :to_schema       (:schema to-spec)
              :to_table_name   (:table to-spec)
              {:from_table_id from-table-id
               :to_table_id   to-table-id}))

(mu/defn delete-table-remapping!
  "Delete the TableRemapping of the Database with `database-id` whose source is `from-spec`. Returns the number of
  rows deleted."
  [database-id :- ::lib.schema.id/database
   from-spec   :- ::table-spec]
  (t2/delete! :model/TableRemapping
              :database_id     database-id
              :from_schema     (:schema from-spec)
              :from_table_name (:table from-spec)))

(mu/defn delete-table-remappings-of-database!
  "Delete the TableRemappings of the Database with `database-id`. Returns the number of rows deleted."
  [database-id :- ::lib.schema.id/database]
  (t2/delete! :model/TableRemapping :database_id database-id))

(mu/defn delete-table-remappings-of-databases!
  "Delete the TableRemappings of the Databases with `database-ids`, returning the number of rows deleted."
  [database-ids :- [:sequential {:min 1} ::lib.schema.id/database]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/TableRemapping :database_id [:in %]) database-ids))

(mu/defn delete-all-table-remappings!
  "Delete every TableRemapping that the scope of this thread reads."
  []
  (t2/delete! :model/TableRemapping))
