(ns metabase-enterprise.workspaces.test-util
  "Shared test helpers for the workspaces module."
  (:require
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.test :as mt]))

(defn driver-loadable?
  "True iff `engine`'s driver class is on the test classpath. Wraps
   `driver/the-initialized-driver` so tests that walk all workspace-capable
   drivers can `(when (driver-loadable? :sqlserver) ...)` to silently skip
   rows for drivers absent from the current `DRIVERS` env. Used by per-driver
   corpus / remapping tests where most drivers are off-classpath on the
   default H2-only run."
  [engine]
  (try (driver/the-initialized-driver engine) true
       (catch Throwable _ false)))

(defn do-with-remappings-in-the-default-worktree!
  "Call `thunk` with the default worktree following TableRemappings, as only the other worktrees do. For transform runs,
  which no other worktree can make."
  [thunk]
  (mt/with-dynamic-fn-redefs [ws.remapping/worktree-has-remappings? (constantly true)]
    (try (thunk)
         (finally (table-remapping/delete-all-table-remappings!)))))

(defn with-workspace-db!
  "Run `thunk` with the transforms of the Database `db-id` writing to `schema`. Teardown deletes every
   `TableRemapping` row."
  [db-id schema thunk]
  (mt/with-dynamic-fn-redefs [ws/db-workspace-namespace #(when (= db-id %) {:schema schema})]
    (do-with-remappings-in-the-default-worktree! thunk)))

(defn do-in-a-worktree
  "Call `thunk` in a new remote sync worktree, which goes away after, with the TableRemappings that `thunk` left in it."
  [thunk]
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch (mt/random-name)}]
    (mdb/with-worktree-scope worktree-id
      (thunk))))
