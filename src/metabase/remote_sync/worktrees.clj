(ns metabase.remote-sync.worktrees
  "Remote sync worktrees, which the enterprise remote sync module keeps."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.premium-features.defenterprise :refer [defenterprise]]
   [metabase.remote-sync.spec :as remote-sync.spec]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defenterprise worktrees-enabled?
  "Whether a request can work in a worktree other than the default one, which none can without the enterprise code."
  metabase-enterprise.remote-sync.settings
  []
  false)

(def ^:private default-worktree
  "The default worktree, the only one without the enterprise code, which keeps no times for it."
  {:id         mdb/default-worktree-id
   :branch     ""
   :is_default true
   :creator_id nil
   :created_at java.time.Instant/EPOCH
   :updated_at java.time.Instant/EPOCH})

(defenterprise worktrees
  "Every worktree, the default one first, which is the only one without the enterprise code."
  metabase-enterprise.remote-sync.models.remote-sync-worktree
  []
  [default-worktree])

(defn call-in-every-worktree
  "Calls `thunk` in the worktree this thread works in, then in each other worktree, for a write to a row every worktree
  shares whose effects on each worktree's own rows must take their write functions, not a foreign key's cascade; once
  when this thread works in every worktree at once. Returns nil; an exception stops it, and fails the write."
  [thunk]
  (if-let [current (mdb/worktree-id)]
    (do (thunk)
        (doseq [{:keys [id]} (worktrees)
                :when        (not= current id)]
          (mdb/with-worktree-scope id
            (thunk))))
    (thunk))
  nil)

(defenterprise worktree
  "The worktree with `worktree-id`, or nil."
  metabase-enterprise.remote-sync.models.remote-sync-worktree
  [worktree-id]
  (when (= mdb/default-worktree-id worktree-id)
    default-worktree))

(defenterprise user-worktree-id
  "The id of the worktree the user with `user-id` works in: the one they checked out, or the default one, the only one
  without the enterprise code."
  metabase-enterprise.remote-sync.models.remote-sync-worktree
  [_user-id]
  mdb/default-worktree-id)

(defenterprise delete-checkouts!
  "Delete the checkouts of the users with `user-ids`, who then work in the default worktree; there are none without the
  enterprise code."
  metabase-enterprise.remote-sync.models.remote-sync-worktree
  [_user-ids]
  nil)

(methodical/defmethod t2/simple-hydrate [:model/User :worktree]
  "The worktree the user works in: the one they checked out, or the default one, where everyone works while worktrees
  are not enabled."
  [_model k user]
  (assoc user k (worktree (if (worktrees-enabled?)
                            (user-worktree-id (:id user))
                            mdb/default-worktree-id))))

(defn ensure-built-ins!
  "Creates the built-in rows the remote sync worktree this thread works in lacks, of every model whose spec has
  `:ensure-built-ins`."
  []
  (doseq [model (keys (dissoc (methods remote-sync.spec/spec) :default))
          :let  [ensure! (:ensure-built-ins (remote-sync.spec/spec model))]
          :when ensure!]
    (ensure!)))
