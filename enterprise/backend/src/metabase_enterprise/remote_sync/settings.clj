(ns metabase-enterprise.remote-sync.settings
  "The repository remote sync syncs with, saving its settings, and which collections it syncs."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.dependencies :as remote-sync.dependencies]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.protocol.folder :as folder]
   [metabase-enterprise.remote-sync.protocol.git :as git]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.driver.util :as driver.u]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defsetting git-sync-enabled
  (deferred-tru "Whether git integration is on, which it is when a repository URL is set.")
  :feature :remote-sync
  :type :boolean
  :visibility :authenticated
  :export? false
  :setter :none
  :getter (fn [] (some? (setting/get :git-sync-url)))
  :audit :never
  :doc false)

(defsetting git-sync-mode
  (deferred-tru "Where git integration keeps the synced content. With `git`, the default, it syncs with a git repository. With `folder`, it never pushes, and pulls from the folder at the file URL in `git-sync-url`; that folder must exist. Any other value means `git`.")
  :feature :remote-sync
  :type :keyword
  :visibility :admin
  :export? false
  :encryption :no
  :default :git
  :setter :none
  :doc "Only this environment variable sets it: the admin settings and the API can't change it."
  :getter (fn []
            (if (= :folder (setting/get-value-of-type :keyword :git-sync-mode)) :folder :git))
  :audit :never)

(defsetting database-transform-table-remapping-enabled
  (deferred-tru
   (str "Whether transforms that write to this database can run in worktrees, where they write to replacement tables "
        "in the schema `database-transform-table-remapping-schema`. "
        "Turning this off doesn''t delete existing replacement tables, and worktrees still read them."))
  :type           :boolean
  :default        false
  :feature        :remote-sync
  :driver-feature :schemas
  :visibility     :authenticated
  :export?        false
  :database-local :only)

(def ^:private max-table-remapping-schema-length
  "The most characters that the name of a schema for replacement tables can have. PostgreSQL shortens a longer name."
  63)

(defn- check-table-remapping-schema
  "Throws a 400 unless `schema` can be a schema for replacement tables: [[driver.u/isolation-schema-prefix]], then ASCII
  letters, digits and underscores, with at most [[max-table-remapping-schema-length]] characters in all. Returns
  `schema`."
  [schema]
  (when-not (and (string? schema)
                 (re-matches (re-pattern (str driver.u/isolation-schema-prefix "\\w*")) schema))
    (throw (ex-info (tru "The schema for replacement tables must start with {0}, followed by {1}."
                         driver.u/isolation-schema-prefix
                         (tru "letters, digits, or underscores"))
                    {:status-code 400, :schema schema})))
  (when (> (count schema) max-table-remapping-schema-length)
    (throw (ex-info (tru "The schema for replacement tables can have at most {0} characters."
                         max-table-remapping-schema-length)
                    {:status-code 400, :schema schema})))
  schema)

(defsetting database-transform-table-remapping-schema
  (deferred-tru
   (str "The schema for new replacement tables in this database. Its name starts with `mb__isolation__`, and can go "
        "on with letters, digits, and underscores, up to 63 characters in all. Syncs leave out such a schema, so its "
        "tables are not listed. "
        "The first transform run in a worktree that needs the schema creates it. "
        "Changing this setting doesn''t affect existing replacement tables, which keep their schema."))
  :type            :string
  :default         driver.u/isolation-schema-prefix
  :encryption      :no
  :feature         :remote-sync
  :driver-feature  :schemas
  ;; a Database's settings are written with the Database, not with the setter, so this checks such a write
  :enabled-for-db? (fn [database]
                     (let [schema (get-in database [:settings :database-transform-table-remapping-schema])]
                       (setting/custom-disabled-reasons!
                        [(when (some? schema)
                           (try
                             (check-table-remapping-schema schema)
                             nil
                             (catch clojure.lang.ExceptionInfo e
                               {:key     :table-remapping-schema-invalid
                                :type    :error
                                :message (ex-message e)})))])))
  :getter          (fn []
                     (check-table-remapping-schema
                      (setting/get-value-of-type :string :database-transform-table-remapping-schema)))
  :setter          (fn [schema]
                     (setting/set-value-of-type! :string :database-transform-table-remapping-schema
                                                 (some-> schema check-table-remapping-schema)))
  :visibility      :authenticated
  :export?         false
  :database-local  :only)

