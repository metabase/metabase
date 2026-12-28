(ns ^{:instrument/args true} metabase-enterprise.remote-sync.db
  "Application database queries for the remote sync module, each a direct Toucan 2 call, so that no other namespace of
  the module runs a query itself."
  (:require
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.schema :as remote-sync.oss-schema]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [toucan2.core :as t2]))

(mu/defn checkout-worktree-id :- [:maybe ms/PositiveInt]
  "The id of the worktree the user with `user-id` checked out, or nil."
  [user-id :- ms/PositiveInt]
  (t2/select-one-fn :worktree_id :model/RemoteSyncWorktreeUser :user_id user-id))

(mu/defn worktree-by-id :- [:maybe ::remote-sync.schema/worktree]
  "The worktree with `worktree-id`, or nil."
  [worktree-id :- ms/PositiveInt]
  (t2/select-one :model/RemoteSyncWorktree :id worktree-id))

(mu/defn rows
  "All rows of `model` in the current worktree, with the columns its export takes, ordered by primary key."
  [model :- :keyword]
  (t2/select (into [model] (serialization/columns model))
             {:order-by [[(first (t2/primary-keys model)) :asc]]}))

(mu/defn rows-by-pks
  "The rows of `model` with the primary keys `pks`."
  [model :- :keyword
   pks   :- [:sequential [:or :int :string]]]
  (mdb/select-batched #(t2/select model (first (t2/primary-keys model)) [:in %]) pks))

(mu/defn synced-rows
  "The rows of `model` remote sync syncs, with `opts`, with the columns its export takes, ordered by primary key."
  [model :- :keyword
   opts  :- ::remote-sync.oss-schema/synced-filter-opts]
  (let [pk (first (t2/primary-keys model))]
    (t2/select (into [model] (map #(u/qualified-key :entity %)) (serialization/columns model))
               {:from     [[(t2/table-name model) :entity]]
                :where    (remote-sync/synced-filter-clause model :entity opts)
                :order-by [[(u/qualified-key :entity pk) :asc]]})))

(mu/defn synced-rows-exist? :- :boolean
  "Whether remote sync syncs any row of `model`, with `opts`."
  [model :- :keyword
   opts  :- ::remote-sync.oss-schema/synced-filter-opts]
  (t2/exists? model {:from  [[(t2/table-name model) :entity]]
                     :where (remote-sync/synced-filter-clause model :entity opts)}))

(mu/defn synced-count :- :int
  "The number of rows of `model` remote sync syncs, with `opts`."
  [model :- :keyword
   opts  :- ::remote-sync.oss-schema/synced-filter-opts]
  (t2/count model {:from  [[(t2/table-name model) :entity]]
                   :where (remote-sync/synced-filter-clause model :entity opts)}))

(mu/defn built-in-entity-ids :- [:set :string]
  "Those of the `entity-ids` of rows of `model` that every instance has."
  [model      :- :keyword
   entity-ids :- [:sequential :string]]
  (into #{}
        (map :entity_id)
        (mdb/select-batched #(t2/query {:select [:row.entity_id]
                                        :from   [[(t2/table-name model) :row]]
                                        :where  [:and
                                                 [:in :row.entity_id %]
                                                 (remote-sync/built-in-filter-clause model :row)]})
                            entity-ids)))

(mu/defn rows-not-built-in
  "The rows of `model` with the primary keys `pks` that not every instance has."
  [model :- :keyword
   pks   :- [:sequential [:or :int :string]]]
  (let [pk (u/qualified-key :row (first (t2/primary-keys model)))]
    (mdb/select-batched #(t2/select [model :row.*] {:from  [[(t2/table-name model) :row]]
                                                    :where [:and
                                                            [:in pk %]
                                                            [:not (remote-sync/built-in-filter-clause model :row)]]})
                        pks)))

