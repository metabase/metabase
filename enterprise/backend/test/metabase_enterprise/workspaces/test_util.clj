(ns metabase-enterprise.workspaces.test-util
  "Shared test helpers for the workspaces module."
  (:require
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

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

(defmacro with-workspace-mode
  "Run `body` in workspace mode, as `MB_WORKSPACES_ENABLED=true` gives it. Not in a `^:parallel` test: the env var is
   process-wide."
  [& body]
  `(mt/with-temp-env-var-value! [~'mb-workspaces-enabled "true"]
     ~@body))

(defn in-worktree
  "Call `thunk` as crowberto in the remote sync worktree with `worktree-id`."
  [worktree-id thunk]
  (mt/with-current-user (mt/user->id :crowberto)
    (mdb/do-with-worktree-scope {:type :worktree :worktree-id worktree-id} thunk)))

(defn insert-worktree-workspace!
  "Give the remote sync worktree with `worktree-id` a workspace that is already provisioned, as the instance that made
  it hands it over: insert its Workspace row, and a `:provisioned` WorkspaceDatabase row for each of
  `workspace-databases`, maps with `:database_id`, `:output_namespace` and `:database_details`, and optionally
  `:input_schemas`. Returns the id of the Workspace. The delete of the worktree deletes the rows."
  [worktree-id workspace-databases]
  (let [workspace-id (t2/insert-returning-pk! :model/Workspace {:name        (str "Worktree " worktree-id)
                                                                :creator_id  (mt/user->id :crowberto)
                                                                :worktree_id worktree-id})]
    (doseq [wsd workspace-databases]
      (t2/insert! :model/WorkspaceDatabase (merge {:input_schemas []}
                                                  wsd
                                                  {:workspace_id workspace-id :status :provisioned})))
    workspace-id))

(defn with-workspace-db!
  "Run `thunk` in workspace mode, as `MB_WORKSPACES_ENABLED=true` gives it, with the Database `db-id` writing to
   `schema` (its `database-workspace-schema`). Then leave workspace mode, restore the database's settings and delete
   every `TableRemapping` row of the worktree of this thread."
  [db-id schema thunk]
  (mt/with-temp-vals-in-db :model/Database db-id {:settings {:database-workspace-schema schema}}
    (with-workspace-mode
      (try (thunk)
           (finally (table-remapping/delete-all-table-remappings!))))))

(defn with-redshift-describe-filter-disabled
  "Call `thunk` so that the sync of a Redshift test Database describes every table of its schemas. The test code of
  the Redshift driver otherwise leaves out each table whose name does not start with the name of its dataset, and the
  tests of workspaces make tables with other names. On any other driver, call `thunk` as it is."
  [thunk]
  (if (= :redshift driver/*driver*)
    (with-bindings* {(requiring-resolve 'metabase.test.data.redshift/*override-describe-database-to-filter-by-db-name?*)
                     false}
      thunk)
    (thunk)))
