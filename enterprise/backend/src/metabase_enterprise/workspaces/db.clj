(ns ^{:instrument/args true} metabase-enterprise.workspaces.db
  "Application database queries for the workspaces module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself."
  (:require
   [malli.util :as mut]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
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
   [:db     {:optional true} [:maybe :string]]
   [:schema {:optional true} [:maybe :string]]
   [:table  :string]])

;;; ------------------------------------------------- Database -------------------------------------------------

(mu/defn database
  "The Database with `database-id`, or nil."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn all-databases
  "Every Database."
  []
  (t2/select :model/Database))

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

(mu/defn active-table-schemas
  "The set of schemas of the active Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select-fn-set :schema :model/Table :db_id database-id :active true))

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

(mu/defn workspace-exists?
  "Whether a Workspace with `workspace-id` exists."
  [workspace-id :- ms/PositiveInt]
  (t2/exists? :model/Workspace :id workspace-id))

(mu/defn any-workspace-exists? :- :boolean
  "Whether any Workspace exists."
  []
  (t2/exists? :model/Workspace))

(mu/defn workspace
  "The Workspace with `workspace-id`, or nil."
  [workspace-id :- ms/PositiveInt]
  (t2/select-one :model/Workspace :id workspace-id))

(mu/defn workspace-by-name
  "The lowest-id Workspace named `workspace-name`, or nil."
  [workspace-name :- :string]
  (t2/select-one :model/Workspace :name workspace-name {:order-by [[:id :asc]]}))

(mu/defn workspaces
  "Every Workspace that this instance made for another instance, the ones with no remote sync worktree, ordered by id."
  []
  (t2/select :model/Workspace :worktree_id nil {:order-by [[:id :asc]]}))

(mu/defn workspace-of-another-instance? :- :boolean
  "Whether the Workspace with `workspace-id` exists and was made for another instance: it has no remote sync worktree."
  [workspace-id :- ms/PositiveInt]
  (t2/exists? :model/Workspace :id workspace-id :worktree_id nil))

(mu/defn worktree-workspace-id :- [:maybe ms/PositiveInt]
  "The id of the Workspace of the remote sync worktree with `worktree-id`, or nil."
  [worktree-id :- ms/PositiveInt]
  (t2/select-one-pk :model/Workspace :worktree_id worktree-id))

(mu/defn workspace-worktree-id :- [:maybe ms/PositiveInt]
  "The id of the remote sync worktree of the Workspace with `workspace-id`, or nil when it has none or does not exist."
  [workspace-id :- ms/PositiveInt]
  (t2/select-one-fn :worktree_id :model/Workspace :id workspace-id))

(mu/defn worktree-exists? :- :boolean
  "Whether the remote sync worktree with `worktree-id` exists."
  [worktree-id :- ms/PositiveInt]
  (t2/exists? :model/RemoteSyncWorktree :id worktree-id))

(mu/defn worktree-workspace-ids :- [:sequential ms/PositiveInt]
  "The ids of the Workspaces of the remote sync worktrees with `worktree-ids`, ordered by id."
  [worktree-ids :- [:sequential ms/PositiveInt]]
  (vec (sort (app-db/select-batched #(t2/select-pks-vec :model/Workspace :worktree_id [:in %]) worktree-ids))))

(mu/defn workspace-id-by-idempotency-key :- [:maybe ms/PositiveInt]
  "The id of the Workspace that `creator-id` created with `idempotency-key`, or nil."
  [creator-id      :- ::lib.schema.id/user
   idempotency-key :- :string]
  (t2/select-one-pk :model/Workspace :creator_id creator-id :idempotency_key idempotency-key))

(mu/defn insert-workspace!
  "Insert a Workspace and return its id. Throws a duplicate-key error when `creator-id` already has a Workspace with
  `idempotency-key`, or when the remote sync worktree with `worktree-id` already has a Workspace."
  [workspace-name  :- :string
   creator-id      :- [:maybe ::lib.schema.id/user]
   idempotency-key :- [:maybe :string]
   worktree-id     :- [:maybe ms/PositiveInt]]
  (t2/insert-returning-pk! :model/Workspace {:name            workspace-name
                                             :creator_id      creator-id
                                             :idempotency_key idempotency-key
                                             :worktree_id     worktree-id}))

(mu/defn update-workspace-name!
  "Rename the Workspace with `workspace-id`."
  [workspace-id   :- ms/PositiveInt
   workspace-name :- :string]
  (t2/update! :model/Workspace :id workspace-id {:name workspace-name}))

(mu/defn delete-workspace!
  "Delete the Workspace with `workspace-id`."
  [workspace-id :- ms/PositiveInt]
  (t2/delete! :model/Workspace :id workspace-id))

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

(mu/defn worktree-workspace-database :- [:maybe [:map {:closed true}
                                                 [:output_namespace :string]
                                                 [:database_details :map]]]
  "The output namespace and the login details of the `:provisioned` WorkspaceDatabase of the Database with
  `database-id` in the Workspace of the remote sync worktree with `worktree-id`, or nil."
  [worktree-id :- ms/PositiveInt
   database-id :- ::lib.schema.id/database]
  (t2/select-one [:model/WorkspaceDatabase :output_namespace :database_details]
                 :database_id database-id
                 :status      :provisioned
                 :workspace_id [:in ^:allow-subquery {:select [:id]
                                                      :from   [(t2/table-name :model/Workspace)]
                                                      :where  [:= :worktree_id worktree-id]}]))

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

(mu/defn database-id-with-active-workspace-databases :- [:maybe ::lib.schema.id/database]
  "The id of one of the Databases with `database-ids` that has a WorkspaceDatabase that is not `:unprovisioned`, or
  nil."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (first (sort (app-db/select-batched #(some-> (t2/select-one-fn :database_id :model/WorkspaceDatabase
                                                                 :database_id [:in %]
                                                                 :status [:not= :unprovisioned]
                                                                 {:order-by [[:database_id :asc]]})
                                               vector)
                                      database-ids))))

