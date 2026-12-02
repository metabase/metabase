(ns metabase.remote-sync.worktree-test-util
  "Helpers for API tests of requests that work in a remote sync worktree."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]))

(defn worktree-request-options
  "The options of a test API request that works in the remote sync worktree with `worktree-id`."
  [worktree-id]
  {:request-options {:headers {"x-metabase-worktree-id" (str worktree-id)}}})

(defn do-with-read-write-instance!
  "Calls `f` on a read-write remote sync instance, which can work in worktrees, when the enterprise code is available."
  [f]
  (if config/ee-available?
    (mt/with-temporary-setting-values [remote-sync-type :read-write]
      (f))
    (f)))

(defn do-with-worktree!
  "Calls `f` with the id of a temporary remote sync worktree that has its built-in rows, with the `:remote-sync` feature
  on a read-write instance, deleting the worktree and its content after."
  [f]
  (mt/initialize-if-needed! :db :test-users)
  (mt/with-additional-premium-features #{:remote-sync}
    (do-with-read-write-instance!
     (fn []
       (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
         (mdb/with-worktree-scope worktree-id
           (remote-sync/ensure-built-ins!))
         (f worktree-id))))))

(defmacro with-worktree
  "Runs `body` with `worktree-id` bound to the id of a temporary remote sync worktree that has its built-in rows, with the
  `:remote-sync` feature, when the enterprise code is available."
  [[worktree-id] & body]
  `(do-with-worktree! (fn [~worktree-id] ~@body)))
