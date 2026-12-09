(ns metabase-enterprise.remote-sync.settings
  "The repository remote sync syncs with, saving its settings, and which collections it syncs."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.dependencies :as remote-sync.dependencies]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.protocol.file-system :as file-system]
   [metabase-enterprise.remote-sync.protocol.git :as git]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.util :as u]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [toucan2.core :as t2])
  (:import
   (java.net URI URISyntaxException)))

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
  (deferred-tru "Where git integration keeps the synced content. With `git`, the default, it syncs with a git repository. With `file-system`, it pulls from folders on the disk of the server and never pushes: from the folder at the file URL in `git-sync-url`, which must exist, or from the folder at the file URL in `git-sync-branch` when that is set. Any other value means `git`.")
  :feature :remote-sync
  :type :keyword
  :visibility :admin
  :export? false
  :encryption :no
  :default :git
  :setter :none
  :doc "Only this environment variable sets it: the admin settings and the API can't change it."
  :getter (fn []
            (if (= :file-system (setting/get-value-of-type :keyword :git-sync-mode)) :file-system :git))
  :audit :never)

(defsetting git-sync-branch
  (deferred-tru "The branch of the repository to sync with, such as `main`. In the `file-system` mode, the file URL of the folder to pull in place of the folder at `git-sync-url`.")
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
  (deferred-tru "The URL of the git repository to sync with, such as `https://github.com/acme-inco/metabase.git`. In the `file-system` mode, the file URL of a folder on the server, such as `file:///srv/metabase`.")
  :feature :remote-sync
  :deprecated-name :remote-sync-url
  :type :string
  :visibility :admin
  :encryption :when-encryption-key-set
  :export? false
  :can-read-from-env? true)