(mu/defn collections
  "The Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select :model/Collection :id [:in %]) collection-ids))

(mu/defn synced-card-counts-by-type :- [:map-of :keyword :int]
  "The number of Cards remote sync syncs, with `opts`, by `:type`."
  [opts :- ::remote-sync.oss-schema/synced-filter-opts]
  (t2/select-fn->fn :type :count [:model/Card :type [[:count :*] :count]]
                    :id [:in (remote-sync/synced-ids-clause :model/Card opts)]
                    {:group-by [:type]}))

(mu/defn task
  "The RemoteSyncTask with `task-id`, or nil."
  [task-id :- ms/PositiveInt]
  (t2/select-one :model/RemoteSyncTask :id task-id))

(mu/defn task-cancelled?
  "The cancelled flag of the RemoteSyncTask with `task-id`."
  [task-id :- ms/PositiveInt]
  (t2/select-one-fn :cancelled :model/RemoteSyncTask :id task-id))

(def ^:private last-alive-at
  "The last sign of life of a task: its heartbeat, or its last progress report when it has no heartbeat yet."
  [:coalesce :last_heartbeat_at :last_progress_report_at])

(mu/defn current-task
  "The newest started, unfinished RemoteSyncTask whose owner was alive after `liveness-cutoff`, or nil."
  [liveness-cutoff :- ms/TemporalInstant]
  (t2/select-one :model/RemoteSyncTask
                 {:where    [:and
                             [:<> :started_at nil]
                             [:= :ended_at nil]
                             [:< liveness-cutoff last-alive-at]]
                  :limit    1
                  :order-by [[:started_at :desc]
                             [:id :desc]]}))

(mu/defn most-recent-task
  "The newest started RemoteSyncTask, or nil."
  []
  (t2/select-one :model/RemoteSyncTask
                 {:where    [:and
                             [:<> :started_at nil]]
                  :limit    1
                  :order-by [[:started_at :desc]
                             [:id :desc]]}))

(mu/defn last-synced-task
  "The newest RemoteSyncTask with a version and no conflicts, the last one that synced successfully, or nil."
  []
  (t2/select-one :model/RemoteSyncTask
                 {:where    [:and
                             [:<> nil :version]
                             [:= nil :conflicts]]
                  :limit    1
                  :order-by [[:started_at :desc]
                             [:id :desc]]}))

(mu/defn insert-task!
  "Insert `task` and return the new instance."
  [task :- ::remote-sync.schema/remote-sync-task.update]
  (t2/insert-returning-instance! :model/RemoteSyncTask task))

(mu/defn cancel-running-task!
  "Asks the RemoteSyncTask with `task-id` to stop, unless it already ended."
  [task-id :- ms/PositiveInt]
  (t2/update! :model/RemoteSyncTask {:id task-id :ended_at nil} {:cancelled true}))

(mu/defn update-task!
  "Apply `changes` to the RemoteSyncTask with `task-id`."
  [task-id :- ms/PositiveInt
   changes :- ::remote-sync.schema/remote-sync-task.update]
  (t2/update! :model/RemoteSyncTask :id task-id changes))

(mu/defn end-task!
  "Apply `changes` to the RemoteSyncTask with `task-id` and mark it ended now."
  [task-id :- ms/PositiveInt
   changes :- ::remote-sync.schema/remote-sync-task.update]
  (t2/update! :model/RemoteSyncTask :id task-id (assoc changes :ended_at [:now])))

(mu/defn report-task-progress!
  "Record `progress` for the RemoteSyncTask with `task-id`, stamping the progress report time."
  [task-id  :- ms/PositiveInt
   progress :- number?]
  (t2/update! :model/RemoteSyncTask :id task-id {:progress progress, :last_progress_report_at [:now]}))

(mu/defn touch-task!
  "Stamps the heartbeat of the RemoteSyncTask with `task-id` unless it ended, returning the number of rows updated."
  [task-id :- ms/PositiveInt]
  (t2/update! :model/RemoteSyncTask {:id task-id, :ended_at nil} {:last_heartbeat_at [:now]}))

(mu/defn supersede-stale-tasks! :- [:sequential ms/PositiveInt]
  "Cancels and ends with the error `message` the running RemoteSyncTasks last alive before `cutoff`, returning their
  ids."
  [cutoff  :- ms/TemporalInstant
   message :- :string]
  (let [stale [:and
               [:<> :started_at nil]
               [:= :ended_at nil]
               [:< last-alive-at cutoff]]
        ids   (vec (t2/select-pks-vec :model/RemoteSyncTask {:where stale}))]
    (when (seq ids)
      (t2/query {:update (t2/table-name :model/RemoteSyncTask)
                 :set    {:cancelled     true
                          :ended_at      [:now]
                          :error_message message}
                 :where  [:and stale [:in :id ids]]}))
    ids))

(mu/defn delete-remote-sync-tasks-for-cleanup!
  "Delete the RemoteSyncTasks started before `cutoff` but the one with `kept-id`, returning the number deleted."
  [cutoff  :- ms/TemporalInstant
   kept-id :- [:maybe ms/PositiveInt]]
  (t2/delete! :model/RemoteSyncTask {:where [:and [:< :started_at cutoff] [:not= :id kept-id]]}))

(mu/defn users-by-id
  "A map of User ID to User for `user-ids`."
  [user-ids :- [:sequential [:maybe ::lib.schema.id/user]]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/User :id [:in %]) user-ids))

