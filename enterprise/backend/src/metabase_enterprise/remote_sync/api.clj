(ns metabase-enterprise.remote-sync.api
  "`/api/ee/remote-sync` endpoints."
  (:require
   [clojure.edn :as edn]
   [clojure.set :as set]
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.remote-sync.content :as content]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.describe :as describe]
   [metabase-enterprise.remote-sync.merge :as remote-sync.merge]
   [metabase-enterprise.remote-sync.models.remote-sync-task :as remote-sync.task]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.schema :as remote-sync.schema]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase-enterprise.remote-sync.sync :as sync]
   [metabase-enterprise.remote-sync.tasks :as tasks]
   [metabase.analytics.core :as analytics]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.events.core :as events]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.revisions.core :as revisions]
   [metabase.serialization.core :as serialization]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (java.time ZoneOffset)
   (java.time.format DateTimeFormatter)))

(set! *warn-on-reflection* true)

(defn- check-configured
  "Throws a 400 when remote sync is not configured."
  []
  (api/check-400 (remote-sync.settings/git-sync-enabled) (tru "Git integration isn''t set up.")))

(defn- check-writable
  "Throws a 400 unless the current request can push its branch, which it can't on a read-only instance, nor when its
  branch is the synced branch and that branch is read-only."
  []
  (api/check-400 (= :read-write (remote-sync.settings/git-sync-type))
                 (tru "You can only push when using git-backed version control."))
  (let [branch (remote-sync.settings/branch)]
    (api/check-400 (not (and (remote-sync.settings/git-sync-branch-read-only)
                             (= branch (remote-sync.settings/git-sync-branch))))
                   (tru "The branch {0} is read-only. Changes reach it only through a reviewed pull request." branch))))

(defn- check-worktrees-enabled
  "Throws a 400 unless this instance uses git-backed version control, which can work in worktrees."
  []
  (api/check-400 (remote-sync.settings/worktrees-enabled?)
                 (tru "Worktrees are only available with git-backed version control.")))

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

(defn- change-key
  "The `key` under which the client names the change of the entity with the key `k`, which [[parse-change-key]] reads
  back."
  [k]
  (pr-str k))

(defn- parse-change-key
  "The key of the entity whose change the client names `s` (see [[change-key]]), throwing a 400 unless it names one."
  [s]
  (let [k (try (edn/read-string s) (catch Exception _ nil))]
    (api/check-400 (and (vector? k) (= 2 (count k)) (qualified-keyword? (first k)))
                   (tru "Not the key of a change: {0}" s))
    k))

(defn- last-synced-at
  "When the app DB last synced, or nil when it never did."
  []
  (:ended_at (remote-sync.db/last-synced-task)))

(defn- editors
  "The users who changed each of the rows `refs`, `[model pk]` pairs, since `since`, by ref (see
  [[revisions/editors-since]])."
  [refs since]
  (let [by-name (revisions/editors-since (into []
                                               (comp (filter (comp pos-int? second))
                                                     (map (fn [[model pk]] [(name model) pk]))
                                                     (distinct))
                                               refs)
                                         since)]
    (into {}
          (keep (fn [[model pk :as ref]]
                  (when-let [ref-editors (get by-name [(name model) pk])]
                    [ref ref-editors])))
          refs)))

(defn- entity-names
  "A function of a model and an entity id to the name of the row of that model with that entity id, or nil: the name
  its entity has now among the loaded documents of `changes` (see [[sync/local-changes]]), or else had at the last
  sync, or else that of its row of the app DB."
  [changes]
  (let [known  (into {}
                     (for [{:keys [key before after]} changes
                           doc   [before after]
                           :let  [entity-name (some-> doc content/entity :name)]
                           :when entity-name]
                       [key entity-name]))
        stored (memoize (fn [model eid] (t2/select-one-fn :name model :entity_id eid)))]
    (fn [model eid]
      (when (string? eid)
        (or (get known [model eid]) (stored model eid))))))

(defn- removal-state
  "What [[describe/removal]] needs of `row`, the row of `model` that a synced entity no longer synced is exported from,
  nil when it was deleted."
  [model row]
  (when row
    (cond
      (:archived row)
      {:archived? true}

      (and (contains? row :collection_id) (not= :model/Collection model))
      {:collection (if-let [id (:collection_id row)]
                     (or (t2/select-one-fn :name :model/Collection :id id) (tru "another collection"))
                     (tru "Our analytics"))}

      :else
      {})))

(defn- change-summary
  "What the change `change` (see [[sync/local-changes]]) of the entity of `model` does, for people (see
  [[describe/changes]]), `row` being the row of the app DB a deleted entity is still exported from, if any; none when
  it can't tell."
  [model {:keys [status before after]} row name-of]
  (try
    (case status
      "create" (describe/creation model (content/entity after) name-of)
      "update" (describe/changes model (content/entity before) (content/entity after) name-of)
      "delete" (describe/removal (content/entity before) (removal-state model row) name-of))
    (catch Exception e
      ;; the summary is a courtesy, and the YAML of the change still tells what it is
      (log/warn e "Couldn't summarize a synced change")
      [])))

