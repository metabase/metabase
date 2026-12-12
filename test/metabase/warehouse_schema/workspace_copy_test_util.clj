(ns metabase.warehouse-schema.workspace-copy-test-util
  "Helpers for tests that write copy records of Tables, or that choose what this process knows about them."
  (:require
   [metabase.app-db.worktree :as mdb.worktree]
   [metabase.global-system.mutable-component :as mc]
   [metabase.warehouse-schema.db :as warehouse-schema.db]))

(set! *warn-on-reflection* true)

(defn do-with-copy-worktrees
  "Call `thunk` on a thread whose queries start out knowing that the worktrees with `worktree-ids`, and no others, have
  copy records of Tables, as read `seconds-ago`. What the thread learns stays out of the state of this process, which
  other tests share."
  [worktree-ids seconds-ago thunk]
  (let [read-at (- (System/nanoTime) (* (long seconds-ago) 1000 1000 1000))]
    (mc/with-bindings {@#'mdb.worktree/copy-worktrees {:read-ids #'warehouse-schema.db/worktree-ids-with-workspace-copies
                                                       :read-at  read-at
                                                       :seen-at  (zipmap worktree-ids (repeat read-at))}}
      (thunk))))

(defmacro with-copy-worktrees
  "Run `body` with the queries of this thread starting out knowing that the worktrees with `worktree-ids`, and no
  others, have copy records of Tables. `[]` is what a process knows on an instance with no copies."
  [worktree-ids & body]
  `(do-with-copy-worktrees ~worktree-ids 0 (fn [] ~@body)))