(mu/defn worktree-users :- [:sequential :map]
  "The active users who checked out the worktrees with `worktree-ids`, each with the `worktree_id` they checked out."
  [worktree-ids :- [:sequential ms/PositiveInt]]
  (let [user (t2/table-name :model/User)
        col  (partial u/qualified-key user)]
    (t2/select [:model/User [(col :id) :id] (col :email) (col :first_name) (col :last_name) :wu.worktree_id]
               {:join     [[(t2/table-name :model/RemoteSyncWorktreeUser) :wu] [:= :wu.user_id (col :id)]]
                :where    [:and [:in :wu.worktree_id worktree-ids] [:= (col :is_active) true]]
                :order-by [[(col :id) :asc]]})))

(mu/defn worktrees :- [:sequential ::remote-sync.schema/worktree]
  "Every worktree, the default one first, then by branch."
  []
  (t2/select :model/RemoteSyncWorktree {:order-by [[:is_default :desc] [:branch :asc] [:id :asc]]}))

(mu/defn non-default-worktrees :- [:sequential ::remote-sync.schema/worktree]
  "Every worktree but the default one, by branch."
  []
  (t2/select :model/RemoteSyncWorktree :is_default false {:order-by [[:branch :asc] [:id :asc]]}))

(mu/defn worktree-branch :- [:maybe :string]
  "The branch of the worktree with `worktree-id`, or nil."
  [worktree-id :- ms/PositiveInt]
  (t2/select-one-fn :branch :model/RemoteSyncWorktree :id worktree-id))

(mu/defn insert-worktree! :- ::remote-sync.schema/worktree
  "Insert the worktree `worktree` and return it."
  [worktree :- ::remote-sync.schema/worktree.update]
  (t2/insert-returning-instance! :model/RemoteSyncWorktree worktree))

(mu/defn delete-worktrees! :- :nil
  "Delete the worktrees with `worktree-ids`, the database deleting their content and the checkouts of them."
  [worktree-ids :- [:sequential ms/PositiveInt]]
  (when (seq worktree-ids)
    (t2/delete! :model/RemoteSyncWorktree :id [:in worktree-ids]))
  nil)

(mu/defn delete-checkout!
  "Delete the checkout of the user with `user-id`, who then works in the main app."
  [user-id :- ms/PositiveInt]
  (t2/delete! :model/RemoteSyncWorktreeUser :user_id user-id))

(mu/defn delete-checkouts! :- :nil
  "Delete the checkouts of the users with `user-ids`, who then work in the default worktree."
  [user-ids :- [:sequential ms/PositiveInt]]
  (t2/delete! :model/RemoteSyncWorktreeUser :user_id [:in user-ids])
  nil)

(mu/defn insert-checkout!
  "Record that the user with `user-id` checked out the worktree with `worktree-id`."
  [user-id     :- ms/PositiveInt
   worktree-id :- ms/PositiveInt]
  (t2/insert! :model/RemoteSyncWorktreeUser {:user_id user-id :worktree_id worktree-id}))

(mu/defn insert-table-remapping! :- ::remote-sync.schema/table-remapping
  "Insert the RemoteSyncTableRemapping `remapping` and return it."
  [remapping :- ::remote-sync.schema/table-remapping.create]
  (t2/insert-returning-instance! :model/RemoteSyncTableRemapping remapping))

(mu/defn table-remapping-exists? :- :boolean
  "Whether one of the Tables with `table-ids` is the original or the replacement of a RemoteSyncTableRemapping of the
  current worktree."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (t2/exists? :model/RemoteSyncTableRemapping
              {:where [:or [:in :from_table_id table-ids] [:in :to_table_id table-ids]]}))

(mu/defn delete-table-remapping! :- :nil
  "Delete the RemoteSyncTableRemapping with `remapping-id`."
  [remapping-id :- ms/PositiveInt]
  (t2/delete! :model/RemoteSyncTableRemapping :id remapping-id)
  nil)

(mu/defn table-remapping :- [:maybe (ms/InstanceOf :model/RemoteSyncTableRemapping)]
  "The RemoteSyncTableRemapping of the current worktree with `remapping-id`, or nil."
  [remapping-id :- ms/PositiveInt]
  (t2/select-one :model/RemoteSyncTableRemapping :id remapping-id))

