(ns metabase-enterprise.workspaces.test-util
  "Shared test helpers for the workspaces module."
  (:require
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc :as sql-jdbc]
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
  "Run `thunk` in a remote sync worktree whose workspace writes the transforms of the Database `db-id` to `schema`, with
  the login `login`, by default the Database's own. The requests of :crowberto run in that worktree too. The worktree
  goes away after, with what `thunk` left in it."
  ([db-id schema thunk]
   (with-workspace-db! db-id schema {} thunk))
  ([db-id schema login thunk]
   (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch (mt/random-name)}
                  :model/Workspace {workspace-id :id} {:name (mt/random-name) :worktree_id worktree-id}
                  :model/WorkspaceDatabase _ {:workspace_id     workspace-id
                                              :database_id      db-id
                                              :input_schemas    []
                                              :output_namespace schema
                                              :database_details login
                                              :status           :provisioned}]
     (remote-sync-worktree/check-out-worktree! (mt/user->id :crowberto) worktree-id)
     (try
       (mt/with-additional-premium-features #{:remote-sync}
         (mdb/with-worktree-scope worktree-id
           (thunk)))
       (finally
         (sql-jdbc/close-worktree-pools! worktree-id))))))

(defn do-in-a-worktree
  "Call `thunk` in a new remote sync worktree, which goes away after, with the TableRemappings that `thunk` left in it."
  [thunk]
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch (mt/random-name)}]
    (mdb/with-worktree-scope worktree-id
      (thunk))))
