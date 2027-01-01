(ns metabase.app-db.core
  "API namespace for the application database (app-db).

  It has a few different functions you might need:
  - A connectible for the app-db [[app-db]] and [[data-source]]
  - Information about the app-db: [[db-is-set-up?]], [[db-type]], [[quoting-style]]
  - a few other random functions that have built up for different purposes.

  Namespaces outside of src/metabase/app_db/ should not use any metabase.app-db.* namespace but use this api namespace."
  (:refer-clojure :exclude [compile])
  (:require
   [clojure.core.memoize :as memoize]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.connection-pool-setup :as mdb.connection-pool-setup]
   [metabase.app-db.data-source :as mdb.data-source]
   [metabase.app-db.db :as mdb.db]
   [metabase.app-db.encryption :as mdb.encryption]
   [metabase.app-db.env :as mdb.env]
   [metabase.app-db.format]
   [metabase.app-db.jdbc-protocols :as mdb.jdbc-protocols]
   [metabase.app-db.liquibase :as liquibase]
   [metabase.app-db.query]
   [metabase.app-db.query-cancelation]
   [metabase.app-db.setup :as mdb.setup]
   [metabase.app-db.spec :as mdb.spec]
   [metabase.app-db.transient-error]
   [metabase.app-db.worktree :as mdb.worktree]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as global-system]
   [potemkin :as p]))

(set! *warn-on-reflection* true)

(comment metabase.app-db.format/keep-me
         metabase.app-db.query/keep-me
         metabase.app-db.query-cancelation/keep-me
         metabase.app-db.transient-error/keep-me)

(p/import-vars
 [mdb.connection
  application-db-handle
  application-db
  data-source
  db-type
  do-with-application-db
  with-application-db
  do-before-commit
  do-after-commit
  do-after-rollback
  do-with-independent-connection-transaction
  in-transaction?
  mariadb?
  quartz-data-source
  quoting-style
  unique-identifier
  transaction-state
  with-unshared-connection]
 [mdb.connection-pool-setup
  application-db-max-pool-size
  c3p0-pool-monitor
  recent-activity?
  single-connection-pool-data-source]
 [mdb.data-source
  broken-out-details->DataSource]
 [mdb.env
  db-file]
 [mdb.worktree
  all-worktrees-scope
  check-default-worktree
  default-worktree-id
  default-worktree-scope
  do-with-worktree-scope
  with-all-worktrees-scope
  with-default-worktree-scope
  with-worktree-scope
  worktree-id
  non-default-worktree?
  worktree-scope]
 [mdb.jdbc-protocols
  clob->str]
 [mdb.encryption
  decrypt-db
  encrypt-db
  encryption-check-status
  encrypt-plaintext-columns!]
 [metabase.app-db.format
  format-sql]
 [mdb.setup
  can-connect-to-data-source?
  migrate!
  quote-for-application-db]
 [mdb.spec
  make-subname
  spec]
 [metabase.app-db.query
  compile
  create-partition-size
  delete-partition-size
  isa
  join
  qualify
  select-partition-size
  type-keyword->descendants
  upsert-query
  update-partition-size
  with-conflict-retry]
 [mdb.db
  application-database-details
  create-batched!
  current-timestamp
  current-timestamp-string
  delete-batched!
  delete-oldest-rows!
  do-with-lock-timeout
  increment-counts!
  insert-returning-instances!
  quartz-table
  query
  reducible-quartz-trigger-job-data
  select-batched
  select-batched-by-keys
  select-batched-map
  select-batched-reducible
  select-batched-set
  select-or-insert!
  select-partitions
  set-quartz-trigger-error-state!
  streaming-reducible
  streaming-reducible-query
  sum-batched
  update-batched!
  update-grouped!
  update-or-insert!]
 [metabase.app-db.query-cancelation
  query-canceled-exception?]
 [metabase.app-db.transient-error
  transient-error?]
 [liquibase
  changelog-by-id])

(defn app-db-reachable?
  "Whether the app DB answers a query on a connection of its own, outside any transaction of this thread."
  []
  (try
    (boolean (can-connect-to-data-source? (data-source)))
    (catch Exception _
      false)))

;; TODO -- consider whether we can just do this automatically when `getConnection` is called on
;; the application DB (or its data source)
(defn db-is-set-up?
  "True if the Metabase DB is setup and ready."
  []
  (= @(:status (mdb.connection/current-application-db)) ::setup-finished))

(defn finish-db-setup!
  "Mark the bound Metabase DB as set up and ready."
  []
  (reset! (:status (mdb.connection/current-application-db)) ::setup-finished))