(mu/defn delete-unprovisioned-workspace-databases-of-databases!
  "Delete the `:unprovisioned` WorkspaceDatabases of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/WorkspaceDatabase :database_id [:in %] :status :unprovisioned) database-ids))

;;; ---------------------------------------------- TableRemapping ----------------------------------------------

(mu/defn table-remappings
  "Every TableRemapping, ordered by id."
  []
  (t2/select :model/TableRemapping {:order-by [[:id :asc]]}))

(mu/defn worktree-has-table-remappings? :- :boolean
  "Whether the remote sync worktree of this thread has a TableRemapping, in any Database."
  []
  (t2/exists? :model/TableRemapping))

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
                 :from_db         (:db from-spec)
                 :from_schema     (:schema from-spec)
                 :from_table_name (:table from-spec)))

(mu/defn upsert-table-remapping!
  "Make the TableRemapping from `from-spec` point at `to-spec`: insert it, or update one that points elsewhere, such as
  a row left from an earlier workspace schema, which also unlinks it. Leaves a row that already points at `to-spec`
  untouched. Keyed on the unique constraint `(database_id, from_db, from_schema, from_table_name)`:
  [[app-db/update-or-insert!]] retries the lookup when a concurrent insert wins the race."
  [database-id :- ::lib.schema.id/database
   from-spec   :- ::table-spec
   to-spec     :- ::table-spec]
  (let [to-columns {:to_db         (:db to-spec)
                    :to_schema     (:schema to-spec)
                    :to_table_name (:table to-spec)}]
    (app-db/update-or-insert!
     :model/TableRemapping
     {:database_id     database-id
      :from_db         (:db from-spec)
      :from_schema     (:schema from-spec)
      :from_table_name (:table from-spec)}
     (fn [existing]
       (when (not= to-columns (select-keys existing (keys to-columns)))
         (cond-> to-columns
           ;; the ids name the Table of the copy that the row pointed at
           existing (assoc :from_table_id nil, :to_table_id nil, :synced_at nil)))))))

(def ^:private linked-clause
  "The condition that a TableRemapping is linked: it holds the ids of the Tables of both its target and its copy."
  [:and [:not= :from_table_id nil] [:not= :to_table_id nil]])

(mr/def ::linked-table-remapping
  "A linked TableRemapping: its id, its Database, the Tables of its target and its copy, and when the copy was last
  synced."
  [:map {:closed true}
   [:id            ms/PositiveInt]
   [:database_id   ::lib.schema.id/database]
   [:from_table_id ::lib.schema.id/table]
   [:to_table_id   ::lib.schema.id/table]
   [:synced_at     [:maybe ms/TemporalInstant]]])

(def ^:private linked-columns
  [:model/TableRemapping :id :database_id :from_table_id :to_table_id :synced_at])

(mu/defn unlinked-table-remappings :- [:sequential [:map
                                                    [:id              ms/PositiveInt]
                                                    [:database_id     ::lib.schema.id/database]
                                                    [:from_schema     [:maybe :string]]
                                                    [:from_table_name :string]]]
  "The TableRemappings of the worktree of this thread that are not linked, ordered by id."
  []
  (t2/select [:model/TableRemapping :id :database_id :from_schema :from_table_name]
             {:where    [:not linked-clause]
              :order-by [[:id :asc]]}))

