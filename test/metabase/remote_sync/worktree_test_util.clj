(ns metabase.remote-sync.worktree-test-util
  "Helpers for API tests of requests that work in a remote sync worktree."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn worktree-request-options
  "The options of a test API request that works in the remote sync worktree with `worktree-id`."
  [worktree-id]
  {:request-options {:headers {"x-metabase-worktree-id" (str worktree-id)}}})

(defn do-with-worktree!
  "Calls `f` with the id of a temporary remote sync worktree that has its built-in rows, with the `:remote-sync` feature,
  when the enterprise code is available, outside a transaction as a request would, deleting the worktree and its
  content after."
  [f]
  (when config/ee-available?
    (mt/initialize-if-needed! :db :test-users)
    (mt/with-additional-premium-features #{:remote-sync}
      (let [worktree-id (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch "test-branch"})]
        (try
          (mdb/with-worktree-scope (mdb/worktree-id->scope worktree-id)
            (remote-sync/ensure-built-ins!))
          (f worktree-id)
          (finally
            (t2/delete! :model/RemoteSyncWorktree :id worktree-id)))))))

(defmacro with-worktree
  "Runs `body` with `worktree-id` bound to the id of a temporary remote sync worktree that has its built-in rows, with the
  `:remote-sync` feature, when the enterprise code is available."
  [[worktree-id] & body]
  `(do-with-worktree! (fn [~worktree-id] ~@body)))
