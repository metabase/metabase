(ns metabase-enterprise.remote-sync.api
  "`/api/ee/remote-sync` endpoints."
  (:require
   [clojure.set :as set]
   [metabase-enterprise.remote-sync.content :as content]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.merge :as remote-sync.merge]
   [metabase-enterprise.remote-sync.models.remote-sync-task :as remote-sync.task]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase-enterprise.remote-sync.sync :as sync]
   [metabase-enterprise.remote-sync.table-remapping :as table-remapping]
   [metabase-enterprise.remote-sync.tasks :as tasks]
   [metabase.analytics.core :as analytics]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.events.core :as events]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- check-configured
  "Throws a 400 when remote sync is not configured."
  []
  (api/check-400 (remote-sync.settings/git-sync-enabled) (tru "Git integration isn''t set up.")))

(defn- check-read-write
  "Throws a 400 on a read-only instance, which only pulls, in every worktree."
  []
  (api/check-400 (= :read-write (remote-sync.settings/git-sync-type))
                 (tru "A read-only instance can only pull.")))

(defn- check-writable
  "Throws a 400 unless the current request can push its branch, which it can't on a read-only instance, nor when its
  branch is the synced branch and that branch is read-only."
  []
  (check-read-write)
  (let [branch (remote-sync.settings/branch)]
    (api/check-400 (not (and (remote-sync.settings/git-sync-branch-read-only)
                             (= branch (remote-sync.settings/git-sync-branch))))
                   (tru "The branch {0} is read-only. Changes reach it only through a reviewed pull request." branch))))

(defn- check-worktrees-enabled
  "Throws a 400 when this instance syncs with a folder, which has no branches for worktrees to check out."
  []
  (api/check-400 (remote-sync.settings/worktrees-enabled?)
                 (tru "An instance in the folder mode has no branches, so it has no worktrees.")))

(defn- started
  "`task`, throwing a 400 when it is nil because another task is running."
  [task]
  (api/check-400 task (tru "A sync is already running. Try again when it finishes.")))

(defn- compare-local-documents
  "Calls `f` with three arguments: `repo`, the documents of the tree of the last sync (none when `repo` lacks the
  version of the last sync), and the documents of the synced content of the app DB. Returns what `f` returns."
  [repo f]
  (let [base-version (tasks/base-version)
        known?       #(protocol/has-version? repo base-version)]
    (when (and base-version (not (known?)))
      (protocol/fetch! repo))
    (sync/retry-when-changed
     #(let [ours (content/local-documents)]
        (f repo (content/tree-documents repo (when (and base-version (known?)) base-version) ours) ours)))))

(defn- dirty?
  "Whether the synced content of the app DB changed since the last sync; always false when the repository keeps no
  history."
  []
  (with-open [repo (remote-sync.settings/repository)]
    (and (protocol/keeps-history? repo)
         (boolean (seq (compare-local-documents repo (fn [_repo base ours] (sync/changed-keys ours base))))))))

(defn- local-changes
  "The changes to the synced content of the app DB since the last sync, all of it when the repository lacks the version
  of the last sync; none when the repository keeps no history."
  []
  (with-open [repo (remote-sync.settings/repository)]
    (if (protocol/keeps-history? repo)
      (compare-local-documents repo sync/local-changes)
      [])))