(defn- dirty-items
  "The `changes` as the client lists them (see `::remote-sync.schema/dirty-item`), with the users who changed them
  since `since`, and what they did."
  [changes since]
  (let [removed (removed-rows changes)
        refs    (into {}
                      (keep (fn [{[model] :key k :key :keys [doc]}]
                              (when-let [ref (or (:row doc) (some->> (get removed k) (row-ref model)))]
                                [k ref])))
                      changes)
        items   (items (vals refs))
        by-ref  (editors (vals refs) since)
        name-of (entity-names changes)]
    (vec (for [{[model] :key k :key :keys [status doc] :as change} changes
               :let [[_ id :as ref] (get refs k)]]
           {:id          (or id 0)
            :key         (change-key k)
            :model       (model-name model)
            :name        (remote-sync.merge/label k doc)
            :sync_status (if (and (= "delete" status) (contains? removed k)) "removed" status)
            :data        (get items ref)
            :changed_by  (get by-ref ref [])
            :summary     (change-summary model change (get removed k) name-of)}))))

(defn- change-diff
  "The YAML of the synced entity with the key `k` at the last sync and now, nil on the side that lacks it, and its
  resource files that changed (see `::remote-sync.schema/diff-response`), or nil when neither side has it."
  [k]
  (with-open [repo (remote-sync.settings/repository)]
    (compare-local-documents
     repo
     (fn [repo base ours]
       (when (or (contains? base k) (contains? ours k))
         (let [before (get (content/load-documents repo base [k]) k)
               after  (get (content/load-documents repo ours [k]) k)]
           {:key       (change-key k)
            :path      (:path before)
            :before    (:yaml before)
            :after     (:yaml after)
            :resources (vec (for [resource (sort-by str (distinct (concat (keys (:resources before))
                                                                          (keys (:resources after)))))
                                  :let [b (get-in before [:resources resource])
                                        a (get-in after [:resources resource])]
                                  :when (not= b a)]
                              {:name (u/qualified-name resource) :before b :after a}))}))))))

;;; ------------------------------------------------ Commit messages -------------------------------------------------

(def ^:private model-labels
  "The names of the synced models for people, by the name the client gives them, for those whose name differs."
  {"card"              "question"
   "cardtest"          "question test"
   "actiontest"        "action test"
   "customvizplugin"   "visualization plugin"
   "dataapp"           "data app"
   "fieldusersettings" "field metadata"
   "measuretest"       "measure test"
   "nativequerysnippet" "snippet"
   "pythonlibrary"     "Python library"
   "segmenttest"       "segment test"
   "tableusersettings" "table metadata"
   "transformtag"      "transform tag"
   "transformtest"     "transform test"})

(def ^:private status-verbs
  {"create"  "Added"
   "update"  "Changed"
   "delete"  "Deleted"
   "removed" "Stopped syncing"})