(defn repository
  "The repository of the saved remote sync settings, of the kind that [[git-sync-mode]] names. Creating it reaches no
  remote and no folder. The caller must close it."
  ^java.io.Closeable []
  (case (git-sync-mode)
    :git    (git/repository)
    :folder (folder/repository)))

(defsetting git-sync-branch
  (deferred-tru "The branch of the repository to sync with, such as `main`. The `folder` mode ignores it.")
  :feature :remote-sync
  :deprecated-name :remote-sync-branch
  :type :string
  :visibility :admin
  :encryption :when-encryption-key-set
  :export? false
  :can-read-from-env? true)

(defsetting git-sync-token
  (deferred-tru "An access token for the git repository, such as a personal access token.")
  :feature :remote-sync
  :deprecated-name :remote-sync-token
  :type :string
  :visibility :admin
  :doc true
  :export? false
  :sensitive? true
  :encryption :when-encryption-key-set
  :audit :getter
  :can-read-from-env? true)

(defsetting git-sync-url
  (deferred-tru "The URL of the git repository to sync with, such as `https://github.com/acme-inco/metabase.git`. In the `folder` mode, the file URL of a folder on the server, such as `file:///srv/metabase`.")
  :feature :remote-sync
  :deprecated-name :remote-sync-url
  :type :string
  :visibility :admin
  :encryption :when-encryption-key-set
  :export? false
  :can-read-from-env? true)

(defsetting git-sync-type
  (deferred-tru "Whether this instance pushes synced content to the repository (read-write) or only pulls it (read-only). An instance in the `folder` mode only pulls, whatever this setting says.")
  :feature :remote-sync
  :deprecated-name :remote-sync-type
  :type :keyword
  :visibility :authenticated
  :export? false
  :encryption :no
  :default :read-only
  :getter (fn []
            (if (and (= :read-write (setting/get-value-of-type :keyword :git-sync-type))
                     (with-open [repo (repository)]
                       (protocol/writable? repo)))
              :read-write
              :read-only))
  :setter (fn [new-value]
            (let [new-value (or new-value :read-only)
                  valid-types #{:read-only :read-write}
                  value (or (valid-types (keyword new-value))
                            (throw (ex-info (tru "The git integration type must be read-only or read-write.")
                                            {:value new-value
                                             :options (seq valid-types)})))]
              (setting/set-value-of-type! :keyword :git-sync-type value)))
  :can-read-from-env? true)

(defsetting git-sync-branch-read-only
  (deferred-tru "Whether a read-write instance keeps the synced branch read-only: synced content is edited in worktrees, which push other branches, and changes reach the synced branch only through a reviewed pull request.")
  :feature :remote-sync
  :deprecated-name :remote-sync-branch-read-only
  :type :boolean
  :visibility :authenticated
  :export? false
  :encryption :no
  :default false
  :audit :getter)

(defsetting git-sync-mark-official
  (deferred-tru "Whether git integration marks synced content as official. While it does, Official collections show as regular collections, search and Metabot count only synced content as official, and the app hides content moderation.")
  :feature :remote-sync
  :type :boolean
  :visibility :admin-write-authed-read
  :export? false
  :encryption :no
  :default true
  :audit :getter)

(defsetting git-sync-transforms
  (deferred-tru "Whether git integration syncs transforms, with their folders, tags and tests, and Python libraries.")
  :feature :remote-sync
  :deprecated-name :remote-sync-transforms
  :type :boolean
  :visibility :admin
  :export? false
  :encryption :no
  :default false
  :audit :getter)

(defenterprise library-synced?
  "Whether there is a Library and its Collection is remote-synced."
  :feature :remote-sync
  []
  (boolean (:is_remote_synced (collections/library-collection))))

(defenterprise transforms-synced?
  "Whether `git-sync-transforms` is on."
  :feature :remote-sync
  []
  (git-sync-transforms))

