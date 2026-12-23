(ns metabase-enterprise.workspaces.manager.provisioning
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.workspace-database :as workspace-database]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.models.interface :as mi]
   [metabase.util.log :as log]
   [potemkin.types :as p]
   [toucan2.connection :as t2.connection]))

;;; ------------------------------------------------- Protocol -------------------------------------------------------

(p/defprotocol+ Provisioner
  "Wrapper around driver workspace-isolation multimethods for testability.
   The default [[dispatching-provisioner]] delegates to the real driver multimethods.
   Tests can reify custom implementations that fail on demand, count calls, etc."
  (details  [this driver database workspace]
    "Compute {:schema ... :database_details ...} for the workspace without touching
     the warehouse. Called before init! so destroy! can clean up a partial init.")
  (init!    [this driver database workspace]
    "Create isolated schema + user. `workspace` carries the precomputed `:schema`
     and `:database_details` from [[details]].")
  (grant!   [this driver database workspace schemas]
    "Grant read access on `schemas` to the workspace user/role. `schemas` is a
     vector of schema-name strings. A driver whose SQL names a catalog in front
     of the schema, such as SQL Server, takes the catalog from `database`.")
  (revoke!  [this driver database workspace schemas]
    "Revoke the read access [[grant!]] gave on `schemas`. Idempotent.")
  (destroy! [this driver database workspace]
    "Tear down isolated schema + user. Should be idempotent."))

(def dispatching-provisioner
  "Default Provisioner that dispatches to the driver multimethods.

   Each call is wrapped in [[driver.conn/with-admin-connection]] so the underlying
   driver impls acquire connections via the database's `:admin-details` overlay
   (when configured). Workspace DDL — `CREATE USER`, `CREATE SCHEMA`, `GRANT` —
   typically needs higher-privilege credentials than the regular query user, and
   the admin overlay is how operators provide them. `details` computes no DDL but
   still binds the overlay: some drivers derive connection strings/catalogs from
   the effective details."
  (reify Provisioner
    (details [_ driver database workspace]
      (driver.conn/with-admin-connection
        (driver/workspace-isolation-details driver database workspace)))
    (init! [_ driver database workspace]
      (driver.conn/with-admin-connection
        (driver/init-workspace-isolation! driver database workspace)))
    (grant! [_ driver database workspace schemas]
      (driver.conn/with-admin-connection
        (driver/grant-workspace-read-access! driver database workspace schemas)))
    (revoke! [_ driver database workspace schemas]
      (driver.conn/with-admin-connection
        (driver/revoke-workspace-read-access! driver database workspace schemas)))
    (destroy! [_ driver database workspace]
      (driver.conn/with-admin-connection
        (driver/destroy-workspace-isolation! driver database workspace)))))

;;; ---------------------------------------------- Implementation ----------------------------------------------------

(def ^:private ^:const provisioning-lock-timeout-seconds
  "Max wait for another node/thread to finish provisioning the same row."
  60)

(defn- wsd-lock-key
  "Per-row cluster-lock keyword."
  [workspace-database-id]
  (keyword "metabase-enterprise.workspaces.manager.provisioning"
           (str "wsd-" workspace-database-id)))

(defn do-with-workspace-database-lock
  "Run `thunk` while holding the per-row cluster lock for `workspace-database-id`.
   [[provision-single!]]/[[deprovision-single!]] take this same lock internally, so
   the acquisition here is reentrant — it lets a caller atomically combine an app-db
   change with provisioning under a single lock, acquired *before* the row is
   mutated (the lock-before-mutate order the rest of the system relies on)."
  [workspace-database-id thunk]
  (cluster-lock/with-cluster-lock {:lock            (wsd-lock-key workspace-database-id)
                                   :timeout-seconds provisioning-lock-timeout-seconds}
    (thunk)))

(defmacro with-workspace-database-lock
  "Sugar over [[do-with-workspace-database-lock]]."
  [workspace-database-id & body]
  `(do-with-workspace-database-lock ~workspace-database-id (fn [] ~@body)))

(def ^:private schema-change-lock-timeout-seconds
  "Max wait of a schema change for the per-row lock. The holder may be in a warehouse call for minutes, and a waiter
  holds a connection of the application database's pool."
  2)

(defn do-with-workspace-database-lock-or-busy
  "Run `thunk` while holding the per-row lock for `workspace-database-id`, as [[do-with-workspace-database-lock]] does,
  but throw `busy`, without running `thunk`, when another holder keeps the lock for
  [[schema-change-lock-timeout-seconds]]. There is no retry. On an H2 application database the lock is in-process and
  the call waits, holding no connection. An error of `thunk` reaches the caller as `thunk` threw it."
  [workspace-database-id busy thunk]
  (let [started? (volatile! false)]
    (try
      (cluster-lock/with-cluster-lock {:lock            (wsd-lock-key workspace-database-id)
                                       :timeout-seconds schema-change-lock-timeout-seconds
                                       :retry-config    {:max-retries 0}}
        (vreset! started? true)
        (thunk))
      (catch clojure.lang.ExceptionInfo e
        ;; the lock marks with `:lock-names` what it counts as a failure to take the lock, and that test also matches
        ;; a cancelled statement of `thunk`, after its warehouse calls may have changed the warehouse
        (throw (cond
                 (not (:lock-names (ex-data e))) e
                 @started?                       (or (ex-cause e) e)
                 :else                           busy))))))

(defn- wsd-iso-workspace
  "The synthetic workspace map from which all warehouse identifiers for a
  WorkspaceDatabase row are derived. Every provision/deprovision/teardown path
  must build the exact same map — teardown recomputes what provision computed."
  [workspace-database-id]
  {:id workspace-database-id :name (str "wsd-" workspace-database-id)})

(defn- provisioned-workspace
  "The workspace map of the provisioned WorkspaceDatabase `wsd`: [[wsd-iso-workspace]] with the row's stored `:schema`
  and `:database_details`."
  [wsd]
  (assoc (wsd-iso-workspace (:id wsd))
         :schema           (:output_namespace wsd)
         :database_details (:database_details wsd)))

;;; ---------------------------------------- Single-database operations -----------------------------------------------

(defn- nothing-to-tear-down?
  "Whether `t`, from init, says that nothing in the warehouse is this workspace's to tear down: see
  [[driver/init-workspace-isolation!]]. A teardown could drop a user of the same name that another parent owns."
  [t]
  (false? (:workspace/cleanup? (ex-data t))))

(defn- grant-both-ways!
  "Let the login of the provisioned workspace `ws-details` read the output schema of `other`, and the other way around."
  [provisioner driver db ws-details other]
  (grant! provisioner driver db ws-details [(:schema other)])
  (grant! provisioner driver db other [(:schema ws-details)]))

(defn- grant-to-base!
  "[[grant-both-ways!]] between `ws-details`, for `db`, and the Workspace `base-id` that it builds on, with the row of
  the base locked, so that no teardown of its login runs meanwhile. Throws a 409 when the base has no provisioned login
  for the Database any more."
  [provisioner driver db ws-details base-id]
  (letfn [(base-row []
            (or (ws.db/provisioned-workspace-database base-id (:id db))
                (throw (ex-info "The workspace that base_workspace_id names is no longer provisioned for this database."
                                {:status-code 409, :workspace_id base-id, :database_id (:id db)}))))]
    (with-workspace-database-lock (:id (base-row))
      (grant-both-ways! provisioner driver db ws-details (provisioned-workspace (base-row))))))

(defn- grant-to-workspaces-built-on!
  "[[grant-both-ways!]] between `ws-details`, for `db`, and each workspace that builds on the Workspace `workspace-id`
  and has the Database: a base that gets a Database again has a new login and schema there."
  [provisioner driver db ws-details workspace-id]
  (doseq [id (ws.db/ids-of-workspaces-built-on workspace-id)]
    (when-let [row (ws.db/provisioned-workspace-database id (:id db))]
      (with-workspace-database-lock (:id row)
        ;; a teardown may have run while this waited for the lock
        (when-let [row (ws.db/provisioned-workspace-database id (:id db))]
          (grant-both-ways! provisioner driver db ws-details (provisioned-workspace row)))))))

(defn- provision-locked!
  "The work of [[provision-workspace-database!]], under the per-row lock. When init's error says that it left nothing
  to tear down, deletes the row and returns that error; that return commits the delete with the lock's transaction,
  where a throw would roll it back. Throws any other failure, after tearing down what init and grant made."
  [workspace-database-id provisioner]
  (let [wsd (ws.db/workspace-database workspace-database-id)]
    (when-not wsd
      (throw (ex-info "WorkspaceDatabase not found" {:id workspace-database-id})))
    (when-not (= :provisioning (:status wsd))
      (throw (ex-info "WorkspaceDatabase must be :provisioning to provision"
                      {:id workspace-database-id :status (:status wsd)})))
    (let [db         (ws.db/database (:database_id wsd))
          driver     (driver.u/database->driver db)
          workspace  (wsd-iso-workspace workspace-database-id)
          ws-details (merge workspace (details provisioner driver db workspace))
          schemas    (vec (:input_schemas wsd))
          cleanup!   (fn []
                       (try
                         (destroy! provisioner driver db ws-details)
                         (catch Throwable destroy-t
                           (log/warnf destroy-t
                                      "Failed to clean up after provisioning failure for WorkspaceDatabase %s"
                                      workspace-database-id))))
          ;; only init's error can say that nothing is left to tear down: see [[driver/init-workspace-isolation!]]
          refusal    (try
                       (init! provisioner driver db ws-details)
                       nil
                       (catch Throwable t
                         (when-not (nothing-to-tear-down? t)
                           (cleanup!)
                           (throw t))
                         t))]
      (if refusal
        ;; the row is the record that warehouse objects may exist; there are none, and a later teardown of the row
        ;; would drop the user init refused
        (do (workspace-database/delete-workspace-database! workspace-database-id)
            refusal)
        (do (try
              (grant! provisioner driver db ws-details schemas)
              (when-let [base-id (:base_workspace_id (ws.db/workspace (:workspace_id wsd)))]
                (grant-to-base! provisioner driver db ws-details base-id))
              (grant-to-workspaces-built-on! provisioner driver db ws-details (:workspace_id wsd))
              (catch Throwable t
                (cleanup!)
                (throw t)))
            ;; this instance's clock, not SQL `now()`: on Postgres `now()` is the start of the lock's
            ;; transaction, before init ran
            (workspace-database/update-workspace-database! workspace-database-id
                                                           {:output_namespace (:schema ws-details)
                                                            :database_details (:database_details ws-details)
                                                            :status           :provisioned
                                                            :updated_at       (mi/current-timestamp)})
            nil)))))

(defn provision-workspace-database!
  "Provision an isolated output schema and user for a `:provisioning`
  WorkspaceDatabase row. Its login and those of the workspace it builds on, or
  of those that build on it, can read each other's output schemas.
  State transitions: `:provisioning` -> `:provisioned`
  on success, or back to `:unprovisioned` on failure. An init failure that
  leaves nothing to tear down deletes the row instead, before the per-row lock is
  released: a teardown waiting on that lock then finds no row, and destroys
  nothing."
  [workspace-database-id provisioner]
  (when-let [refusal (try
                       (with-workspace-database-lock workspace-database-id
                         (provision-locked! workspace-database-id provisioner))
                       (catch Throwable t
                         (workspace-database/update-workspace-database! workspace-database-id {:status     :unprovisioned
                                                                                               :updated_at (mi/current-timestamp)})
                         (throw t)))]
    (throw refusal))
  (ws.db/workspace-database workspace-database-id))

(defn deprovision-workspace-database!
  "Reverse provisioning for a `:deprovisioning` WorkspaceDatabase.
  State transitions: `:deprovisioning` -> `:unprovisioned` on success,
  or back to `:provisioned` on failure."
  [workspace-database-id provisioner]
  (try
    (with-workspace-database-lock workspace-database-id
      (let [wsd (ws.db/workspace-database workspace-database-id)]
        (when-not wsd
          (throw (ex-info "WorkspaceDatabase not found" {:id workspace-database-id})))
        (when-not (= :deprovisioning (:status wsd))
          (throw (ex-info "WorkspaceDatabase must be :deprovisioning to deprovision"
                          {:id workspace-database-id :status (:status wsd)})))
        (let [db        (ws.db/database (:database_id wsd))
              driver    (driver.u/database->driver db)
              workspace (provisioned-workspace wsd)]
          (destroy! provisioner driver db workspace)
          (workspace-database/update-workspace-database! workspace-database-id
                                                         {:output_namespace ""
                                                          :database_details {}
                                                          :status           :unprovisioned
                                                          :updated_at       (mi/current-timestamp)}))))
    (catch Throwable t
      (workspace-database/update-workspace-database! workspace-database-id {:status     :provisioned
                                                                            :updated_at (mi/current-timestamp)})
      (throw t)))
  (ws.db/workspace-database workspace-database-id))

(defn change-input-schemas!
  "Revoke read access on `revoke-schemas`, then grant it on `grant-schemas`, for the user of the provisioned
  WorkspaceDatabase `wsd`, then set its `input_schemas` to `input-schemas`. Revoking first means a failed grant never
  leaves a removed schema readable. A failed revoke throws before the row changes. When a grant follows a revoke that
  succeeded, the row first drops the revoked schemas, on its own connection, so a failed grant leaves no schema listed
  that the user can no longer read; unless that would leave no schema, since an empty list filters no schema, and the
  row then keeps its list. The row's `updated_at` does not change. The caller must hold the per-row lock
  ([[do-with-workspace-database-lock-or-busy]])."
  [wsd provisioner revoke-schemas grant-schemas input-schemas]
  (let [db        (ws.db/database (:database_id wsd))
        driver    (driver.u/database->driver db)
        workspace (provisioned-workspace wsd)]
    (when (seq revoke-schemas)
      (revoke! provisioner driver db workspace revoke-schemas)
      (let [remaining (vec (remove (set revoke-schemas) (:input_schemas wsd)))]
        (when (and (seq grant-schemas) (seq remaining))
          ;; a fresh autocommit connection: a failed grant rolls back the lock's transaction
          (binding [t2.connection/*current-connectable* nil]
            (workspace-database/update-workspace-database! (:id wsd) {:input_schemas remaining})))))
    (when (seq grant-schemas)
      (grant! provisioner driver db workspace grant-schemas))
    (workspace-database/update-workspace-database! (:id wsd) {:input_schemas input-schemas})))

;;; ----------------------------------- High-level entry points (blocking) --------------------------------------------

(defn provision-single!
  "Flip a single WorkspaceDatabase to `:provisioning` and provision it synchronously.
   The row must be `:unprovisioned`. Returns the updated WorkspaceDatabase row."
  ([wsd-id]
   (provision-single! wsd-id dispatching-provisioner))
  ([wsd-id provisioner]
   (workspace-database/transition-workspace-database! wsd-id :unprovisioned :provisioning)
   (provision-workspace-database! wsd-id provisioner)))

(defn deprovision-single!
  "Flip a single WorkspaceDatabase to `:deprovisioning` and deprovision it synchronously.
   The row must be `:provisioned`. Returns the updated WorkspaceDatabase row."
  ([wsd-id]
   (deprovision-single! wsd-id dispatching-provisioner))
  ([wsd-id provisioner]
   (workspace-database/transition-workspace-database! wsd-id :provisioned :deprovisioning)
   (deprovision-workspace-database! wsd-id provisioner)))

(defn provision-workspace!
  "Flip every `:unprovisioned` WorkspaceDatabase under `workspace-id` to
  `:provisioning`, then provision each one synchronously (blocking).
  Returns the number of databases provisioned."
  ([workspace-id]
   (provision-workspace! workspace-id dispatching-provisioner))
  ([workspace-id provisioner]
   (let [triggered (workspace-database/transition-workspace-databases! workspace-id :unprovisioned :provisioning)]
     (when (pos? triggered)
       (doseq [id (ws.db/workspace-database-ids-with-status workspace-id :provisioning)]
         (try
           (provision-workspace-database! id provisioner)
           (catch Throwable t
             (log/warnf t "Failed to provision WorkspaceDatabase %s" id)))))
     triggered)))

(defn teardown-workspace-database!
  "Tear down one WorkspaceDatabase's warehouse isolation and, on success, delete
  its row. Used by the delete path and by create-workspace cleanup. Works from ANY
  state: the per-row cluster lock is taken first, so in-flight
  provisioning/deprovisioning on another node completes before we touch anything
  (or the lock times out and the teardown is reported as a failure), and the row
  is re-read under the lock so we see whatever that work persisted. Identifiers
  are the persisted ones, or
  recomputed deterministically from the row id via the provisioner's `details`
  ([[metabase.driver/workspace-isolation-details]]) for a crashed `:provisioning`
  row that never recorded anything.

  A `:never_started` row is the exception: it is deleted under the lock with no
  warehouse call, neither `details` nor `destroy!`. Init never ran for it, so the
  warehouse has nothing of its, and the names computed from its id may belong to
  another Metabase instance.

  There is no partial outcome: the teardown either fully succeeds or the row
  stays. The row is the durable record that warehouse resources may exist — it
  must survive instance crashes and disappear only once the warehouse footprint
  is confirmed gone. On success the WorkspaceDatabase row is DELETED.

  Throws on failure. When the destroy itself fails, the row bookkeeping runs
  first: the row is kept as `:teardown_failed` with its identifiers, since
  warehouse objects may remain. Failures before the destroy — lock timeout,
  identifier computation — throw without touching the row. Either way the
  teardown can be retried. Returns nil."
  [wsd provisioner]
  (with-workspace-database-lock (:id wsd)
    (when-let [wsd (ws.db/workspace-database (:id wsd))]
      (if (= :never_started (:status wsd))
        (do (workspace-database/delete-workspace-database! (:id wsd))
            nil)
        (let [db         (ws.db/database (:database_id wsd))
              driver     (driver.u/database->driver db)
              iso-ws     (wsd-iso-workspace (:id wsd))
              computed   (delay (details provisioner driver db iso-ws))
              schema     (or (not-empty (:output_namespace wsd))
                             (:schema @computed))
              db-details (if (seq (:database_details wsd))
                           (:database_details wsd)
                           (:database_details @computed))
              workspace  (assoc iso-ws :schema schema :database_details db-details)]
          (try
            (destroy! provisioner driver db workspace)
            (catch Throwable t
              ;; The rethrow rolls back the cluster lock's wrapping transaction on
              ;; postgres/mysql app DBs, so the keep-row bookkeeping needs its own
              ;; autocommit connection to survive it.
              ;; Store the identifiers this teardown used: a row reset by a failed provision,
              ;; or never provisioned, still holds "" and {} here.
              (binding [t2.connection/*current-connectable* nil]
                (workspace-database/update-workspace-database! (:id wsd) {:status           :teardown_failed
                                                                          :output_namespace schema
                                                                          :database_details db-details
                                                                          :updated_at       (mi/current-timestamp)}))
              (throw t)))
          (workspace-database/delete-workspace-database! (:id wsd))
          nil)))))

(defn mark-workspace-database-teardown-failed!
  "Set the WorkspaceDatabase with `workspace-database-id` to `:teardown_failed`, keeping its identifiers. Writes on a
  fresh autocommit connection, so the write survives the rollback of a surrounding transaction."
  [workspace-database-id]
  (binding [t2.connection/*current-connectable* nil]
    (workspace-database/update-workspace-database! workspace-database-id {:status     :teardown_failed
                                                                          :updated_at (mi/current-timestamp)})))

(defn mark-workspace-database-never-started!
  "Set the WorkspaceDatabase with `workspace-database-id` to `:never_started`, which makes its teardown skip the
  warehouse: see [[teardown-workspace-database!]]. Call it only for a row whose provisioning never started. A row
  whose init ran, even one that failed, may have warehouse objects that only a teardown removes. Writes on a fresh
  autocommit connection, so the write survives the rollback of a surrounding transaction."
  [workspace-database-id]
  (binding [t2.connection/*current-connectable* nil]
    (workspace-database/update-workspace-database! workspace-database-id {:status     :never_started
                                                                          :updated_at (mi/current-timestamp)})))

(defn abandon-teardown-failed-workspace-database!
  "Delete the WorkspaceDatabase `wsd` without a warehouse teardown, when it is
  `:teardown_failed`. Use it only when the warehouse is gone for good. Its objects
  may remain, so the identifiers are logged at WARN for manual cleanup.
  Rows in any other state are left alone. Returns nil."
  [wsd]
  (with-workspace-database-lock (:id wsd)
    (when-let [wsd (ws.db/workspace-database (:id wsd))]
      (when (= :teardown_failed (:status wsd))
        ;; Log only identifiers, never the whole details map: it can hold passwords.
        (log/warnf "Abandoning WorkspaceDatabase %s without warehouse teardown; clean up by hand: database %s, output namespace %s, database user %s, database role %s"
                   (:id wsd) (:database_id wsd) (pr-str (:output_namespace wsd))
                   (pr-str (get-in wsd [:database_details :user]))
                   (pr-str (get-in wsd [:database_details :role])))
        (workspace-database/delete-workspace-database! (:id wsd))))
    nil))

(defn deprovision-workspace!
  "Flip every `:provisioned` WorkspaceDatabase under `workspace-id` to
  `:deprovisioning`, then deprovision each one synchronously (blocking).
  Returns the number of databases deprovisioned."
  ([workspace-id]
   (deprovision-workspace! workspace-id dispatching-provisioner))
  ([workspace-id provisioner]
   (let [triggered (workspace-database/transition-workspace-databases! workspace-id :provisioned :deprovisioning)]
     (when (pos? triggered)
       (doseq [id (ws.db/workspace-database-ids-with-status workspace-id :deprovisioning)]
         (try
           (deprovision-workspace-database! id provisioner)
           (catch Throwable t
             (log/warnf t "Failed to deprovision WorkspaceDatabase %s" id)))))
     triggered)))