(mu/defn table-remappings :- [:sequential (ms/InstanceOf :model/RemoteSyncTableRemapping)]
  "The RemoteSyncTableRemappings of the current worktree, by id."
  []
  (t2/select :model/RemoteSyncTableRemapping {:order-by [[:id :asc]]}))

(mu/defn stored-tables :- [:map-of ::lib.schema.id/table (ms/InstanceOf :model/Table)]
  "The Tables with `table-ids` as they are stored, by id."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/with-default-worktree-scope
    (mdb/select-batched-map #(t2/select-pk->fn identity :model/Table :id [:in %]) table-ids)))

(mu/defn active-transform-run-exists? :- :boolean
  "Whether a transform is running in the current worktree."
  []
  (t2/exists? :model/TransformRun :is_active true))

(mu/defn forget-target-table! :- :nil
  "Clear what the last runs of the Transforms that wrote to the Table with `table-id` stored on them, as if they had
  never run, with a statement that publishes no event."
  [table-id :- ::lib.schema.id/table]
  (t2/update! (t2/table-name :model/Transform)
              {:target_table_id table-id}
              {:target_table_id nil, :last_checkpoint_value nil})
  nil)

(mu/defn replacement-table :- [:maybe ::warehouse-schema.schema/table]
  "The stored Table that replaces the Table with `original-id` in the current worktree, or nil."
  [original-id :- ::lib.schema.id/table]
  (when-let [table-id (t2/select-one-fn :to_table_id :model/RemoteSyncTableRemapping :from_table_id original-id)]
    (mdb/with-default-worktree-scope
      (t2/select-one :model/Table :id table-id))))

(mu/defn table-remapping-names :- [:sequential ::remote-sync.schema/table-remapping.names]
  "The stored names of the Tables of the Database with `database-id` that are replaced in the worktree with
  `worktree-id`, and those of their replacements."
  [worktree-id :- ms/PositiveInt
   database-id :- ::lib.schema.id/database]
  ;; the views that the worktree reads leave out the originals
  (mdb/with-all-worktrees-scope
    (let [table (t2/table-name :model/Table)]
      (t2/query {:select   [[:original.schema :from_schema]
                            [:original.name :from_name]
                            [:replacement.schema :to_schema]
                            [:replacement.name :to_name]]
                 :from     [[(t2/table-name :model/RemoteSyncTableRemapping) :remapping]]
                 :join     [[table :original]    [:= :original.id :remapping.from_table_id]
                            [table :replacement] [:= :replacement.id :remapping.to_table_id]]
                 :where    [:and
                            [:= :remapping.worktree_id worktree-id]
                            [:= :original.db_id database-id]]
                 :order-by [[:remapping.id :asc]]}))))

(mu/defn replacement-table-ids :- [:set ::lib.schema.id/table]
  "Those of `table-ids` whose Table replaces another one in any worktree."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/with-all-worktrees-scope
    (set (mdb/select-batched-set #(t2/select-fn-set :to_table_id :model/RemoteSyncTableRemapping :to_table_id [:in %])
                                 table-ids))))

(mu/defn replacement-tables-of-worktrees :- [:sequential ::warehouse-schema.schema/table]
  "The stored Tables that replace others in the worktrees with `worktree-ids`."
  [worktree-ids :- [:sequential ms/PositiveInt]]
  (let [table-ids (mdb/with-all-worktrees-scope
                    (mdb/select-batched-set
                     #(t2/select-fn-set :to_table_id :model/RemoteSyncTableRemapping :worktree_id [:in %])
                     worktree-ids))]
    (vec (vals (stored-tables (vec table-ids))))))

(mu/defn replacement-table? :- :boolean
  "Whether the Table with `table-id` replaces another one in any worktree."
  [table-id :- ::lib.schema.id/table]
  (mdb/with-all-worktrees-scope
    (t2/exists? :model/RemoteSyncTableRemapping :to_table_id table-id)))

(mu/defn fields-of-table :- [:sequential ::warehouse-schema.schema/field]
  "The stored Fields of the Table with `table-id`, active or not, except the defective duplicates: legacy rows with the
  name of another Field."
  [table-id :- ::lib.schema.id/table]
  (mdb/with-default-worktree-scope
    (t2/select :model/Field :table_id table-id :is_defective_duplicate false {:order-by [[:id :asc]]})))

(mu/defn database :- (ms/InstanceOf :model/Database)
  "The Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select-one :model/Database :id database-id))

(mu/defn databases :- [:sequential (ms/InstanceOf :model/Database)]
  "The Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (mdb/select-batched #(t2/select :model/Database :id [:in %]) database-ids))