(defn- removed-rows
  "The rows of the app DB the deleted changes among `changes` still find, which remote sync no longer syncs, by the
  key of their change."
  [changes]
  (into {}
        (for [[model deletes] (group-by (comp first :key) (filter #(= "delete" (:status %)) changes))
              [{k :key} row]  (map vector deletes (serialization/local-rows model (mapv (comp content/entity :doc) deletes)))
              :when row]
          [k row])))

(defn- row-ref
  "The `[model pk]` of `row`, a row of `model`."
  [model row]
  [model (get row (first (t2/primary-keys model)))])

(defn- model-name
  "The name of `model` as the client names it, such as `card` for `:model/Card`."
  [model]
  (u/lower-case-en (name model)))

(defn- items
  "The rows of `refs`, `[model pk]` pairs, by ref, as the `:synced-items` of the spec of their model returns them, a batch of
  primary keys at a time, none for the rows of a model without `:synced-items`."
  [refs]
  (into {}
        (for [[model refs] (group-by first (distinct refs))
              :let  [synced-items (:synced-items (remote-sync/spec model))]
              :when synced-items
              pks   (partition-all serialization/batch-size (map second refs))
              row   (synced-items (vec pks))]
          [(row-ref model row) row])))

(defn- dirty-items
  "The `changes` as the client lists them (see `::remote-sync.schema/change`)."
  [changes]
  (let [removed (removed-rows changes)
        refs    (into {}
                      (keep (fn [{[model] :key k :key :keys [doc]}]
                              (when-let [ref (or (:row doc) (some->> (get removed k) (row-ref model)))]
                                [k ref])))
                      changes)
        items   (items (vals refs))]
    (vec (for [{[model] :key k :key :keys [status doc]} changes
               :let [[_ id :as ref] (get refs k)]]
           {:id          (or id 0)
            :model       (model-name model)
            :name        (remote-sync.merge/label k doc)
            :sync_status (if (and (= "delete" status) (contains? removed k)) "removed" status)
            :data        (get items ref)}))))

(defn- unsynced-dependencies
  "The unsynced `dependencies` as the client lists them (see `::remote-sync.schema/item`)."
  [dependencies]
  (let [items (items (mapcat (fn [{:keys [model row used-by]}]
                               (cons (row-ref model row) (map #(apply row-ref %) used-by)))
                             dependencies))
        item  (fn [model row]
                {:id    (second (row-ref model row))
                 :model (model-name model)
                 :data  (get items (row-ref model row))})]
    (mapv (fn [{:keys [model row used-by]}]
            (assoc (item model row) :used_by (mapv #(apply item %) used-by)))
          dependencies)))

(api.macros/defendpoint :post "/import" :- ::remote-sync.schema/import-response
  "Pull the synced content of the branch the request syncs into the worktree the request works in or the main app,
  discarding its local changes in the `folder` mode; otherwise keeping them when `merge`, discarding them when `force`,
  and refusing when it has some."
  [_route
   _query
   {:keys [force merge]}
   :- [:map {:closed true}
       [:force {:optional true} :boolean]
       [:merge {:optional true} :boolean]]]
  (api/check-superuser)
  (check-configured)
  (let [branch (remote-sync.settings/branch)
        user   api/*current-user-id*]
    (when-not (or force merge)
      (when (dirty?)
        (throw (ex-info (tru "You have changes that aren''t pushed yet. Pull again to keep or discard them.")
                        {:status-code   400
                         :conflicts     true
                         :response/keys #{:conflicts}}))))
    (let [task (started (tasks/start! {:type "import" :branch branch :user-id user :event :event/remote-sync-import}
                                      (fn [report]
                                        (with-open [repo (remote-sync.settings/repository)]
                                          (sync/pull! repo branch (tasks/base-version)
                                                      {:force? (or force (not (protocol/keeps-history? repo)))
                                                       :report report})))))]
      {:status :success :task_id (:id task)})))

(api.macros/defendpoint :get "/has-synced-content" :- ::remote-sync.schema/has-synced-content-response
  "Whether the app DB holds any content in the scope of a Git sync pull, even when Git sync is not configured."
  []
  (api/check-superuser)
  {:has_synced_content (sync/has-synced-content?)})

(api.macros/defendpoint :get "/is-dirty" :- ::remote-sync.schema/is-dirty-response
  "Whether the synced content of this instance changed since the last sync; always false in the `folder` mode, whose
  folder keeps no history."
  []
  (api/check-superuser)
  {:is_dirty (and (remote-sync.settings/git-sync-enabled) (dirty?))})

(api.macros/defendpoint :get "/dirty" :- ::remote-sync.schema/dirty-response
  "The synced content of this instance that changed since the last sync; none in the `folder` mode, whose folder keeps
  no history."
  []
  (api/check-superuser)
  {:dirty (if (remote-sync.settings/git-sync-enabled)
            (dirty-items (local-changes))
            [])})

(api.macros/defendpoint :get "/has-remote-changes" :- ::remote-sync.schema/has-remote-changes-response
  "Whether the remote branch moved on since the last sync."
  []
  (api/check-superuser)
  (check-configured)
  (let [tip   (with-open [repo (remote-sync.settings/repository)]
                (protocol/fetch! repo)
                (protocol/version repo (remote-sync.settings/branch)))
        local (tasks/base-version)]
    (cond-> {:has_changes    (and (some? tip) (not= tip local))
             :remote_version tip
             :local_version  local}
      (nil? tip) (assoc :branch_missing true))))

(api.macros/defendpoint :post "/export" :- ::remote-sync.schema/export-response
  "Push the synced content of the worktree the request works in or the main app to the branch it syncs, overwriting the
  changes of the remote since the last sync when `force`, merging them in when `merge`, and stopping otherwise."
  [_route
   _query
   {:keys [message force merge]} :- [:map {:closed true}
                                     [:message {:optional true} ms/NonBlankString]
                                     [:force {:optional true} :boolean]
                                     [:merge {:optional true} :boolean]]]
  (api/check-superuser)
  (check-configured)
  (check-writable)
  (let [branch (remote-sync.settings/branch)
        task   (started (tasks/start! {:type    "export"
                                       :branch  branch
                                       :user-id api/*current-user-id*
                                       :event   :event/remote-sync-export}
                                      (fn [report]
                                        (with-open [repo (remote-sync.settings/repository)]
                                          (sync/push! repo branch (tasks/base-version)
                                                      {:force?  force
                                                       :merge?  merge
                                                       :message (or message "Exported from Metabase")
                                                       :report  report})))))]
    {:message (tru "Pushing changes") :task_id (:id task)}))

(api.macros/defendpoint :get "/export-preflight" :- ::remote-sync.schema/export-preflight-response
  "What a push to the branch the request syncs would do: whether the remote changed since the last sync, and what a
  merge would conflict on, merge in, and what a force push would discard."
  []
  (api/check-superuser)
  (check-configured)
  (with-open [repo (remote-sync.settings/repository)]
    (sync/retry-when-changed
     #(let [{:keys [base ours theirs remote-changed? history-rewritten?]}
            (sync/state repo (remote-sync.settings/branch) (tasks/base-version))
            {:keys [conflicts summary casualties]} (remote-sync.merge/merge-documents base ours theirs)]
        {:has_changes           remote-changed?
         :clean                 (empty? conflicts)
         :conflicts             (sync/labels repo conflicts ours theirs)
         :summary               summary
         :force_push_casualties {:deleted     (sync/labels repo (:deleted casualties) theirs base)
                                 :overwritten (sync/labels repo (:overwritten casualties) theirs base)}
         :reason                (when history-rewritten? "history-rewritten")}))))

(defn- present-task
  "`task` as the client shows it."
  [task]
  (-> (t2/hydrate task :status :initiated_by_user)
      (update :initiated_by_user #(some-> % (select-keys [:id :first_name :last_name :email])))))

(api.macros/defendpoint :get "/current-task" :- [:maybe ::remote-sync.schema/sync-task]
  "The most recent task."
  []
  (api/check-superuser)
  (remote-sync.task/supersede-stale-tasks!)
  (some-> (remote-sync.task/most-recent-task) present-task))

(api.macros/defendpoint :post "/current-task/cancel" :- ::remote-sync.schema/sync-task
  "Ask the running task to stop. A task that already started to change content finishes."
  []
  (api/check-superuser)
  (let [task (remote-sync.task/most-recent-task)]
    (api/check-400 (some-> task remote-sync.task/running?) (tru "No sync is running."))
    (remote-sync.task/cancel-sync-task! (:id task))
    (present-task (remote-sync.task/most-recent-task))))

(defn- body-with-current-keys
  "`body` with each key that is a setting's `:deprecated-name` renamed to the setting's key; a setting key that `body`
  also has keeps its own value."
  [body]
  (let [deprecated-keys (remote-sync.settings/deprecated-setting-keys)]
    (merge (set/rename-keys (select-keys body (keys deprecated-keys)) deprecated-keys)
           (apply dissoc body (keys deprecated-keys)))))

(api.macros/defendpoint :post "/test-connection" :- ::remote-sync.schema/test-connection-response
  "Check that the repository at `git-sync-url` can be reached; the `git` mode reaches it with `git-sync-token`. Each of
  the two is the saved one when the body leaves it out. `remote-sync-url` and `remote-sync-token` are accepted for
  them, and lose to them when both are given."
  [_route-params
   _query-params
   body :- [:map {:closed true}
            [:git-sync-url {:optional true} [:maybe :string]]
            [:git-sync-token {:optional true} [:maybe :string]]
            [:remote-sync-url {:optional true} [:maybe :string]]
            [:remote-sync-token {:optional true} [:maybe :string]]]]
  (api/check-superuser)
  (try
    (remote-sync.settings/check-repository (body-with-current-keys body))
    {:status :success}
    (catch Exception e
      (throw (ex-info (tasks/error-message e) {:status-code 400} e)))))

(defn- pull-source
  "The remote sync settings that decide what the main app pulls when it keeps synced content read-only."
  []
  [(remote-sync.settings/git-sync-url)
   (remote-sync.settings/git-sync-branch)
   (remote-sync.settings/git-sync-type)
   (remote-sync.settings/git-sync-branch-read-only)])

(api.macros/defendpoint :put "/settings" :- ::remote-sync.schema/settings-update-response
  "Update the remote sync settings, and which collections are synced. A `git-sync-*` key of a setting that was renamed
  from `remote-sync-*` is also accepted under its old name, which loses to the `git-sync-*` key when both are given."
  [_route-params
   _query-params
   body
   :- [:map {:closed true}
       [:git-sync-url {:optional true} [:maybe :string]]
       [:git-sync-token {:optional true} [:maybe :string]]
       [:git-sync-type {:optional true} [:maybe [:enum :read-only :read-write]]]
       [:git-sync-branch {:optional true} [:maybe :string]]
       [:git-sync-auto-import {:optional true} [:maybe :boolean]]
       [:git-sync-branch-read-only {:optional true} [:maybe :boolean]]
       [:git-sync-mark-official {:optional true} [:maybe :boolean]]
       [:git-sync-transforms {:optional true} [:maybe :boolean]]
       [:remote-sync-url {:optional true} [:maybe :string]]
       [:remote-sync-token {:optional true} [:maybe :string]]
       [:remote-sync-type {:optional true} [:maybe [:enum :read-only :read-write]]]
       [:remote-sync-branch {:optional true} [:maybe :string]]
       [:remote-sync-auto-import {:optional true} [:maybe :boolean]]
       [:remote-sync-branch-read-only {:optional true} [:maybe :boolean]]
       [:remote-sync-transforms {:optional true} [:maybe :boolean]]
       [:collections {:optional true} [:maybe [:map-of pos-int? :boolean]]]]]
  (api/check-superuser)
  (api/check-400 (nil? (remote-sync.task/current-task)) (tru "A sync is already running. Try again when it finishes."))
  (let [{:keys [collections] :as settings} (body-with-current-keys body)
        source                             (pull-source)]
    (try
      (let [default-branch (remote-sync.settings/default-branch settings)]
        (t2/with-transaction [_conn]
          (remote-sync.settings/save! (dissoc settings :collections) default-branch)
          (remote-sync.settings/set-synced-content! collections (:git-sync-transforms settings))))
      (catch clojure.lang.ExceptionInfo e
        (throw (ex-info (ex-message e)
                        (if-let [dependencies (:unsynced-dependencies (ex-data e))]
                          {:status-code           400
                           :error-code            "unsynced-dependencies"
                           :unsynced_dependencies (unsynced-dependencies dependencies)
                           :response/keys         #{:unsynced_dependencies}}
                          (merge {:status-code 400} (ex-data e)))
                        e))))
    (events/publish-event! :event/remote-sync-settings-update
                           {:details {:remote-sync-type (:git-sync-type settings)}
                            :user-id api/*current-user-id*})
    (if (and (remote-sync.settings/git-sync-enabled)
             (= :read-only (remote-sync.settings/git-sync-type))
             (or (nil? (tasks/base-version)) (not= source (pull-source))))
      (let [branch (remote-sync.settings/git-sync-branch)
            task   (tasks/start! {:type "import" :branch branch :user-id api/*current-user-id*}
                                 (fn [report]
                                   (with-open [repo (remote-sync.settings/repository)]
                                     (sync/pull! repo branch (tasks/base-version)
                                                 {:force? true :report report}))))]
        (cond-> {:success true} task (assoc :task_id (:id task))))
      {:success true})))

(api.macros/defendpoint :get "/branches" :- ::remote-sync.schema/branches-response
  "The branches of the repository."
  []
  (api/check-superuser)
  (check-configured)
  (try
    {:items (with-open [repo (remote-sync.settings/repository)]
              (protocol/branches repo))}
    (catch Exception e
      (throw (ex-info (tasks/error-message e) {:status-code 400} e)))))

(api.macros/defendpoint :post "/stash" :- ::remote-sync.schema/stash-response
  "Push the synced content of the worktree the request works in, or of the main app, to `new_branch`, a new branch
  created at the version of the last sync, or before the first sync at the tip of the synced branch; the worktree or the
  main app still syncs the same branch, from the same version."
  [_route
   _query
   {new-branch :new_branch message :message} :- [:map {:closed true}
                                                 [:new_branch ms/NonBlankString]
                                                 [:message ms/NonBlankString]]]
  (api/check-superuser)
  (check-configured)
  (let [user api/*current-user-id*]
    (check-writable)
    (let [task (started (tasks/start! {:type "export" :branch new-branch :user-id user :event :event/remote-sync-stash}
                                      (fn [report]
                                        (with-open [repo (remote-sync.settings/repository)]
                                          (protocol/fetch! repo)
                                          (let [base (or (tasks/base-version)
                                                         (protocol/version repo (remote-sync.settings/branch)))]
                                            (protocol/create-branch! repo new-branch base)
                                            (dissoc (sync/push! repo new-branch base {:message message :report report})
                                                    :version))))))]
      {:status "success" :message (tru "Pushing changes to {0}" new-branch) :task_id (:id task)})))

(defn- present-user
  "`user` as a worktree lists them."
  [user]
  (some-> user (select-keys [:id :email :first_name :last_name :common_name])))

(defn- present-worktree
  "`worktree`, hydrated with `:creator` and `:users`, as the API returns it."
  [worktree]
  (-> worktree
      (update :creator present-user)
      (update :users #(mapv present-user %))))

(api.macros/defendpoint :get "/worktree" :- [:sequential ::remote-sync.schema/worktree]
  "The worktrees, with the user who created each and the users working in each."
  []
  (api/check-superuser)
  (mapv present-worktree (t2/hydrate (remote-sync.db/worktrees) :creator :users)))

(api.macros/defendpoint :get "/worktree/:id" :- ::remote-sync.schema/worktree
  "The worktree with `id`, with the user who created it and the users working in it."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (present-worktree (t2/hydrate (api/read-check (remote-sync.db/worktree-by-id id)) :creator :users)))

(api.macros/defendpoint :post "/worktree" :- ::remote-sync.schema/worktree
  "Create a worktree checking out `branch`, a branch of the repository, empty until someone working in it pulls."
  [_route
   _query
   {:keys [branch]} :- [:map {:closed true}
                        [:branch ms/NonBlankString]]]
  (let [worktree {:branch branch :creator_id api/*current-user-id*}]
    (api/create-check :model/RemoteSyncWorktree worktree)
    (check-configured)
    (check-worktrees-enabled)
    (with-open [repo (remote-sync.settings/repository)]
      (protocol/fetch! repo)
      (api/check-400 (protocol/version repo branch) (tru "The branch {0} doesn''t exist in the repository." branch)))
    (let [created (remote-sync-worktree/create-remote-sync-worktree! worktree)]
      (analytics/track-event! :snowplow/simple_event
                              {:event        "remote_sync_worktree_created"
                               :target_id    (:id created)
                               :event_detail (name (remote-sync.settings/git-sync-type))})
      (present-worktree (t2/hydrate created :creator :users)))))

(api.macros/defendpoint :delete "/worktree/:id" :- ::api/generic-204-no-content
  "Delete the worktree with `id`, its content and its replacement tables, moving the users working in it to the main
  app."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (remote-sync-worktree/delete-remote-sync-worktrees! [(:id (api/write-check (remote-sync.db/worktree-by-id id)))])
  (analytics/track-event! :snowplow/simple_event {:event "remote_sync_worktree_deleted" :target_id id})
  api/generic-204-no-content)

(api.macros/defendpoint :get "/table-remapping" :- [:sequential ::remote-sync.schema/table-remapping.listed]
  "The table remappings of the worktree the request works in, none in the main app. Runs of transforms write to the
  replacement of a remapped table, and the content of the worktree refers to it."
  []
  (api/check-superuser)
  (let [remappings (t2/hydrate (remote-sync.db/table-remappings) :creator)
        tables     (remote-sync.db/stored-tables (into [] (mapcat (juxt :from_table_id :to_table_id)) remappings))]
    (for [{:keys [from_table_id to_table_id creator] :as remapping} remappings
          :let [original    (tables from_table_id)
                replacement (tables to_table_id)]]
      {:id              (:id remapping)
       :database_id     (:db_id original)
       :from_schema     (:schema original)
       :from_table_name (:name original)
       :to_schema       (:schema replacement)
       :to_table_name   (:name replacement)
       :creator         (present-user creator)
       :created_at      (:created_at remapping)})))

(api.macros/defendpoint :delete "/table-remapping/:id" :- ::api/generic-204-no-content
  "Delete the table remapping with `id` of the worktree the request works in. The content of the worktree refers to the
  original table again, and the replacement table is dropped in the warehouse. Returns a 409 while a transform or remote sync runs
  in the worktree."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (api/check-superuser)
  (table-remapping/delete-replacement! (api/check-404 (remote-sync.db/table-remapping id)))
  api/generic-204-no-content)

(api.macros/defendpoint :put "/checkout" :- ::api/generic-204-no-content
  "Make the current user work in the worktree with `worktree_id`, the default one when it is nil."
  [_route
   _query
   {:keys [worktree_id]} :- [:map {:closed true}
                             [:worktree_id [:maybe ms/PositiveInt]]]]
  (api/check-superuser)
  (let [worktree (when worktree_id (api/check-404 (remote-sync.db/worktree-by-id worktree_id)))
        default? (or (nil? worktree) (:is_default worktree))]
    (when-not default?
      (check-worktrees-enabled))
    (remote-sync-worktree/check-out-worktree! api/*current-user-id* worktree_id)
    (analytics/track-event! :snowplow/simple_event
                            (if default?
                              {:event "remote_sync_worktree_checked_out" :event_detail "main"}
                              {:event "remote_sync_worktree_checked_out" :target_id worktree_id})))
  api/generic-204-no-content)

(api.macros/defendpoint :post "/create-branch" :- [:map {:closed true}
                                                   [:status [:= "success"]]
                                                   [:message :string]]
  "Create the branch `name` in the repository at the tip of the main app's branch, whichever worktree the request works
  in; a read-only instance can't."
  [_route
   _query
   {branch-name :name} :- [:map {:closed true} [:name ms/NonBlankString]]]
  (api/check-superuser)
  (check-configured)
  (check-read-write)
  (with-open [repo (remote-sync.settings/repository)]
    (protocol/fetch! repo)
    (let [base-branch (remote-sync.settings/git-sync-branch)
          base        (api/check-400 (protocol/version repo base-branch)
                                     (tru "The synced branch {0} doesn''t exist in the repository." base-branch))]
      (try
        (protocol/create-branch! repo branch-name base)
        (events/publish-event! :event/remote-sync-create-branch
                               {:details {:branch_name branch-name
                                          :base_branch base-branch}
                                :user-id api/*current-user-id*})
        {:status  "success"
         :message (tru "Branch ''{0}'' created from ''{1}''" branch-name base-branch)}
        (catch Exception e
          (throw (ex-info (tasks/error-message e) {:status-code 400} e)))))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/remote-sync` routes."
  (api.macros/ns-handler *ns* +auth))