(mu/defn linked-copy-table-ids :- [:set ::lib.schema.id/table]
  "The ones of the Tables with `table-ids` that a TableRemapping of any worktree is linked to as its copy."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/with-all-worktrees-scope
    (into #{}
          (map :to_table_id)
          (app-db/select-batched #(t2/select [(t2/table-name :model/TableRemapping) :to_table_id]
                                             {:where [:and [:in :to_table_id %] linked-clause]})
                                 table-ids))))

(mu/defn copy-table-ids-at :- [:sequential ::lib.schema.id/table]
  "The ids of the Tables that are copies, in the workspace of the worktree with `worktree-id`, of the table with
  `schema` and `table-name` of the Database with `database-id`, linked or not."
  [database-id :- ::lib.schema.id/database
   schema      :- [:maybe :string]
   table-name  :- :string
   worktree-id :- pos-int?]
  (app-db/with-all-worktrees-scope
    (into []
          (map :id)
          (t2/select [(t2/table-name :model/Table) :id]
                     {:where [:and
                              [:= :db_id database-id]
                              [:= :schema schema]
                              [:= :name table-name]
                              [:= :remapping_worktree_id worktree-id]]}))))

(mu/defn copy-table-ids-at-places :- [:sequential ::lib.schema.id/table]
  "The ids of the Tables that are copies, linked or not, at `places`: each the id of a Database, the schema and the
  name of a table of it, and the id of the worktree whose workspace has the copy."
  [places :- [:sequential [:tuple ::lib.schema.id/database [:maybe :string] :string pos-int?]]]
  (let [place? (set places)]
    (app-db/with-all-worktrees-scope
      (into []
            (comp (filter (comp place? (juxt :db_id :schema :name :remapping_worktree_id)))
                  (map :id))
            (app-db/select-batched #(t2/select [(t2/table-name :model/Table)
                                                :id :db_id :schema :name :remapping_worktree_id]
                                               {:where [:and [:in :db_id %] [:not= :remapping_worktree_id nil]]})
                                   (into [] (comp (map first) (distinct)) places))))))

(mu/defn linked-table-remappings-of-databases :- [:sequential ::linked-table-remapping]
  "The linked TableRemappings of the Databases with `database-ids`, ordered by id."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/select-batched #(t2/select linked-columns {:where    [:and [:in :database_id %] linked-clause]
                                                     :order-by [[:id :asc]]})
                         database-ids))

(mu/defn linked-table-remappings-by-ids :- [:sequential ::linked-table-remapping]
  "The linked ones of the TableRemappings with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select linked-columns {:where [:and [:in :id %] linked-clause]}) ids))

(mr/def ::locked-table-remapping
  "A TableRemapping as a write that locks it reads it: its id, its worktree, its Database, the schema and the name of
  its target, and the Tables of its target and of its copy, which a linked one has."
  [:map {:closed true}
   [:id              ms/PositiveInt]
   [:worktree_id     pos-int?]
   [:database_id     ::lib.schema.id/database]
   [:from_schema     :string]
   [:from_table_name :string]
   [:from_table_id   [:maybe ::lib.schema.id/table]]
   [:to_table_id     [:maybe ::lib.schema.id/table]]])

(defn- select-for-update
  "The TableRemappings of the worktree of this thread that match the Toucan conditions `conditions`, locked until the
  end of the transaction."
  [& conditions]
  ;; rows read through the model have no `worktree_id`
  (apply t2/select
         [(t2/table-name :model/TableRemapping)
          :id :worktree_id :database_id :from_schema :from_table_name :from_table_id :to_table_id]
         (concat conditions [{:for :update}])))

(mu/defn table-remappings-for-update :- [:sequential ::locked-table-remapping]
  "The TableRemappings with `ids`, locked until the end of the transaction."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(select-for-update :id [:in %]) ids))

(mu/defn table-remapping-for-update :- [:sequential ::locked-table-remapping]
  "The TableRemapping of the Database with `database-id` whose source is `from-spec`, if any, locked until the end of
  the transaction."
  [database-id :- ::lib.schema.id/database
   from-spec   :- ::table-spec]
  ;; the model reads an absent level as `""`, which the column holds; this read does not go through the model
  (select-for-update :database_id     database-id
                     :from_db         (or (:db from-spec) "")
                     :from_schema     (or (:schema from-spec) "")
                     :from_table_name (:table from-spec)))

