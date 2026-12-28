(ns metabase-enterprise.remote-sync.util
  "Checking and saving the settings of the repository remote sync syncs with."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.protocol :as protocol]
   [metabase-enterprise.remote-sync.settings :as remote-sync.settings]
   [metabase.app-db.core :as mdb]
   [metabase.collections.core :as collections]
   [metabase.settings.core :as setting]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- token
  "The token `settings` give, the saved one when they give none or give it obfuscated."
  [settings]
  (let [saved (remote-sync.settings/git-sync-token)]
    (if (or (not (contains? settings :git-sync-token))
            (= (:git-sync-token settings) (setting/obfuscate-value saved)))
      saved
      (:git-sync-token settings))))

(defn check-repository
  "Throws unless the repository can be reached with `settings`, settings not saved yet, and, in the `git` mode, has
  their `:git-sync-branch` when they give one; the URL and the token are the saved ones where `settings` leave them
  out."
  [settings]
  (let [url (or (:git-sync-url settings) (remote-sync.settings/git-sync-url))]
    (when (str/blank? url)
      (throw (ex-info (tru "Git integration isn''t set up.") {})))
    (with-open [repo (remote-sync.settings/repository)]
      (protocol/check-connection repo {:git-sync-url    url
                                       :git-sync-token  (token settings)
                                       :git-sync-branch (:git-sync-branch settings)}))))

(defn default-branch
  "The default branch of the repository that `settings` leave remote sync set up with when they leave it no branch."
  [settings]
  (let [url    (if (contains? settings :git-sync-url) (:git-sync-url settings) (remote-sync.settings/git-sync-url))
        branch (if (contains? settings :git-sync-branch)
                 (:git-sync-branch settings)
                 (remote-sync.settings/git-sync-branch))]
    (when (and (not (str/blank? url)) (str/blank? branch))
      (with-open [repo (remote-sync.settings/repository)]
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

(mu/defn- check-branches-have-no-worktree :- :nil
  "Throws a 400 when one of `branches` has a worktree. Leaves out a blank branch."
  [branches :- [:sequential [:maybe :string]]]
  (doseq [branch branches
          :when  (and (not (str/blank? branch)) (remote-sync.db/worktree-of-branch-exists? branch))]
    (throw (ex-info (tru "The branch {0} has a worktree. Delete the worktree first." branch)
                    {:status-code 400}))))

(defn save!
  "Saves the remote sync `settings`, except those set by environment variables, in the default worktree only, checking
  the repository first when they change it, and syncing `default-branch` when they name none. Throws a 400 when the
  save would make the main app sync another branch, and that branch has a worktree. A blank URL turns remote sync off:
  it clears the URL, token, branch and `git-sync-branch-read-only`, resets `git-sync-mark-official` to on, and stops
  syncing every collection but the Library and what is in it. Throws a 400 for a blank URL while a worktree other than
  the default one exists."
  [settings default-branch]
  (mdb/check-default-worktree (tru "Git integration settings can only be changed in the default worktree."))
  (let [settings (into {} (remove #(= :env (setting/get-raw-value-source (key %)))) (select-keys settings setting-keys))]
    (if (and (contains? settings :git-sync-url) (str/blank? (:git-sync-url settings)))
      (do (when (seq (remote-sync.db/non-default-worktrees))
            (throw (ex-info (tru "Delete the worktrees first, then turn the git integration off.")
                            {:status-code 400})))
          (run! #(setting/set! % nil) [:git-sync-url :git-sync-token :git-sync-branch
                                       :git-sync-branch-read-only :git-sync-mark-official])
          (collections/clear-remote-synced-collection!))
      (do
        (when (some settings [:git-sync-url :git-sync-token :git-sync-branch])
          (check-repository settings))
        ;; after the call to the git server, during which a worktree of the branch can be created
        (let [synced-branch (remote-sync.settings/git-sync-branch)
              branch        (:git-sync-branch settings synced-branch)]
          (check-branches-have-no-worktree
           (remove #{synced-branch} [(if (str/blank? branch) default-branch branch)])))
        (t2/with-transaction [_conn]
          (doseq [[k v] (cond-> settings
                          (not= :env (setting/get-raw-value-source :git-sync-token))
                          (assoc :git-sync-token (token settings)))]
            (setting/set! k v)))
        (when (and (remote-sync.settings/git-sync-url) (str/blank? (remote-sync.settings/git-sync-branch)))
          (setting/set! :git-sync-branch default-branch))))))