(defn recompile-h2-views!
  "Recompile every view of the H2 app DB on `conn`, which H2 leaves invalid when a script restore creates a view before
  a table it reads (https://github.com/h2database/h2database/issues/3942)."
  [^java.sql.Connection conn]
  (with-open [stmt (.createStatement conn)]
    (let [view-names (with-open [rs (.executeQuery stmt (str "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.VIEWS "
                                                             "WHERE TABLE_SCHEMA = 'PUBLIC'"))]
                       (loop [acc []]
                         (if (.next rs) (recur (conj acc (.getString rs 1))) acc)))]
      (doseq [view-name view-names]
        (.execute stmt (format "ALTER VIEW \"%s\" RECOMPILE" view-name))))))

(defn verify-application-db-connection!
  "Open a connection to the bound application DB and check its server version. Throws on failure.
  Does *not* run migrations or any encryption checks — use [[setup-db!]] for the full bootstrap.
  This is the public, no-argument hook for tools that need to confirm appdb connectivity without
  modifying the schema."
  []
  (mdb.connection/record-mariadb!
   (mdb.setup/verify-db-connection (mdb.connection/db-type) (mdb.connection/data-source))))

(defn setup-db-without-migrations!
  "Like [[setup-db!]] but never runs migrations or mutates the schema. Idempotent: no-ops if the
  DB is already set up. Verifies connectivity, then marks the DB ready.

  For read-only tools (e.g. Data Complexity CLI) that need to query Toucan models against a live
  appdb without modifying it. Any schema mismatch surfaces as a runtime error at query time
  rather than during setup.

  Skips:
  - Liquibase migrations.
  - [[metabase.app-db.setup/check-encryption]], which may write the `encryption-check` sentinel or
    refuse to start when an encryption key is configured."
  []
  (when-not (db-is-set-up?)
    (verify-application-db-connection!)
    (finish-db-setup!)))

(defn app-db
  "The Application database. A record, but use accessors [[db-type]], [[data-source]], etc to access. Also
  implements [[javax.sql.DataSource]] directly, so you can call [[.getConnection]] on it directly."
  ^metabase.app_db.connection.ApplicationDB []
  (mdb.connection/current-application-db))

(defn setup-db!
  "Do general preparation of database by validating that we can connect. Caller can specify if we should run any pending
  database migrations. If DB is already set up, this function will no-op. Thread-safe.
  Callers must explicitly decide whether or not to create sample content during migrations with the
  `create-sample-content?` keyword argument. This should usually be `true` but is `false` for load-from-h2,
  serialization imports, and in some tests because the sample content makes tests slow enough to cause timeouts.

  `manage-encryption-state?` (default `true`) verifies MB_ENCRYPTION_SECRET_KEY against the database before migrations
  run and records the resulting encryption state afterwards; it is `false` for the commands that handle the
  encryption state themselves (`enable-encryption`, [[metabase.cmd.copy/copy!]])."
  [& {:keys [create-sample-content? manage-encryption-state?] :or {manage-encryption-state? true}}]
  {:pre [(some? create-sample-content?)]}
  (when-not (db-is-set-up?)
    ;; It doesn't really matter too much what we lock on, as long as the lock is per-application-DB e.g. so we can run
    ;; setup for DIFFERENT application DBs at the same time, but CAN NOT run it for the SAME application DB. We can just
    ;; use the application DB object itself to lock on since that will be a different object for different application
    ;; DBs.
    (let [app-db (mdb.connection/current-application-db)]
      (locking app-db
        (when-not (db-is-set-up?)
          (let [db-type       (db-type)
                data-source   (data-source)
                auto-migrate? (config/config-bool :mb-db-automigrate)]
            (mdb.setup/setup-db! db-type data-source {:auto-migrate?            auto-migrate?
                                                      :create-sample-content?   create-sample-content?
                                                      :manage-encryption-state? manage-encryption-state?}))
          (mdb.worktree/init-worktree-tables!)
          (finish-db-setup!)))))
  :done)

(defn release-migration-locks!
  "Wait up to `timeout-seconds` for the current process to release all migration locks, otherwise force release them."
  [timeout-seconds]
  (if (db-is-set-up?)
    :done
    (mdb.setup/release-migration-locks! (data-source) timeout-seconds)))

;; This process's use of the application DB, as a global-system component, so a halt releases the migration locks it
;; holds once the components that use the DB have stopped.
(def ^:private app-db-component
  (global-system/mutable-component-handle ::app-db (constantly nil)))

;; Chosen for Kubernetes' default termination grace period of 30 seconds.
(def ^:private shutdown-lock-timeout-seconds 20)

(defn start-app-db!
  "Register this process's use of the application DB with the global system, so a halt releases its migration locks.
  Does nothing if it is already registered."
  []
  (global-system/start! app-db-component
                        app-db
                        (fn [_] (release-migration-locks! shutdown-lock-timeout-seconds)))
  nil)

(defn stop-app-db!
  "Release the migration locks this process holds, waiting up to 20 seconds for a migration to finish first."
  []
  (when-not (global-system/stop! app-db-component)
    (release-migration-locks! shutdown-lock-timeout-seconds)))

(defn memoize-for-application-db
  "Like [[clojure.core/memoize]], but only memoizes for the current application database; memoized values will be
  ignored if the app DB is dynamically rebound. For TTL memoization with [[clojure.core.memoize]], set
  `:clojure.core.memoize/args-fn` instead; see [[metabase.driver.util/database->driver*]] for an example of how to do
  this."
  [f]
  (memoize/memo
   (vary-meta
    (fn [& args] (apply f args))
    assoc ::memoize/args-fn (fn [args] (cons (unique-identifier) args)))))

(defn increment-app-db-unique-indentifier!
  "Increment the [[unique-identifier]] of the application DB this thread sees.
  That is the bound one inside [[with-application-db]], otherwise the root.
  This flushes every cache keyed on it, including [[memoize-for-application-db]] caches such as the Settings cache.
  For testing only."
  []
  (assert (or (not config/is-prod?)
              (config/config-bool :mb-enable-test-endpoints)))
  (mc/swap! (mdb.connection/application-db-handle)
            assoc :id (swap! mdb.connection/application-db-counter inc)))