(mu/defn table-remappings-of-databases-for-update :- [:sequential ::locked-table-remapping]
  "The TableRemappings of the Databases with `database-ids`, locked until the end of the transaction."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/select-batched #(select-for-update :database_id [:in %]) database-ids))

(mu/defn table-remappings-into-for-update :- [:sequential ::locked-table-remapping]
  "The TableRemappings of the Database with `database-id` whose copy is in the `(to-db, to-schema)` namespace, locked
  until the end of the transaction."
  [database-id :- ::lib.schema.id/database
   to-db       :- :string
   to-schema   :- :string]
  (select-for-update :database_id database-id :to_db to-db :to_schema to-schema))

(mu/defn all-table-remappings-for-update :- [:sequential ::locked-table-remapping]
  "Every TableRemapping of the worktree of this thread, locked until the end of the transaction."
  []
  (select-for-update))

(mu/defn link-table-remappings! :- :nil
  "Set the Tables of the target and of the copy of each TableRemapping of `links`, and `synced-at` as the time of the
  last sync of each copy."
  [links     :- [:sequential [:map {:closed true}
                              [:id            ms/PositiveInt]
                              [:from_table_id ::lib.schema.id/table]
                              [:to_table_id   ::lib.schema.id/table]]]
   synced-at :- (ms/InstanceOfClass java.time.OffsetDateTime)]
  (app-db/update-grouped! :model/TableRemapping (mapv #(assoc % :synced_at synced-at) links))
  nil)

;;; ------------------------------------------------- Link columns -------------------------------------------------

;; The Table and Field rows of the copy of a TableRemapping carry the worktree of the remapping from their insert on,
;; and a link names on them the rows of the target that they stand in for. The write functions of `:model/Table` and
;; `:model/Field` write those columns. These functions read the rows of targets and of the copies of any worktree, so
;; they read in the scope of every worktree, which filters no row.

(mu/defn stored-fields-of-tables :- [:sequential [:map {:closed true}
                                                  [:id                ::lib.schema.id/field]
                                                  [:table_id          ::lib.schema.id/table]
                                                  [:name              :string]
                                                  [:parent_id         [:maybe ::lib.schema.id/field]]
                                                  [:database_position [:maybe :int]]
                                                  [:active            :boolean]]]
  "The Field rows of the Tables with `table-ids`, Tables of targets or of copies, active or not, nested ones too,
  each with its `:id`, `:table_id`, `:name`, `:parent_id`, `:database_position` and `:active`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/with-all-worktrees-scope
    (app-db/select-batched #(t2/select [:model/Field :id :table_id :name :parent_id :database_position :active]
                                       :table_id [:in %])
                           table-ids)))

(mu/defn active-copy-table? :- :boolean
  "Whether the Table with `table-id`, the Table of a copy, is active."
  [table-id :- ::lib.schema.id/table]
  (app-db/with-all-worktrees-scope
    (t2/exists? (t2/table-name :model/Table) :id table-id :remapping_worktree_id [:not= nil] :active true)))

(mu/defn copy-worktree-ids :- [:map-of ::lib.schema.id/table pos-int?]
  "The worktree of the copy that each of the Tables with `table-ids` is the Table of, by Table id, without the Tables
  that are no part of a copy."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (app-db/with-all-worktrees-scope
    (into {}
          (map (juxt :id :remapping_worktree_id))
          (app-db/select-batched #(t2/select [(t2/table-name :model/Table) :id :remapping_worktree_id]
                                             :id                    [:in %]
                                             :remapping_worktree_id [:not= nil])
                                 table-ids))))

(mu/defn copy-fields :- [:sequential [:map {:closed true}
                                      [:id                        ::lib.schema.id/field]
                                      [:remapping_target_field_id ::lib.schema.id/field]
                                      [:remapping_worktree_id     pos-int?]]]
  "The Fields of the copies of the worktree with `worktree-id` that stand in for the Fields with `field-ids`, each
  with its `:id` and its link columns."
  [field-ids   :- [:set ::lib.schema.id/field]
   worktree-id :- pos-int?]
  (app-db/with-all-worktrees-scope
    (app-db/select-batched #(t2/select [(t2/table-name :model/Field)
                                        :id :remapping_target_field_id :remapping_worktree_id]
                                       :remapping_target_field_id [:in %]
                                       :remapping_worktree_id     worktree-id)
                           field-ids)))

(mu/defn stored-top-level-fields :- [:sequential (ms/InstanceOf :model/Field)]
  "The stored top-level Fields of the Table with `table-id`, a Table that is no part of a copy, active or not, ordered
  by position and id."
  [table-id :- ::lib.schema.id/table]
  (app-db/with-stored-rows-scope
    (t2/select :model/Field :table_id table-id :parent_id nil {:order-by [[:database_position :asc] [:id :asc]]})))

(mu/defn delete-table-remappings! :- :int
  "Delete the TableRemappings with `ids`, returning the number of rows deleted."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/TableRemapping :id [:in %]) ids))