(defsetting git-sync-type
  (deferred-tru "Whether this instance pushes synced content to the repository (read-write) or only pulls it (read-only). An instance in the `file-system` mode only pulls, whatever this setting says.")
  :feature :remote-sync
  :deprecated-name :remote-sync-type
  :type :keyword
  :visibility :authenticated
  :export? false
  :encryption :no
  :default :read-only
  :getter (fn []
            (if (and (= :git (git-sync-mode))
                     (= :read-write (setting/get-value-of-type :keyword :git-sync-type)))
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
  unless the instance is read-only."
  :feature :remote-sync
  []
  (not (and (git-sync-enabled) (= :read-only (git-sync-type)))))

(defn branch
  "The branch the current request syncs: its worktree's, or the [[git-sync-branch]] setting in the main app."
  []
  (if-let [worktree-id (when (mdb/non-default-worktree?) (mdb/worktree-id))]
    (remote-sync.db/worktree-branch worktree-id)
    (setting/get :git-sync-branch)))

(defn- repository-of
  "The repository at `url`, as the mode says: a git repository authenticated with `token`, or a folder. The caller must
  close it."
  ^java.io.Closeable [url token]
  (case (git-sync-mode)
    :git         (git/repository url token)
    :file-system (file-system/repository url)))

(defn repository
  "The repository of the remote sync settings, which the caller must close."
  ^java.io.Closeable []
  (repository-of (setting/get :git-sync-url) (setting/get :git-sync-token)))

(defn- token
  "The token `settings` give, the saved one when they give none or give it obfuscated."
  [settings]
  (let [saved (setting/get :git-sync-token)]
    (if (or (not (contains? settings :git-sync-token))
            (= (:git-sync-token settings) (setting/obfuscate-value saved)))
      saved
      (:git-sync-token settings))))

(defn- check-url
  "Throws unless `url` is an HTTP or HTTPS URL, a `file://` URL or a local path."
  [url]
  (when-not (or (u/url? url)
                (contains? #{nil "file"} (try (.getScheme (URI. url))
                                              (catch URISyntaxException _ ::invalid))))
    (throw (ex-info (tru "Use an HTTP or HTTPS repository URL, such as https://github.com/your-org/your-repo.git.")
                    {}))))

(defn check-repository
  "Throws unless the repository at the `:git-sync-url` of `settings`, the saved one by default, can be reached and has
  their `:git-sync-branch` when they give one. In the `git` mode it is reached with their token; in the `file-system`
  mode the URL and the branch are file URLs of folders."
  [settings]
  (let [url    (or (:git-sync-url settings) (setting/get :git-sync-url))
        branch (:git-sync-branch settings)]
    (when (str/blank? url)
      (throw (ex-info (tru "Git integration isn''t set up.") {})))
    (when (= :git (git-sync-mode))
      (check-url url))
    (with-open [repo (repository-of url (token settings))]
      (case (git-sync-mode)
        :git         (when-not (or (str/blank? branch) (some #{branch} (protocol/branches repo)))
                       (throw (ex-info (tru "The repository has no branch {0}." branch) {:branch branch})))
        :file-system (when-not (protocol/version repo branch)
                       (throw (ex-info (tru "The branch {0} is not the file URL of a folder on the server." branch)
                                       {:branch branch})))))))

(defn default-branch
  "The default branch of the repository that `settings` leave remote sync set up with when they leave it no branch."
  [settings]
  (let [url    (if (contains? settings :git-sync-url) (:git-sync-url settings) (setting/get :git-sync-url))
        branch (if (contains? settings :git-sync-branch)
                 (:git-sync-branch settings)
                 (setting/get :git-sync-branch))]
    (when (and (not (str/blank? url)) (str/blank? branch))
      (check-url url)
      (with-open [repo (repository-of url (token settings))]
        (protocol/default-branch repo)))))

(def ^:private setting-keys
  [:git-sync-url :git-sync-token :git-sync-type :git-sync-branch :git-sync-auto-import
   :git-sync-branch-read-only])

(defn deprecated-setting-keys
  "The `:deprecated-name` of each setting that [[save!]] takes, mapped to the setting's key."
  []
  (into {}
        (keep (fn [k]
                (when-let [deprecated-name (:deprecated-name (setting/resolve-setting k))]
                  [deprecated-name k])))
        setting-keys))

(defn- check-no-worktrees-for-read-only
  "Throws a 400 when `settings` make an instance whose git integration is on read-only while it has worktrees, which a
  read-only instance can't work in."
  [settings]
  (when (and (contains? settings :git-sync-type)
             (not= :read-write (keyword (:git-sync-type settings)))
             (git-sync-enabled)
             (= :read-write (git-sync-type))
             (seq (remote-sync.db/non-default-worktrees)))
    (throw (ex-info (tru "Delete the worktrees before publishing from Git.") {:status-code 400}))))

(defn save!
  "Saves the remote sync `settings`, except those set by environment variables, in the default worktree only, checking
  the repository first when they change it, refusing a switch to read-only while there are worktrees, turning remote
  sync off and deleting the worktrees for a blank URL and syncing `default-branch` when they name none."
  [settings default-branch]
  (mdb/check-default-worktree (tru "Git integration settings can only be changed in the default worktree."))
  (let [settings (into {} (remove #(= :env (setting/get-raw-value-source (key %)))) (select-keys settings setting-keys))]
    (if (and (contains? settings :git-sync-url) (str/blank? (:git-sync-url settings)))
      (do (remote-sync-worktree/delete-remote-sync-worktrees! (mapv :id (remote-sync.db/non-default-worktrees)))
          (run! #(setting/set! % nil) [:git-sync-url :git-sync-token :git-sync-branch
                                       :git-sync-branch-read-only])
          (collections/clear-remote-synced-collection!))
      (do
        (check-no-worktrees-for-read-only settings)
        (when (some settings [:git-sync-url :git-sync-token :git-sync-branch])
          (check-repository settings))
        (t2/with-transaction [_conn]
          (doseq [[k v] (cond-> settings
                          (not= :env (setting/get-raw-value-source :git-sync-token))
                          (assoc :git-sync-token (token settings)))]
            (setting/set! k v)))
        (when (and (setting/get :git-sync-url) (str/blank? (setting/get :git-sync-branch)))
          (setting/set! :git-sync-branch default-branch))))))

(defn set-synced-collections!
  "Syncs the top-level collections whose id `collections` maps to true, and their descendants, and stops syncing those
  it maps to false, refusing to stop syncing the Library and a change after which synced content depends on content
  that isn't synced."
  [collections]
  (when (seq collections)
    (when (current-worktree-read-only?)
      (throw (ex-info (tru "You can''t change which collections sync while synced content is read-only here.") {:status-code 400})))
    (t2/with-transaction [_conn]
      (let [id->collection (m/index-by :id (remote-sync.db/collections (vec (keys collections))))]
        (doseq [[id synced?] collections
                :let [collection (id->collection id)]]
          (when-not (and collection (= "/" (:location collection)) (nil? (:personal_owner_id collection)))
            (throw (ex-info (tru "Only top-level collections that are not personal can be synced.")
                            {:status-code 400 :collection-id id})))
          (when (and (not synced?) (= collections/library-collection-type (:type collection)))
            (throw (ex-info (tru "The Library always syncs.") {:status-code 400 :collection-id id}))))
        (doseq [synced? [true false]]
          (collections/set-remote-synced! (keep (fn [[id v]] (when (= synced? v) (id->collection id))) collections)
                                          synced?)))
      (when-let [dependencies (seq (remote-sync.dependencies/unsynced-dependencies))]
        (throw (ex-info (tru "Synced content uses content that isn''t synced.")
                        {:status-code 400 :unsynced-dependencies dependencies}))))))