(defsetting git-sync-auto-import
  (deferred-tru "Whether a read-only instance pulls changes from the repository on a schedule.")
  :feature :remote-sync
  :deprecated-name :remote-sync-auto-import
  :type :boolean
  :visibility :authenticated
  :export? false
  :encryption :no
  :default false)

(defsetting git-sync-auto-import-rate
  (deferred-tru "How often, in minutes, a read-only instance that pulls automatically checks the repository for changes.")
  :feature :remote-sync
  :deprecated-name :remote-sync-auto-import-rate
  :type :integer
  :visibility :authenticated
  :export? false
  :encryption :no
  :default 5)

(defsetting git-sync-task-time-limit-ms
  (deferred-tru "How long, in milliseconds, a git integration task can go without a sign that it is still running before Metabase ends it.")
  :feature :remote-sync
  :deprecated-name :remote-sync-task-time-limit-ms
  :type :integer
  :visibility :authenticated
  :export? false
  :encryption :no
  :default (* 1000 60 5))

(defsetting git-sync-timeout-seconds
  (deferred-tru "How long, in seconds, git integration waits for the git repository to respond.")
  :feature :remote-sync
  :deprecated-name :remote-sync-git-timeout-seconds
  :type :integer
  :visibility :authenticated
  :export? false
  :encryption :no
  :default 60)

(defenterprise synced-content-official?
  "Whether synced content is the official content: git sync is on and marks it as official. Without the `:remote-sync`
  feature it is false."
  :feature :remote-sync
  []
  (boolean (and (git-sync-enabled) (git-sync-mark-official))))

(defenterprise current-worktree-read-only?
  "Whether remote sync keeps the rows it syncs read-only in the worktree the current thread works in: every worktree of
  a read-only instance, and the default worktree of one whose synced branch is read-only. Without the `:remote-sync`
  feature it is false: synced content can be edited, and the next force pull once the feature returns overwrites those
  edits."
  :feature :remote-sync
  []
  (boolean (and (git-sync-enabled)
                (or (= :read-only (git-sync-type))
                    (and (git-sync-branch-read-only) (not (mdb/non-default-worktree?)))))))

(defenterprise worktrees-enabled?
  "Whether a request can work in a worktree other than the default one, which it can with the `:remote-sync` feature
  unless the instance syncs with a folder, which has no branches. On a read-only instance a worktree only pulls."
  :feature :remote-sync
  []
  (not (and (git-sync-enabled) (= :folder (git-sync-mode)))))

(defn branch
  "The branch the current request syncs: its worktree's, or the [[git-sync-branch]] setting in the main app."
  []
  (if-let [worktree-id (when (mdb/non-default-worktree?) (mdb/worktree-id))]
    (remote-sync.db/worktree-branch worktree-id)
    (setting/get :git-sync-branch)))

(defn- token
  "The token `settings` give, the saved one when they give none or give it obfuscated."
  [settings]
  (let [saved (setting/get :git-sync-token)]
    (if (or (not (contains? settings :git-sync-token))
            (= (:git-sync-token settings) (setting/obfuscate-value saved)))
      saved
      (:git-sync-token settings))))

(defn check-repository
  "Throws unless the repository can be reached with `settings`, settings not saved yet, and, in the `git` mode, has
  their `:git-sync-branch` when they give one; the URL and the token are the saved ones where `settings` leave them
  out."
  [settings]
  (let [url (or (:git-sync-url settings) (setting/get :git-sync-url))]
    (when (str/blank? url)
      (throw (ex-info (tru "Git integration isn''t set up.") {})))
    (with-open [repo (repository)]
      (protocol/check-connection repo {:git-sync-url    url
                                       :git-sync-token  (token settings)
                                       :git-sync-branch (:git-sync-branch settings)}))))

(defn default-branch
  "The default branch of the repository that `settings` leave remote sync set up with when they leave it no branch."
  [settings]
  (let [url    (if (contains? settings :git-sync-url) (:git-sync-url settings) (setting/get :git-sync-url))
        branch (if (contains? settings :git-sync-branch)
                 (:git-sync-branch settings)
                 (setting/get :git-sync-branch))]
    (when (and (not (str/blank? url)) (str/blank? branch))
      (with-open [repo (repository)]
        (protocol/default-branch repo {:git-sync-url url :git-sync-token (token settings)})))))

