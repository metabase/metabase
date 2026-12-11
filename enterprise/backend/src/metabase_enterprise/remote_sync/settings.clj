(ns metabase-enterprise.remote-sync.settings
  "The repository remote sync syncs with, saving its settings, and which collections it syncs."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.dependencies :as remote-sync.dependencies]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.remote-sync.protocol :as protocol]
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

(defsetting remote-sync-enabled
  (deferred-tru "Whether git integration is on, which it is when a repository URL is set.")
  :feature :remote-sync
  :type :boolean
  :visibility :authenticated
  :export? false
  :setter :none
  :getter (fn [] (some? (setting/get :remote-sync-url)))
  :audit :never
  :doc false)

(defsetting remote-sync-branch
  (deferred-tru "The branch of the repository to sync with, such as `main`.")
  :feature :remote-sync
  :type :string
  :visibility :admin
  :encryption :when-encryption-key-set
  :export? false
  :can-read-from-env? true)

(defsetting remote-sync-token
  (deferred-tru "An access token for the git repository, such as a personal access token.")
  :feature :remote-sync
  :type :string
  :visibility :admin
  :doc true
  :export? false
  :sensitive? true
  :encryption :when-encryption-key-set
  :audit :getter
  :can-read-from-env? true)

(defsetting remote-sync-url
  (deferred-tru "The URL of the git repository to sync with, such as `https://github.com/acme-inco/metabase.git`.")
  :feature :remote-sync
  :type :string
  :visibility :admin
  :encryption :when-encryption-key-set
  :export? false
  :can-read-from-env? true)

(defsetting remote-sync-type
  (deferred-tru "Whether this instance pushes synced content to the repository (read-write) or only pulls it (read-only).")
  :feature :remote-sync
  :type :keyword
  :visibility :authenticated
  :export? false
  :encryption :no
  :default :read-only
  :getter (fn []
            (if (= :read-write (setting/get-value-of-type :keyword :remote-sync-type)) :read-write :read-only))
  :setter (fn [new-value]
            (let [new-value (or new-value :read-only)
                  valid-types #{:read-only :read-write}
                  value (or (valid-types (keyword new-value))
                            (throw (ex-info (tru "The git integration type must be read-only or read-write.")
                                            {:value new-value
                                             :options (seq valid-types)})))]
              (setting/set-value-of-type! :keyword :remote-sync-type value)))
  :can-read-from-env? true)

(defsetting remote-sync-branch-read-only
  (deferred-tru "Whether a read-write instance keeps the synced branch read-only: synced content is edited in worktrees, which push other branches, and changes reach the synced branch only through a reviewed pull request.")
  :feature :remote-sync
  :type :boolean
  :visibility :authenticated
  :export? false
  :encryption :no
  :default false
  :audit :getter)

(defsetting remote-sync-auto-import
  (deferred-tru "Whether a read-only instance pulls changes from the repository on a schedule.")
  :feature :remote-sync
  :type :boolean
  :visibility :authenticated
  :export? false
  :encryption :no
  :default false)

(defsetting remote-sync-auto-import-rate
  (deferred-tru "How often, in minutes, a read-only instance that pulls automatically checks the repository for changes.")
  :feature :remote-sync
  :type :integer
  :visibility :authenticated
  :export? false
  :encryption :no
  :default 5)

(defsetting remote-sync-task-time-limit-ms
  (deferred-tru "How long, in milliseconds, a git integration task can go without a sign that it is still running before Metabase ends it.")
  :feature :remote-sync
  :type :integer
  :visibility :authenticated
  :export? false
  :encryption :no
  :default (* 1000 60 5))

(defsetting remote-sync-git-timeout-seconds
  (deferred-tru "How long, in seconds, git integration waits for the git repository to respond.")
  :feature :remote-sync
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
  (boolean (and (remote-sync-enabled)
                (or (= :read-only (remote-sync-type))
                    (and (remote-sync-branch-read-only) (not (mdb/non-default-worktree?)))))))

(defenterprise worktrees-enabled?
  "Whether a request can work in a worktree other than the default one, which it can with the `:remote-sync` feature
  unless the instance is read-only."
  :feature :remote-sync
  []
  (not (and (remote-sync-enabled) (= :read-only (remote-sync-type)))))

(defn branch
  "The branch the current request syncs: its worktree's, or the `remote-sync-branch` setting in the main app."
  []
  (if-let [worktree-id (when (mdb/non-default-worktree?) (mdb/worktree-id))]
    (remote-sync.db/worktree-branch worktree-id)
    (setting/get :remote-sync-branch)))

