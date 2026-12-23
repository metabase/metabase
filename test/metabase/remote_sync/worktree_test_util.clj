(ns metabase.remote-sync.worktree-test-util
  "Helpers for API tests of requests that work in a remote sync worktree."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.search.appdb.index :as search.index]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(defn worktree-request-options
  "The options of a test API request that works in the remote sync worktree with `worktree-id`."
  [worktree-id]
  {:request-options {:headers {"x-metabase-worktree-id" (str worktree-id)}}})

(defn do-with-worktree!
  "Calls `f` with the id of a temporary remote sync worktree with `attributes` that has its built-in rows, with the
  `:remote-sync` feature, deleting the worktree and its content after."
  [attributes f]
  (mt/initialize-if-needed! :db :test-users)
  (mt/with-additional-premium-features #{:remote-sync}
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} (merge {:branch "test-branch"} attributes)]
      (mdb/with-worktree-scope worktree-id
        (remote-sync/ensure-built-ins!))
      (f worktree-id))))

(defmacro with-worktree
  "Runs `body` with `worktree-id` bound to the id of a temporary remote sync worktree that has its built-in rows, with the
  `:remote-sync` feature, when the enterprise code is available."
  [[worktree-id] & body]
  `(do-with-worktree! {} (fn [~worktree-id] ~@body)))

(defmacro with-isolated-worktree
  "[[with-worktree]] with a worktree that has an isolation schema of its own, so transforms can run in it."
  [[worktree-id] & body]
  `(do-with-worktree! {:use_isolation_schema true
                       :isolation_schema     (str driver.u/workspace-isolated-prefix (u/lower-case-en (mt/random-name)))}
                      (fn [~worktree-id] ~@body)))

(defn do-with-committed-worktree!
  "Calls `f` with the id of a new remote sync worktree, committed and with no built-in rows, then deletes the worktree
  and the search index tables left without metadata."
  [f]
  ;; Committed, unlike the worktree of [[with-worktree]], because the search index metadata that references it is
  ;; written on a connection of its own.
  (let [worktree-id (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch (str "test-branch-" (random-uuid))})]
    (try
      (f worktree-id)
      (finally
        (t2/delete! :model/RemoteSyncWorktree :id worktree-id)
        (search.index/delete-obsolete-tables!)))))

(defmacro with-committed-worktree
  "Runs `body` with `worktree-id` bound to the id of a new remote sync worktree, committed and with no built-in rows,
  then deletes the worktree and the search index tables left without metadata."
  [[worktree-id] & body]
  `(do-with-committed-worktree! (fn [~worktree-id] ~@body)))