(def ^:private ^DateTimeFormatter commit-time-formatter
  (.withZone (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm 'UTC'") ZoneOffset/UTC))

(defn- person-name
  "The name of the user `user`, a map with their `:first_name`, `:last_name` and `:email`, for people."
  [{:keys [first_name last_name email]}]
  (let [full-name (str/trim (str first_name " " last_name))]
    (if (str/blank? full-name) email full-name)))

(def ^:private max-summary-lines
  "The most lines of the summary of a change that a commit message lists."
  8)

(defn- change-line
  "The lines of the commit message for the dirty item `item`, with the time of the last change of `editor` when given,
  then what the change does (see [[describe/changes]]), which only the user who changed it last, or no user, lists, so
  that it appears once."
  [{:keys [model name sync_status changed_by] :as item} editor]
  (let [summary (when (or (nil? editor) (= (:id editor) (:id (first changed_by))))
                  (:summary item))
        more    (- (count summary) max-summary-lines)]
    (str/join "\n"
              (concat
               [(str "- " (get status-verbs sync_status sync_status) " " (get model-labels model model) " \"" name "\""
                     (when-let [changed-at (:last_changed_at editor)]
                       (str " (" (.format commit-time-formatter (t/instant changed-at)) ")")))]
               (for [{:keys [text]} (take max-summary-lines summary)]
                 (str "  - " text))
               (when (pos? more)
                 [(str "  - and " more " more")])))))

(defn- commit-message
  "The commit message of a push of the dirty `items` by the user with `author-id`: `message`, then the items each user
  changed, the items no user is known to have changed, and a `Co-authored-by` trailer for each of the other users, which
  the code host shows as authors of the commit."
  [message items author-id]
  (let [editors    (->> (mapcat :changed_by items)
                        (sort-by :last_changed_at #(compare %2 %1))
                        (m/distinct-by :id))
        by-editor  (for [{:keys [id] :as editor} editors]
                     (str "Changed by " (person-name editor) ":\n"
                          (str/join "\n" (for [item  items
                                               :let  [own (u/seek #(= id (:id %)) (:changed_by item))]
                                               :when own]
                                           (change-line item own)))))
        unknown    (seq (filter (comp empty? :changed_by) items))
        co-authors (for [{:keys [id email] :as editor} editors
                         :when (not= id author-id)]
                     (str "Co-authored-by: " (person-name editor) " <" email ">"))]
    (str/join "\n\n" (cond-> [message]
                       (seq by-editor) (into by-editor)
                       unknown         (conj (str "Other changes:\n" (str/join "\n" (map #(change-line % nil) unknown))))
                       (seq co-authors) (conj (str/join "\n" co-authors))))))

(defn- commit-author
  "The author of a commit that `user` pushes (see [[protocol/commit!]])."
  [user]
  {:name (person-name user) :email (:email user)})

(defn- attributed-message
  "The commit message of a push of the local changes by the user with `author-id`, `message` with who changed what (see
  [[commit-message]]), or `message` alone when the changes can't be read."
  [message author-id]
  (try
    (commit-message message (dirty-items (local-changes) (last-synced-at)) author-id)
    (catch Exception e
      ;; who changed what is a courtesy to the reviewers of the commit; failing to tell must not stop the push
      (log/warn e "Couldn't describe the changes in the commit message")
      message)))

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
  (let [since (last-synced-at)]
    {:dirty          (if (remote-sync.settings/git-sync-enabled)
                       (dirty-items (local-changes) since)
                       [])
     :last_synced_at since}))

(api.macros/defendpoint :get "/dirty/diff" :- ::remote-sync.schema/diff-response
  "The YAML of the synced entity whose change `GET /dirty` lists under `key` at the last sync and now, so that people
  see what the change is before they push it."
  [_route
   {:keys [key]} :- [:map {:closed true}
                     [:key ms/NonBlankString]]]
  (api/check-superuser)
  (check-configured)
  (api/check-404 (change-diff (parse-change-key key))))

(api.macros/defendpoint :post "/dirty/revert" :- ::remote-sync.schema/revert-response
  "Discard the changes since the last sync of the synced entity whose change `GET /dirty` lists under `key`: put it back
  as the last sync left it, or delete it when it is new since then. Refuses when that would leave other synced content
  using something that is gone."
  [_route
   _query
   {:keys [key]} :- [:map {:closed true}
                     [:key ms/NonBlankString]]]
  (api/check-superuser)
  (check-configured)
  (api/check-400 (nil? (remote-sync.task/current-task)) (tru "A sync is already running. Try again when it finishes."))
  (let [k            (parse-change-key key)
        base-version (api/check-400 (tasks/base-version)
                                    (tru "There''s nothing to revert to, because this instance hasn''t synced yet."))
        {:keys [status message] :as result}
        (with-open [repo (remote-sync.settings/repository)]
          (api/check-400 (protocol/keeps-history? repo) (tru "Reverting needs git-backed version control."))
          (when-not (protocol/has-version? repo base-version)
            (protocol/fetch! repo))
          (api/check-400 (protocol/has-version? repo base-version)
                         (tru "The repository no longer has the version of the last sync. Pull first."))
          (sync/revert! repo base-version [k]))]
    (api/check-400 (= :success status) message)
    (log/infof "Reverted the local changes of %s" (pr-str k))
    {:status "success" :count (:count result)}))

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
  (let [branch  (remote-sync.settings/branch)
        user    @api/*current-user*
        user-id api/*current-user-id*
        message (or message "Exported from Metabase")
        task    (started (tasks/start! {:type    "export"
                                        :branch  branch
                                        :user-id user-id
                                        :event   :event/remote-sync-export}
                                       (fn [report]
                                         (with-open [repo (remote-sync.settings/repository)]
                                           (sync/push! repo branch (tasks/base-version)
                                                       {:force?  force
                                                        :merge?  merge
                                                        :message (attributed-message message user-id)
                                                        :author  (commit-author user)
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
  "Delete the worktree with `id` and its content, moving the users working in it to the main app."
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (remote-sync-worktree/delete-remote-sync-worktrees! [(:id (api/write-check (remote-sync.db/worktree-by-id id)))])
  (analytics/track-event! :snowplow/simple_event {:event "remote_sync_worktree_deleted" :target_id id})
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
  in."
  [_route
   _query
   {branch-name :name} :- [:map {:closed true} [:name ms/NonBlankString]]]
  (api/check-superuser)
  (check-configured)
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