(def ^:private setting-keys
  [:git-sync-url :git-sync-token :git-sync-type :git-sync-branch :git-sync-auto-import
   :git-sync-branch-read-only :git-sync-mark-official])

(defn deprecated-setting-keys
  "The `:deprecated-name` of each setting that [[save!]] takes, mapped to the setting's key."
  []
  (into {}
        (keep (fn [k]
                (when-let [deprecated-name (:deprecated-name (setting/resolve-setting k))]
                  [deprecated-name k])))
        (conj setting-keys :git-sync-transforms)))

(defn save!
  "Saves the remote sync `settings`, except those set by environment variables, in the default worktree only, checking
  the repository first when they change it, and syncing `default-branch` when they name none. Throws a 400 when the
  branch to sync has a worktree. A blank URL turns remote sync off: it deletes the worktrees, clears the URL,
  token, branch and `git-sync-branch-read-only`, resets `git-sync-mark-official` to on, and stops syncing every
  collection but the Library and what is in it."
  [settings default-branch]
  (mdb/check-default-worktree (tru "Git integration settings can only be changed in the default worktree."))
  (let [settings (into {} (remove #(= :env (setting/get-raw-value-source (key %)))) (select-keys settings setting-keys))]
    (if (and (contains? settings :git-sync-url) (str/blank? (:git-sync-url settings)))
      (do (remote-sync-worktree/delete-remote-sync-worktrees! (mapv :id (remote-sync.db/non-default-worktrees)))
          (run! #(setting/set! % nil) [:git-sync-url :git-sync-token :git-sync-branch
                                       :git-sync-branch-read-only :git-sync-mark-official])
          (collections/clear-remote-synced-collection!))
      (do
        (doseq [branch [(:git-sync-branch settings) default-branch]
                :when  (and (not (str/blank? branch)) (remote-sync.db/worktree-of-branch-exists? branch))]
          (throw (ex-info (tru "The branch {0} has a worktree. Delete the worktree first." branch)
                          {:status-code 400})))
        (when (some settings [:git-sync-url :git-sync-token :git-sync-branch])
          (check-repository settings))
        (t2/with-transaction [_conn]
          (doseq [[k v] (cond-> settings
                          (not= :env (setting/get-raw-value-source :git-sync-token))
                          (assoc :git-sync-token (token settings)))]
            (setting/set! k v)))
        (when (and (setting/get :git-sync-url) (str/blank? (setting/get :git-sync-branch)))
          (setting/set! :git-sync-branch default-branch))))))

(defn set-synced-content!
  "Syncs the top-level collections whose id `collections` maps to true, and their descendants, and stops syncing those
  it maps to false; syncs transforms or stops syncing them as `transforms?` says, unless it is nil or an environment
  variable sets `git-sync-transforms`. Refuses a change after which synced content depends on content that isn't
  synced."
  [collections transforms?]
  (let [set-transforms? (and (some? transforms?)
                             (not= transforms? (git-sync-transforms))
                             (not= :env (setting/get-raw-value-source :git-sync-transforms)))]
    (when (or (seq collections) set-transforms?)
      (when (current-worktree-read-only?)
        (throw (ex-info (tru "You can''t change which collections sync while synced content is read-only here.") {:status-code 400})))
      (t2/with-transaction [_conn]
        (when set-transforms?
          (git-sync-transforms! transforms?))
        (let [id->collection (m/index-by :id (remote-sync.db/collections (vec (keys collections))))]
          (doseq [id   (keys collections)
                  :let [collection (id->collection id)]]
            (when-not (and collection (= "/" (:location collection)) (nil? (:personal_owner_id collection)))
              (throw (ex-info (tru "Only top-level collections that are not personal can be synced.")
                              {:status-code 400 :collection-id id}))))
          (doseq [synced? [true false]]
            (collections/set-remote-synced! (keep (fn [[id v]] (when (= synced? v) (id->collection id))) collections)
                                            synced?)))
        (when-let [dependencies (seq (remote-sync.dependencies/unsynced-dependencies))]
          (throw (ex-info (tru "Synced content uses content that isn''t synced.")
                          {:status-code 400 :unsynced-dependencies dependencies})))))))