(defn set-branch!
  "Make `new-branch` the branch the current request syncs: its worktree's, or the `remote-sync-branch` setting in the
  main app."
  [new-branch]
  (if-let [worktree-id (when (mdb/non-default-worktree?) (mdb/worktree-id))]
    (remote-sync.db/update-worktree! worktree-id {:branch new-branch})
    (setting/set! :remote-sync-branch new-branch)))

(defn repository
  "The repository of the remote sync settings, which the caller must close."
  ^java.io.Closeable []
  (git/repository (setting/get :remote-sync-url) (setting/get :remote-sync-token)))

(defn- token
  "The token `settings` give, the saved one when they give none or give it obfuscated."
  [settings]
  (let [saved (setting/get :remote-sync-token)]
    (if (or (not (contains? settings :remote-sync-token))
            (= (:remote-sync-token settings) (setting/obfuscate-value saved)))
      saved
      (:remote-sync-token settings))))

(defn- check-url
  "Throws unless `url` is an HTTP or HTTPS URL, a `file://` URL or a local path."
  [url]
  (when-not (or (u/url? url)
                (contains? #{nil "file"} (try (.getScheme (URI. url))
                                              (catch URISyntaxException _ ::invalid))))
    (throw (ex-info (tru "Use an HTTP or HTTPS repository URL, such as https://github.com/your-org/your-repo.git.")
                    {}))))

(defn check-repository
  "Throws unless the repository at the `:remote-sync-url` of `settings`, the saved one by default, can be reached with
  their token, and has their `:remote-sync-branch` when they give one."
  [settings]
  (let [url (or (:remote-sync-url settings) (setting/get :remote-sync-url))]
    (when (str/blank? url)
      (throw (ex-info (tru "Git integration isn''t set up.") {})))
    (check-url url)
    (let [branches (with-open [repo (git/repository url (token settings))]
                     (protocol/branches repo))
          branch   (:remote-sync-branch settings)]
      (when (and (not (str/blank? branch)) (not (some #{branch} branches)))
        (throw (ex-info (tru "The repository has no branch {0}." branch) {:branch branch}))))))

(defn default-branch
  "The default branch of the repository that `settings` leave remote sync set up with when they leave it no branch."
  [settings]
  (let [url    (if (contains? settings :remote-sync-url) (:remote-sync-url settings) (setting/get :remote-sync-url))
        branch (if (contains? settings :remote-sync-branch)
                 (:remote-sync-branch settings)
                 (setting/get :remote-sync-branch))]
    (when (and (not (str/blank? url)) (str/blank? branch))
      (check-url url)
      (with-open [repo (git/repository url (token settings))]
        (protocol/default-branch repo)))))

(def ^:private setting-keys
  [:remote-sync-url :remote-sync-token :remote-sync-type :remote-sync-branch :remote-sync-auto-import
   :remote-sync-branch-read-only])

(defn- check-no-worktrees-for-read-only
  "Throws a 400 when `settings` make an instance whose git integration is on read-only while it has worktrees, which a
  read-only instance can't work in."
  [settings]
  (when (and (contains? settings :remote-sync-type)
             (not= :read-write (keyword (:remote-sync-type settings)))
             (remote-sync-enabled)
             (= :read-write (remote-sync-type))
             (seq (remote-sync.db/non-default-worktrees)))
    (throw (ex-info (tru "Delete the worktrees before publishing from Git.") {:status-code 400}))))

(defn save!
  "Saves the remote sync `settings`, except those set by environment variables, in the default worktree only, checking
  the repository first when they change it, refusing a switch to read-only while there are worktrees, turning remote
  sync off and deleting the worktrees for a blank URL and syncing `default-branch` when they name none."
  [settings default-branch]
  (mdb/check-default-worktree (tru "Git integration settings can only be changed in the default worktree."))
  (let [settings (into {} (remove #(= :env (setting/get-raw-value-source (key %)))) (select-keys settings setting-keys))]
    (if (and (contains? settings :remote-sync-url) (str/blank? (:remote-sync-url settings)))
      (do (remote-sync-worktree/delete-remote-sync-worktrees! (mapv :id (remote-sync.db/non-default-worktrees)))
          (run! #(setting/set! % nil) [:remote-sync-url :remote-sync-token :remote-sync-branch
                                       :remote-sync-branch-read-only])
          (collections/clear-remote-synced-collection!))
      (do
        (check-no-worktrees-for-read-only settings)
        (when (some settings [:remote-sync-url :remote-sync-token :remote-sync-branch])
          (check-repository settings))
        (t2/with-transaction [_conn]
          (doseq [[k v] (cond-> settings
                          (not= :env (setting/get-raw-value-source :remote-sync-token))
                          (assoc :remote-sync-token (token settings)))]
            (setting/set! k v)))
        (when (and (setting/get :remote-sync-url) (str/blank? (setting/get :remote-sync-branch)))
          (setting/set! :remote-sync-branch default-branch))))))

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
