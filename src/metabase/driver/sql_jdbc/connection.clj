(ns metabase.driver.sql-jdbc.connection
  "Logic for creating and managing connection pools for SQL JDBC drivers. Implementations for connection-related driver
  multimethods for SQL JDBC drivers."
  (:refer-clojure :exclude [get-in mapv select-keys])
  (:require
   [clojure.java.jdbc :as jdbc]
   [metabase.audit-app.core :as audit-app]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.connection.workspaces :as driver.w]
   [metabase.driver.db :as driver.db]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.common :as sql-jdbc.common]
   [metabase.driver.sql-jdbc.connection.pool-lock :as pool-lock]
   [metabase.driver.sql-jdbc.connection.ssh-tunnel :as ssh]
   [metabase.driver.util :as driver.u]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util :as u]
   [metabase.util.connection :as u.connection]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [get-in mapv select-keys]]
   [potemkin :as p])
  (:import
   (com.google.common.cache Cache CacheBuilder RemovalNotification)
   (com.mchange.v2.c3p0 C3P0ProxyConnection ConnectionCustomizer DataSources PooledDataSource)
   (java.sql Connection SQLException)
   (java.time Duration)
   (javax.sql DataSource)
   (org.apache.logging.log4j Level)))

(set! *warn-on-reflection* true)

;;; these are provided as conveniences because these settings used to live here; prefer getting them from
;;; `driver.settings` instead going forward.
(p/import-vars
 [driver.settings
  jdbc-data-warehouse-unreturned-connection-timeout-seconds
  jdbc-data-warehouse-debug-unreturned-connection-stack-traces])

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                   Interface                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmulti connection-details->spec
  "Given a Database `details-map`, return an unpooled JDBC connection spec. Driver authors should implement this method,
  but you probably shouldn't be *USE* this method directly! If you want a pooled connection spec (which you almost
  certainly do), use [[db->pooled-connection-spec]] instead.

  DO NOT USE THIS METHOD DIRECTLY UNLESS YOU KNOW WHAT YOU ARE DOING! THIS RETURNS AN UNPOOLED CONNECTION SPEC! IF YOU
  WANT A CONNECTION SPEC FOR RUNNING QUERIES USE [[db->pooled-connection-spec]] INSTEAD WHICH WILL RETURN A *POOLED*
  CONNECTION SPEC."
  {:added "0.32.0" :arglists '([driver details-map])}
  driver/dispatch-on-initialized-driver-safe-keys
  :hierarchy #'driver/hierarchy)

(def ^:private spec-structural-keys
  "Keys that describe how to reach the JDBC driver rather than what to say to it."
  [:connection-uri :subname :subprotocol :classname :datasource :datasource-class])

(defn- spec-to-inspect
  "The connection spec `details` would produce, or nil when they do not make one. Used to read where a connection would
  go, never to open it.

  A `:write_data_details` or `:admin_details` overlay reaches us as a partial map that may not make a whole spec.
  Details that cannot produce a spec cannot open a connection either, so nil is a safe answer rather than a blind
  spot."
  [driver details]
  (try
    (connection-details->spec driver details)
    (catch Throwable e
      (log/debug e "Could not build a connection spec to check where it would connect")
      nil)))

(defn- spec-connection-string [spec]
  (or (:connection-uri spec) (:subname spec)))

(defmethod driver/connection-hosts :sql-jdbc
  [driver details]
  ;; Read from the connection string as well as the details, because the two disagree in both directions: a client
  ;; substitutes `localhost` for a host detail that is missing or blank, so the string names a host the details do
  ;; not; and a driver that builds its URL somewhere this cannot see (`:datasource`) leaves the details as the only
  ;; account of where it goes.
  (into (vec (driver/hosts-from-details details driver/default-host-detail-keys))
        (some-> (spec-to-inspect driver details)
                spec-connection-string
                sql-jdbc.common/connection-string-hosts)))

(defmethod driver/connection-parameter-hosts :sql-jdbc
  [driver details]
  ;; The parameters are read off the finished spec rather than off `:additional-options`, so that whatever the driver
  ;; folds in on its way there is covered too -- several drivers pass any detail key they do not recognize straight
  ;; through as a connection property.
  (if-let [spec (spec-to-inspect driver details)]
    (sql-jdbc.common/connection-parameter-hosts (spec-connection-string spec)
                                                (apply dissoc spec spec-structural-keys)
                                                (driver/host-carrying-parameters driver))
    []))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           Creating Connection Pools                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmulti data-warehouse-connection-pool-properties
  "c3p0 connection pool properties for connected data warehouse DBs. See
  https://www.mchange.com/projects/c3p0/#configuration_properties for descriptions of properties.

  The c3p0 dox linked above do a good job of explaining the purpose of these properties and why you might set them.
  Generally, I have tried to choose configuration options for the data warehouse connection pools that minimize memory
  usage and maximize reliability, even when it comes with some added performance overhead. These pools are used for
  powering Cards and the sync process, which are less sensitive to overhead than something like the application DB.

  Drivers that need to override the default properties below can provide custom implementations of this method."
  {:added "0.33.4" :arglists '([driver database])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmulti data-source-name
  "Name, from connection details, to use to identify a database in the c3p0 `dataSourceName`. This is used for so the
  DataSource has a useful identifier for debugging purposes.

  The default method uses the first non-nil value of the keys `:db`, `:dbname`, `:sid`, or `:catalog`; implement a new
  method if your driver does not have any of these keys in its details."
  {:changelog-test/ignore true, :arglists '([driver details]), :added "0.45.0"}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod data-source-name :default
  [_driver details]
  ((some-fn :db
            :dbname
            :sid
            :service-name
            :catalog)
   details))

(def ^:private pool-type->name-suffix
  "Suffix appended to the pool name for each non-default `::driver.conn/connection-pool-type`."
  {:write-data "-write"
   :admin      "-admin"
   :transform  "-transform"})

(mu/defn- pool-data-source-name :- :string
  "The c3p0 `dataSourceName` of `database`'s pool made with `details`, the [[driver.conn/effective-details]] of a
  connection context: `db-<id>-<driver>-<name>`, with `-write` (or the other suffixes in [[pool-type->name-suffix]])
  appended for a non-default pool type, then `-worktree-<id>` for a pool of a remote sync worktree's workspace login."
  [driver   :- :keyword
   database :- ::lib.schema.metadata/database
   details  :- :map]
  (str (format "db-%d-%s-%s" (u/the-id database) (name driver) (data-source-name driver details))
       (pool-type->name-suffix (::driver.conn/connection-pool-type details))
       (some->> (::driver.conn/worktree-id details) (str "-worktree-"))))

(defmethod data-warehouse-connection-pool-properties :default
  [driver database]
  {;; only fetch one new connection at a time, rather than batching fetches (default = 3 at a time). This is done in
   ;; interest of minimizing memory consumption
   "acquireIncrement"                     1
   ;; Never retry instead of the default of retrying 30 times (#51176)
   ;; While a couple queries may fail during a reboot, this should allow quicker recovery and less spinning on outdated
   ;; credentials
   ;; However, keep 1 retry for the tests to reduce flakiness.
   "acquireRetryAttempts"                 (if driver-api/is-test? 1 0)
   ;; [From dox] Seconds a Connection can remain pooled but unused before being discarded.
   "maxIdleTime"                          (* 3 60 60) ; 3 hours
   ;; In the case of serverless databases, we don't want to periodically
   ;; wake them up to keep a connection open (#58373).
   "minPoolSize"                          0
   "initialPoolSize"                      0
   "maxPoolSize"                          (driver.settings/jdbc-data-warehouse-max-connection-pool-size)
   ;; [From dox] The number of milliseconds a client calling getConnection() will wait for a Connection to be
   ;; checked-in or acquired when the pool is exhausted. Zero means wait indefinitely. Setting any positive value will
   ;; cause the getConnection() call to time out and break with an SQLException after the specified number of
   ;; milliseconds.
   ;;
   ;; Without this, once the pool hits maxPoolSize every additional query blocks forever waiting for a free
   ;; connection, so a backlog can grow without bound under load. With it, an over-loaded instance sheds load: the
   ;; checkout fails fast and the QP turns the resulting timeout into an HTTP 503 (see
   ;; [[metabase.driver.sql-jdbc.execute/do-with-resolved-connection]]). The number of queries allowed to wait at once
   ;; is separately bounded by [[driver.settings/jdbc-data-warehouse-connection-pool-max-pending-checkouts]].
   "checkoutTimeout"                      (driver.settings/jdbc-data-warehouse-connection-pool-checkout-timeout-ms)
   ;; [From dox] If true, an operation will be performed at every connection checkout to verify that the connection is
   ;; valid. [...] ;; Testing Connections in checkout is the simplest and most reliable form of Connection testing,
   ;; but for better performance, consider verifying connections periodically using `idleConnectionTestPeriod`. [...]
   ;; If clients usually make complex queries and/or perform multiple operations, adding the extra cost of one fast
   ;; test per checkout will not much affect performance.
   ;;
   ;; As noted in the C3P0 dox, this does add some overhead, but since all of our drivers are JDBC 4 drivers, they can
   ;; call `Connection.isValid()`, which is reasonably efficient. In my profiling enabling this adds ~100µs for
   ;; Postgres databases on the same machince and ~70ms for remote databases on AWS east testing against a local
   ;; server on the West Coast.
   ;;
   ;; This suggests the additional cost of this test is more or less based entirely to the network latency of the
   ;; request. IRL the Metabase server and data warehouse are likely to be located in closer geographical proximity to
   ;; one another than my trans-contintental tests. Thus in the majority of cases the overhead should be next to
   ;; nothing, and in the worst case close to imperceptible.
   ;;
   ;; Tests are the exception: CI drives remote warehouses over a slow link, and on Snowflake `isValid()` is a
   ;; heartbeat REST call, which makes the per-checkout test one of the largest single costs in the driver test
   ;; suite. There, verify on c3p0's background thread instead -- the same pairing the app DB pool
   ;; uses (see [[metabase.app-db.connection-pool-setup]]) -- so a stale connection is still culled without putting
   ;; a round trip in front of every query.
   "testConnectionOnCheckout"             (not driver-api/is-test?)
   ;; Seconds between background tests of idle, checked-in connections. Zero disables it, which is what we want
   ;; whenever `testConnectionOnCheckout` is already covering every connection handed out.
   "idleConnectionTestPeriod"             (if driver-api/is-test? 60 0)
   ;; [From dox] Number of seconds that Connections in excess of minPoolSize should be permitted to remain idle in the
   ;; pool before being culled. Intended for applications that wish to aggressively minimize the number of open
   ;; Connections, shrinking the pool back towards minPoolSize if, following a spike, the load level diminishes and
   ;; Connections acquired are no longer needed. If maxIdleTime is set, maxIdleTimeExcessConnections should be smaller
   ;; if the parameter is to have any effect.
   ;;
   ;; Kill idle connections above the minPoolSize after 5 minutes.
   "maxIdleTimeExcessConnections"         (* 5 60)
   ;; [From dox] Seconds. If set, if an application checks out but then fails to check-in [i.e. close()] a Connection
   ;; within the specified period of time, the pool will unceremoniously destroy() the Connection. This permits
   ;; applications with occasional Connection leaks to survive, rather than eventually exhausting the Connection
   ;; pool. And that's a shame. Zero means no timeout, applications are expected to close() their own
   ;; Connections. Obviously, if a non-zero value is set, it should be to a value longer than any Connection should
   ;; reasonably be checked-out. Otherwise, the pool will occasionally kill Connections in active use, which is bad.
   ;;
   ;; This should be the same as the query timeout. This theoretically shouldn't happen since the QP should kill
   ;; things after a certain timeout but it's better to be safe than sorry -- it seems like in practice some
   ;; connections disappear into the ether
   "unreturnedConnectionTimeout"          (driver.settings/jdbc-data-warehouse-unreturned-connection-timeout-seconds)
   ;; [From dox] If true, and if unreturnedConnectionTimeout is set to a positive value, then the pool will capture
   ;; the stack trace (via an Exception) of all Connection checkouts, and the stack traces will be printed when
   ;; unreturned checked-out Connections timeout. This is intended to debug applications with Connection leaks, that
   ;; is applications that occasionally fail to return Connections, leading to pool growth, and eventually
   ;; exhaustion (when the pool hits maxPoolSize with all Connections checked-out and lost). This parameter should
   ;; only be set while debugging, as capturing the stack trace will slow down every Connection check-out.
   ;;
   ;; As noted in the C3P0 docs, this does add some overhead to create the Exception at Connection checkout.
   ;; criterium/quick-bench indicates this is ~600ns of overhead per Exception created on my laptop, which is small
   ;; compared to the overhead added by testConnectionCheckout, above. The memory usage will depend on the size of the
   ;; stack trace, but clj-memory-meter reports ~800 bytes for a fresh Exception created at the REPL (which presumably
   ;; has a smaller-than-average stack).
   "debugUnreturnedConnectionStackTraces" (u/prog1 (driver.settings/jdbc-data-warehouse-debug-unreturned-connection-stack-traces)
                                            (when (and <> (not (driver-api/level-enabled? 'com.mchange Level/INFO)))
                                              (log/warn "jdbc-data-warehouse-debug-unreturned-connection-stack-traces"
                                                        "is enabled, but INFO logging is not enabled for the"
                                                        "com.mchange namespace. You must raise the log level for"
                                                        "com.mchange to INFO via a custom Log4j config in order to"
                                                        "see stacktraces in the logs.")))
   ;; Set the data source name so that the pool has a useful identifier, which incorporates the DB ID, driver, and name
   ;; from the details. It is the `database` label on the exported c3p0_* pool metrics, so a non-default pool type gets
   ;; a suffix: otherwise the default and write pools of one warehouse would share a label and overwrite each other.
   "dataSourceName"                       (pool-data-source-name driver
                                                                 database
                                                                 (driver.conn/effective-details database))})

(defn- connection-pool-spec
  "Like [[connection-pool/connection-pool-spec]] but also handles situations when the unpooled spec is a `:datasource`."
  [{:keys [^DataSource datasource], :as spec} pool-properties]
  (if datasource
    {:datasource (DataSources/pooledDataSource datasource (driver-api/map->properties pool-properties))}
    (driver-api/connection-pool-spec spec pool-properties)))

(defn ^:private default-ssh-tunnel-target-port [driver]
  (let [conn-props (driver.u/collect-all-props-by-name (driver/connection-properties driver))
        port-info (get conn-props "port")]
    (or (:default port-info)
        (:placeholder port-info))))

(defn- select-internal-keys-for-spec
  "Keep the ssh tunnel keys and others that might be carried on a connection spec or on details. `:tunnel-client` is
  the SSH client made for this tunnel alone, which [[ssh/close-tunnel!]] stops when the pool is destroyed."
  [spec-or-details]
  (select-keys spec-or-details [:tunnel-enabled :tunnel-session :tunnel-tracker :tunnel-client
                                :tunnel-entrance-port :tunnel-entrance-host]))

(defenterprise set-role-if-supported!
  "Sets the connection impersonation role of the current user, or the default role, on the connection `conn` to
  `database`; OSS has no connection impersonation, so the connection keeps its own user."
  metabase-enterprise.impersonation.driver
  [_driver _conn _database])

(declare destroy-pool!)

;; One value for the three maps that describe the open pools, so a pool, its details hash and its identity token are
;; added and removed together in one swap:
;;
;;   {:pools     {[database-id connection-type] pool-spec}
;;    :hashes    {[database-id connection-type] details-hash}
;;    :databases {identity-token [driver database]}
;;    :swapped   Guava Cache of [database-id details-hash] -> pool-spec}
;;
;; `:databases` holds the tokens of swapped pools as well as canonical ones. The swapped pools live in a cache of
;; their own, made at start, because the cache evicts and closes them by itself after a time without use.
;;
;; Pools are keyed by database id alone, so a test that binds another app DB shares pools with the root app DB's
;; Databases of the same ids.
(def ^:private pools-component
  (system/mutable-component-handle ::pools (constantly nil)))

(declare new-swapped-pools-cache)

(defn- close-all-pools!
  "Destroy every pool in the pools state `state`, as the global system halts.
  The swapped pools go first, through their cache's removal listener, which logs a failed close and goes on.
  A canonical pool that fails to close does not stop the rest.
  Once all have been tried, throws an ex-info whose `:failures` holds each database id with its exception, and whose
  cause is the first failure, with the others attached to it as suppressed exceptions."
  [{:keys [pools ^Cache swapped]}]
  ;; [[system/stop!]] calls this without the slot lock, which the removal listener takes as it closes each pool
  (when swapped
    (.invalidateAll swapped)
    (.cleanUp swapped))
  (let [failures (u/run-each! (for [[[database-id _connection-type] pool-spec] pools]
                                [database-id #(destroy-pool! database-id pool-spec)]))]
    (when (seq failures)
      (let [cause (second (first failures))]
        ;; so a log of the one exception shows every failure's stack trace; the cause itself is skipped, since two
        ;; closes can throw the same exception and an exception cannot suppress itself
        (doseq [[_ e] (rest failures)
                :when (not (identical? e cause))]
          (.addSuppressed ^Throwable cause e))
        (throw (ex-info "Some connection pools failed to close"
                        {:failures failures}
                        cause))))))

(defn- pools-state
  "The current pools state, starting an empty one on first use."
  []
  (system/ensure-started! pools-component
                          (fn []
                            {:pools {}, :hashes {}, :databases {}, :swapped (new-swapped-pools-cache)})
                          close-all-pools!))

(defn- swap-pools-state!
  "Apply `f` and `args` to the pools state, starting it first if needed, and return `[old new]`.
  Throws once the global system has halted.
  It holds the component's slot lock, which [[system/stop!]] also takes, so no write lands between a stop clearing
  the state and the next start, where it would bring back state the lifecycle no longer tracks."
  [f & args]
  (mc/with-slot-lock pools-component
    (pools-state)
    (apply mc/swap-vals! pools-component f args)))

(defn- pool-token
  "The c3p0 identity token of the pool in `pool-spec`, or nil if it is not a c3p0 pool."
  [pool-spec]
  (let [data-source (:datasource pool-spec)]
    (when (instance? PooledDataSource data-source)
      (.getIdentityToken ^PooledDataSource data-source))))

(defn- without-pool
  "The pools state `state` with `pool-spec` gone: its identity token always, and its cache entry and details hash
  only while `pool-spec` is still the pool cached under `cache-key`, so a newer pool another thread cached stays."
  [state cache-key pool-spec]
  (let [token (pool-token pool-spec)]
    (cond-> state
      (identical? pool-spec (get-in state [:pools cache-key]))
      (-> (update :pools dissoc cache-key)
          (update :hashes dissoc cache-key))

      token
      (update :databases dissoc token))))

(def ^:private swapped-pool-ttl-minutes
  "Time-to-live in minutes for swapped connection pools.
  Pools are evicted after this duration of inactivity (no access)."
  15)

(defn- live-swapped-cache?
  "Whether `cache` is the swapped-pool cache of the pools state this thread sees, without starting one."
  [cache]
  (identical? cache (:swapped @pools-component)))

(defn- new-swapped-pools-cache
  "A Guava cache of swapped connection pools with TTL-based expiration, keyed as [[swap-cache-key]] says.
  Pools are evicted after inactivity, and the removal listener closes each one it removes.
  Different swapped details for the same database get separate pools, while identical details share a pool."
  ^Cache []
  (let [cache (promise)]
    (deliver cache
             (.. (CacheBuilder/newBuilder)
                 (expireAfterAccess (Duration/ofMinutes swapped-pool-ttl-minutes))
                 (removalListener
                  (reify com.google.common.cache.RemovalListener
                    (^void onRemoval [_ ^RemovalNotification rn]
                      (let [[database-id _details-hash] (.getKey rn)
                            pool-spec                   (.getValue rn)]
                        (log/debugf "Evicting swapped pool for database %d (cause: %s)"
                                    database-id (.getCause rn))
                        (try
                          ;; a plain write, which starts nothing: once a stop has taken this cache out of the state,
                          ;; its tokens went with it
                          (mc/swap! pools-component
                                    (fn [state]
                                      (cond-> state
                                        (identical? @cache (:swapped state)) (without-pool nil pool-spec))))
                          (finally
                            (destroy-pool! database-id pool-spec)))
                        nil))))
                 (build)))
    @cache))

(defn- swapped-connection-pools
  "The swapped-pool cache of the current pools state."
  ^Cache []
  (:swapped (pools-state)))

(defn- pool-cache-key->connection-pool
  "The open pools, keyed by `[database-id connection-type]`."
  []
  (:pools (pools-state)))

(defonce ^:private ^ThreadLocal checkout-error
  (ThreadLocal.))

(defn- checkout-database
  "The Database to set the role for at checkout: the running query's own Database when it is the pool's, which is read
  fresh for each query, or else the `database` the pool was made for."
  [database]
  (or (when (driver-api/initialized?)
        (let [current (driver-api/database (driver-api/metadata-provider))]
          (when (= (:id current) (:id database))
            current)))
      database))

(p/deftype+ WarehouseConnectionCustomizer []
  ConnectionCustomizer
  (onAcquire [_this _connection _identity-token])
  (onCheckIn [_this _connection _identity-token])
  (onCheckOut [_this connection identity-token]
    (try
      ;; reads the root without starting the state, so a checkout on a pool left over from a halt does not restart it
      (let [[driver database] (or (get-in @pools-component [:databases identity-token])
                                  (throw (ex-info (tru "This connection pool is closed.") {})))]
        (set-role-if-supported! driver connection (checkout-database database)))
      (catch Throwable e
        (.set checkout-error e)
        (.close ^Connection connection))))
  (onDestroy [_this _connection _identity-token]))

(u.connection/register-c3p0-connection-customizer! WarehouseConnectionCustomizer)

(defn take-checkout-error!
  "The error raised setting the connection impersonation role on the connection last checked out on this thread, whose
  physical connection was closed instead, or nil; clears it."
  []
  (let [e (.get checkout-error)]
    (.remove checkout-error)
    e))

(mu/defn- create-pool!
  "Create a new C3P0 `ComboPooledDataSource` for connecting to the given `database` with `details`, by default the
   [[driver.conn/effective-details]] of the current connection context, and with [[WarehouseConnectionCustomizer]] to
   set the current user's connection impersonation role on every checkout."
  ([database :- ::lib.schema.metadata/database]
   (create-pool! database (driver.conn/effective-details database)))
  ([{:keys [id], driver :engine, :as database} :- ::lib.schema.metadata/database
    details                                     :- :map]
   (log/debug (u/format-color :cyan "Creating new connection pool for %s database %s (%s) ..."
                              driver id (driver.conn/connection-telemetry-info)))
   ;; the row, not `database`, which a caller can have read before the Database became a stub
   (some-> (driver.db/database-stub-flag id) driver.u/check-not-stub)
   (let [;; before the tunnel is set up, since incorporating it rewrites `:host` to the local tunnel entrance. Checking
         ;; here as well as at connection-test time narrows the DNS-rebinding window and covers databases that never
         ;; went through a connection test (serialization import, config files).
         _                   (driver.u/with-database-network-policy database
                               (driver.u/validate-connection-hosts! driver details))
         ;; likewise for parameters that were disallowed after the database was saved
         _                   (driver.u/validate-connection-parameters! driver details)
         details-with-tunnel (driver/incorporate-ssh-tunnel-details ;; If the tunnel is disabled this returned unchanged
                              driver
                              (update details :port #(or % (default-ssh-tunnel-target-port driver))))
         details-with-auth   (driver.u/fetch-and-incorporate-auth-provider-details
                              driver
                              id
                              details-with-tunnel)
         ;; the auth provider's response is merged into the details, so it can set parameters too
         _                   (driver.u/validate-connection-parameters! driver details-with-auth)
         spec                (connection-details->spec driver details-with-auth)
         properties          (assoc (data-warehouse-connection-pool-properties driver database)
                                    "connectionCustomizerClassName" (.getName WarehouseConnectionCustomizer)
                                    ;; from the details the pool is made with, which its key follows: the method's
                                    ;; name reads them again, and a worktree's workspace can change between the reads
                                    "dataSourceName" (pool-data-source-name driver database details))
         pool-spec           (connection-pool-spec spec properties)]
     (merge
      pool-spec
      ;; also capture entries related to ssh tunneling for later use
      (select-internal-keys-for-spec details-with-auth)
      (select-internal-keys-for-spec spec)
      ;; remember when the password/token expires — either baked into the details by an auth-provider,
      ;; or into the spec by a driver that derives it from the credential itself (e.g. Snowflake WIF's
      ;; JWT exp claim).
      (select-keys details-with-auth [:password-expiry-timestamp])
      (select-keys spec              [:password-expiry-timestamp])))))

(defn- destroy-pool! [database-id pool-spec]
  ;; INFO (not DEBUG) so pool destruction is visible in CI test-log artifacts: destroying a pool closes its
  ;; checked-out connections, which kills in-flight queries with errors like SQL Server's "The result set is
  ;; closed" (see DEV-2161). Pool destruction is rare and significant enough to warrant INFO in production too.
  (log/info (u/format-color :red "Closing old connection pool for database %s ..." database-id))
  (driver-api/destroy-connection-pool! pool-spec)
  (ssh/close-tunnel! pool-spec))

(mu/defn- pool-cache-key
  "Returns the cache key for connection pools: `[database-id, connection-type]`.
   Uses [[driver.conn/connection-pool-type]] so that a requested write connection
   without configured `:write-data-details` resolves to `:default`, reusing the
   existing pool instead of creating a duplicate."
  [database :- ::lib.schema.metadata/database]
  [(u/the-id database) (driver.conn/connection-pool-type database)])

(mu/defn- jdbc-spec-hash
  "Computes a hash value for the JDBC connection spec based on the effective connection details, for the purpose of
  determining if details changed and therefore the existing connection pool needs to be invalidated.
  Uses `details`, by default those [[driver.conn/effective-details]] gives for the current connection context."
  ([database :- ::lib.schema.metadata/database]
   (jdbc-spec-hash database (driver.conn/effective-details database)))
  ([{driver :engine} :- ::lib.schema.metadata/database
    details          :- :map]
   (hash (connection-details->spec driver details))))

(defn- set-canonical-pool!
  "Atomically update the canonical connection pool for a database and connection type.

  Use this function instead of writing the pools state directly because it properly closes down old pools in a
  thread-safe way, ensuring no more than one canonical pool is ever open for a specific database and connection type.

  `database` is the database the pool connects to, which [[WarehouseConnectionCustomizer]] reads on each checkout.
  If the pool cannot be cached, for example because the pools state is being stopped, the pool is destroyed and the
  error rethrown.

  This function is only for canonical (non-swapped) pools. Swapped pools are managed by the Guava cache."
  [cache-key details-hash pool-spec database]
  {:pre [(vector? cache-key) (some? details-hash) (some? pool-spec)]}
  (let [[database-id _connection-type] cache-key
        [old-state] (try
                      (swap-pools-state!
                       (fn [state]
                         (let [old-pool-spec (get-in state [:pools cache-key])
                               replaced?     (and old-pool-spec (not (identical? old-pool-spec pool-spec)))]
                           (-> state
                               (assoc-in [:hashes cache-key] details-hash)
                               (assoc-in [:pools cache-key] pool-spec)
                               (cond-> (pool-token pool-spec)
                                 (assoc-in [:databases (pool-token pool-spec)] [(:engine database) database]))
                               (cond-> replaced? (update :databases dissoc (pool-token old-pool-spec)))))))
                      ;; only the caching itself: a failure destroying the old pool below must not destroy the new one
                      (catch Throwable e
                        (try
                          (destroy-pool! database-id pool-spec)
                          (catch Throwable cleanup-error
                            (.addSuppressed e cleanup-error)))
                        (throw e)))]
    ;; if we replaced a different pool with the new pool that is different from the old one, destroy the old pool
    (when-let [old-pool-spec (get-in old-state [:pools cache-key])]
      (when-not (identical? old-pool-spec pool-spec)
        (destroy-pool! database-id old-pool-spec))))
  nil)

(mu/defn invalidate-pool-for-db!
  "Invalidates all connection pools for the Database with `db-id` (canonical -- all connection types -- and swapped) by
  closing them and removing from cache."
  [db-id :- ::lib.schema.id/database]
  (let [canonical-keys  (mapv (fn [conn-type] [db-id conn-type])
                              driver.conn/connection-types)
        pool-map        (pool-cache-key->connection-pool)
        canonical-count (count (filter pool-map canonical-keys))
        swapped         (swapped-connection-pools)
        ;; Find all swapped pool keys for this database (see [[swap-cache-key]])
        swapped-keys    (filter (fn [[cached-db-id]]
                                  (= cached-db-id db-id))
                                (keys (.asMap swapped)))]
    (log/infof "Invalidating connection pools for database %d (canonical count: %d, swapped count: %d)"
               db-id canonical-count (count swapped-keys))
    ;; Clear canonical pools for both connection types
    (doseq [cache-key canonical-keys
            :let      [[old-state] (swap-pools-state!
                                    (fn [state]
                                      (if-let [pool-spec (get-in state [:pools cache-key])]
                                        (without-pool state cache-key pool-spec)
                                        state)))
                       pool-spec (get-in old-state [:pools cache-key])]
            :when     pool-spec]
      (destroy-pool! db-id pool-spec))
    ;; Clear all swapped pools for this DB (removal listener will call destroy-pool!), outside the slot lock, which the
    ;; listener takes
    (doseq [cache-key swapped-keys]
      (.invalidate swapped cache-key))))

(mu/defn invalidate-worktree-pools!
  "Closes the connection pools of this process that connect with the workspace login of the remote sync worktree with
  `worktree-id` (see `::driver.conn/worktree-id`), to any Database, and removes them from the cache. The pools of other
  worktrees and of the Databases themselves stay open."
  [worktree-id :- pos-int?]
  (let [swapped (swapped-connection-pools)]
    ;; the removal listener closes each pool
    (doseq [[_database-id _details-hash pool-worktree-id :as cache-key] (keys (.asMap swapped))
            :when (= pool-worktree-id worktree-id)]
      (.invalidate swapped cache-key))))

(defn- empty-pool?
  [data-source]
  (and (instance? PooledDataSource data-source)
       (try
         (zero? (.getNumConnectionsDefaultUser ^PooledDataSource data-source))
         (catch SQLException _
           false))))

(defn invalidate-empty-pool!
  "Closes the cached pool for a given `data-source` if it has no connections. This should be called
   after a checkout from a pool fails, otherwise c3p0 will make repeated requests which can lock
   out certain DBs (#84206). We don't use [[pool-cache-key]] here to avoid looking up the database
   object from the app DB, which could fail or have a race condition across multiple pods."
  [data-source]
  (when (empty-pool? data-source)
    (doseq [[cache-key pool-spec] (pool-cache-key->connection-pool)
            :when (identical? (:datasource pool-spec) data-source)
            :let [db-id       (first cache-key)
                  ;; do not remove a newer pool that another thread put in the cache, or its details hash
                  [old-state] (swap-pools-state! without-pool cache-key pool-spec)]
            ;; only the thread whose swap removed the pool closes it
            :when (identical? pool-spec (get-in old-state [:pools cache-key]))]
      (log/warnf "Could not acquire a connection for database %d; closing its empty connection pool" db-id)
      (destroy-pool! db-id pool-spec))
    ;; swapped pools live in their own cache; its removal listener destroys the pool. Remove the entry only if it
    ;; still holds this pool, so that a newer pool that another thread put in the cache stays there.
    (doseq [[cache-key pool-spec] (.asMap ^Cache (swapped-connection-pools))
            :when (identical? (:datasource pool-spec) data-source)]
      (log/warnf "Could not acquire a connection for database %d; closing its empty swapped connection pool"
                 (first cache-key))
      (.remove (.asMap ^Cache (swapped-connection-pools)) cache-key pool-spec))))

(defn- log-ssh-tunnel-reconnect-msg! [db-id]
  (log/warn (u/format-color :red "ssh tunnel for database %s looks closed; marking pool invalid to reopen it" db-id))
  nil)

(defn- log-jdbc-spec-hash-change-msg! [db-id]
  (log/warn (u/format-color :yellow "Hash of database %s details changed; marking pool invalid to reopen it" db-id))
  nil)

(defn- log-password-expiry! [db-id]
  (log/warn (u/format-color :yellow "Password of database %s expired; marking pool invalid to reopen it" db-id))
  nil)

(defn- pool-invalidation-reason
  "Returns a keyword describing why a pool is invalid, or nil if valid.
  Possible reasons: :password-expired, :tunnel-closed."
  [pool-spec]
  (let [{:keys [password-expiry-timestamp tunnel-session]} pool-spec]
    (cond
      (and (int? password-expiry-timestamp)
           (<= password-expiry-timestamp (u/now-epoch-ms)))
      :password-expired

      (nil? tunnel-session)
      nil ;; no tunnel, valid

      (ssh/ssh-tunnel-open? pool-spec)
      nil ;; tunnel open, valid

      :else
      :tunnel-closed)))

(defn- log-pool-invalidation!
  "Log a warning about why a pool is being invalidated."
  [database-id reason]
  (case reason
    :password-expired (log-password-expiry! database-id)
    :tunnel-closed    (log-ssh-tunnel-reconnect-msg! database-id)
    :hash-changed     (log-jdbc-spec-hash-change-msg! database-id)
    nil))

(defn- get-pool-if-valid
  "Returns the pool-spec if it's valid, nil otherwise.
  Optionally logs the invalidation reason."
  [pool-spec database-id log-invalidation?]
  (if-let [reason (pool-invalidation-reason pool-spec)]
    (do
      (when log-invalidation?
        (log-pool-invalidation! database-id reason))
      nil)
    pool-spec))

(defn- swap-cache-key
  "Generate cache key for swapped pools from `details`, the effective details of `db`:
  [database-id, jdbc-spec-hash, worktree-id, pool-type].
  Different details (e.g., different user credentials) will produce different keys,
  ensuring each unique swap gets its own connection pool.
  Uses jdbc-spec-hash for stable hashing based on the actual connection spec.
  `worktree-id` is that of the remote sync worktree whose workspace login the pool connects with (the
  `::driver.conn/worktree-id` of `details`), else nil, so that the pools of one worktree can be closed without those of
  another. Such a pool also keys on its pool type, whose pool properties differ; any other swapped pool has nil there."
  [{:keys [id] :as db} details]
  (let [worktree-id (::driver.conn/worktree-id details)]
    [id
     (jdbc-spec-hash db details)
     worktree-id
     (when worktree-id (::driver.conn/connection-pool-type details))]))

(defn- get-swapped-pool
  "Get or create a swapped connection pool from the Guava cache of the current pools state.
  Validates that existing pools are still valid (password not expired, tunnel open).
  Pools are keyed as [[swap-cache-key]] says, so different swapped details get separate pools.
  `details` are the effective details of `db`, with any swap applied; the key and a new pool both use them.
  A pool made in a cache that a stop took out of the state meanwhile is closed, and the lookup runs again on the
  current state, which throws once the global system has halted."
  [{:keys [id] :as db} details]
  (let [cache     (swapped-connection-pools)
        cache-key (swap-cache-key db details)
        existing  (.getIfPresent cache cache-key)]
    (cond
      ;; No existing pool - create a new one
      (nil? existing)
      (let [pool-spec (.get cache
                            cache-key
                            (reify java.util.concurrent.Callable
                              (call [_]
                                (log/debugf "Creating new swapped connection pool for database %d with spec hash %d"
                                            id (second cache-key))
                                (let [pool-spec (create-pool! db details)
                                      token     (pool-token pool-spec)]
                                  ;; checkouts read the database from the pools state, as for a canonical pool. A plain
                                  ;; write, so a stop meanwhile is not undone by a start; the check below catches it.
                                  (try
                                    (when token
                                      (mc/swap! pools-component
                                                (fn [state]
                                                  (cond-> state
                                                    (identical? cache (:swapped state))
                                                    (assoc-in [:databases token] [(:engine db) db])))))
                                    (catch Throwable e
                                      (try
                                        (destroy-pool! id pool-spec)
                                        (catch Throwable cleanup-error
                                          (.addSuppressed e cleanup-error)))
                                      (throw e)))
                                  pool-spec))))]
        (if (live-swapped-cache? cache)
          pool-spec
          (do
            (log/debugf "Swapped connection pool for database %d was made as the pools stopped, recreating" id)
            ;; the removal listener closes it
            (.invalidate cache cache-key)
            (recur db details))))

      ;; Existing pool is invalid (password expired, tunnel closed) - invalidate and recreate
      (nil? (get-pool-if-valid existing id true))
      (do
        (log/debugf "Swapped connection pool for database %d is invalid, recreating" id)
        (.invalidate cache cache-key)
        (recur db details))

      ;; Existing pool is valid - use it
      :else
      (do
        (log/debugf "Using existing swapped connection pool for database %d" id)
        existing))))

(defn- canonical-pool-hash-changed?
  "Check if `curr-hash`, the details hash the canonical pool was made from, differs from the expected hash.
  Handles stale DatabaseInstance by re-fetching from app DB.
  `cache-key` is a `[database-id, connection-type]` tuple."
  [cache-key curr-hash expected-hash]
  (let [database-id (first cache-key)]
    (when (and (some? curr-hash) (not= curr-hash expected-hash))
      ;; the hash didn't match, but it's possible that a stale instance of `DatabaseInstance`
      ;; was passed in (ex: from a long-running sync operation); fetch the latest one from
      ;; our app DB, and see if it STILL doesn't match
      (or (not (driver.db/database-exists? database-id))
          (not= curr-hash (-> (driver.u/lib-database database-id)
                              jdbc-spec-hash))))))

(defn- get-canonical-pool
  "Get a canonical pool if it exists and is valid, otherwise return nil.
  `cache-key` is a `[database-id, connection-type]` tuple."
  [cache-key details-hash log-invalidation?]
  ;; the pool and its hash come from one read of the state, so they belong together
  (let [database-id (first cache-key)
        state       (pools-state)
        pool-spec   (get-in state [:pools cache-key] ::not-found)]
    (cond
      (= ::not-found pool-spec)
      nil

      ;; Check if the hash has changed (details were updated in DB)
      (canonical-pool-hash-changed? cache-key (get-in state [:hashes cache-key]) details-hash)
      (do
        (when log-invalidation?
          (log-pool-invalidation! database-id :hash-changed))
        nil)

      ;; Check pool validity (password expiry, tunnel status)
      :else
      (get-pool-if-valid pool-spec database-id log-invalidation?))))

(mu/defn db->pooled-connection-spec
  "Return a JDBC connection spec that includes a c3p0 `ComboPooledDataSource` for the Lib metadata `db` of a Database.
  These connection pools are cached so we don't create multiple ones for the same DB and connection type. The
  connection type follows the current connection context — use [[driver.conn/with-write-connection]] to get a write
  connection pool.

  When [[metabase.driver/with-swapped-connection-details]] is active for a database, the database details are
  modified before creating the connection pool. Swapped pools are stored in a separate Guava cache with TTL-based
  eviction (see [[swapped-pool-ttl-minutes]]), while canonical pools are stored in the pools state."
  [db :- ::lib.schema.metadata/database]
  (driver-api/check-allowed-access! db)
  (let [db           (driver.conn/connection-database db)
        _            (driver.u/check-not-stub db)
        ;; Read once: the pool route, the keys and a new pool all follow these details, so they agree even when the
        ;; worktree's workspace changes meanwhile.
        details      (driver.conn/effective-details db)
        cache-key    (pool-cache-key db)
        ;; Check for workspace detail swaps, and for the workspace login of the worktree this thread works in (for pool
        ;; routing: canonical pools state vs Guava TTL cache). Both are applied inside effective-details, not here.
        has-swap?    (or (driver.w/has-connection-swap? (:id db))
                         (some? (::driver.conn/worktree-id details)))
        ;; Calculate hash from effective details (includes write-connection merge + workspace swap)
        details-hash (jdbc-spec-hash db details)]
    (driver.conn/track-connection-acquisition! details)
    (cond
      (or (:is-audit db)
          (and (audit-app/analytics-dev-mode)
               (get-in db [:details :is-audit-dev])))
      {:datasource (driver-api/data-source)}

      (get-in db [:details :is-audit-dev])
      (throw (ex-info (tru "Cannot open a connection for an analytics-dev database unless analytics dev mode is enabled.")
                      {:database-id (:id db)}))

      ;; Swapped pool: use Guava cache with TTL
      has-swap?
      (get-swapped-pool db details)

      ;; Canonical pool: use the pools state
      :else
      (or
       ;; we have an existing valid pool for this database, so use it
       (get-canonical-pool cache-key details-hash true)
       ;; We don't want to end up with a bunch of simultaneous threads creating pools only to have them destroyed
       ;; the very next instant. This will cause their queries to fail. Thus we should do the usual locking here
       ;; and make sure only one thread will be creating a pool at a given instant.
       (locking pool-lock/monitor
         (or
          ;; check if another thread created the pool while we were waiting to acquire the lock
          (get-canonical-pool cache-key details-hash false)
          ;; create a new pool and add it to our cache, then return it
          (u/prog1 (create-pool! db details)
            (set-canonical-pool! cache-key details-hash <> db)
            ;; the row again, since the Database can have become a stub while the pool was being made
            (when-let [row (driver.db/database-stub-flag (:id db))]
              (when (driver.u/stub? row)
                (invalidate-pool-for-db! (:id db))
                (driver.u/check-not-stub row))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             metabase.driver impls                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn do-with-unpooled-connection-spec
  "Calls `f` with a JDBC spec built from `details` as given, outside the connection pools, and returns what `f`
  returns. The spec is valid only inside `f`: an SSH tunnel closes when `f` returns. Throws when `details` hold a
  connection parameter that Metabase does not allow."
  [driver details f]
  (driver.u/validate-connection-parameters! driver details)
  (let [details (-> details
                    (update :port #(or % (default-ssh-tunnel-target-port driver)))
                    (ssh/resolve-known-hosts driver))]
    (ssh/with-ssh-tunnel [details-with-tunnel details]
      (let [details-with-auth (driver.u/fetch-and-incorporate-auth-provider-details
                               driver
                               details-with-tunnel)
            ;; the auth provider's response is merged into the details, so it can set parameters too
            _                 (driver.u/validate-connection-parameters! driver details-with-auth)
            spec              (connection-details->spec driver details-with-auth)]
        (f spec)))))

(defn do-with-connection-spec-for-testing-connection
  "Impl for [[with-connection-spec-for-testing-connection]]."
  [driver details f]
  (do-with-unpooled-connection-spec driver details f))

(defmacro with-connection-spec-for-testing-connection
  "Execute `body` with an appropriate [[clojure.java.jdbc]] connection spec based on connection `details`. Handles SSH
  tunneling as needed and properly cleans up after itself.

    (with-connection-spec-for-testing-connection [jdbc-spec [:my-driver conn-details]]
      (do-something-with-spec jdbc-spec)"
  {:added "0.45.0", :style/indent 1}
  [[jdbc-spec-binding [driver details]] & body]
  `(do-with-connection-spec-for-testing-connection ~driver ~details (^:once fn* [~jdbc-spec-binding] ~@body)))

(defn can-connect-with-spec?
  "Can we connect to a JDBC database with [[clojure.java.jdbc]] `jdbc-spec` and run a simple query?"
  [jdbc-spec]
  (let [[first-row] (jdbc/query jdbc-spec ["SELECT 1"])
        [result]    (vals first-row)]
    (= result 1)))

(defn can-connect?
  "Default implementation of [[driver/can-connect?]] for SQL JDBC drivers. Checks whether we can perform a simple
  `SELECT 1` query."
  [driver details]
  ;; An `:is-audit-dev` database is a handle onto the app-db (see [[db->pooled-connection-spec]]); it has no real
  ;; connection to test. That is only a valid state while analytics dev mode is on — otherwise reaching here is an
  ;; invariant violation, so throw rather than reporting the database as connectable.
  (if (:is-audit-dev details)
    (if (audit-app/analytics-dev-mode)
      true
      (throw (ex-info (tru "Cannot connect to an analytics-dev database unless analytics dev mode is enabled.")
                      {})))
    (with-connection-spec-for-testing-connection [jdbc-spec [driver details]]
      (can-connect-with-spec? jdbc-spec))))

(defmethod driver/connection-spec :sql-jdbc [_driver db]
  (db->pooled-connection-spec  db))

(def ^:private raw-connection-close-method
  ;; c3p0 exposes the pooled physical Connection only through `rawConnectionOperation`, which names the operation as a
  ;; `java.lang.reflect.Method`. `unwrap` is not an alternative: c3p0 delegates it to the driver, and Hive's throws.
  (.getMethod Connection "close" (make-array Class 0)))

(defn discard-pooled-connection!
  "Destroy the physical Connection behind a c3p0 proxy, so the pool acquires a fresh one rather than handing this one
  to the next query. Use for a Connection left in a state the pool cannot reset, such as after canceling a Statement
  on a driver where that leaves unread protocol state on the wire.

  Only the caller that owns `conn` may call this: the pool has no way to tell the difference between a Connection
  whose borrower is finished with it and one that is still in use.

  A Connection with no pool behind it has no next query to poison, so it is left alone."
  [^Connection conn]
  (when (instance? C3P0ProxyConnection conn)
    (try
      (.rawConnectionOperation ^C3P0ProxyConnection conn
                               raw-connection-close-method
                               C3P0ProxyConnection/RAW_CONNECTION
                               (make-array Object 0))
      (catch Throwable e
        (log/debugf "Closing the raw connection to discard it failed: %s" (ex-message e))))
    ;; Closing the raw Connection is invisible to c3p0: `rawConnectionOperation` reports nothing back to the pool, and
    ;; the check-in reset only reads properties that a driver may answer from memory once closed — Hive's
    ;; `getAutoCommit` is a bare `return true` — so on those drivers the pool would hand the dead Connection to the
    ;; next query. Any *proxied* call routes its exception into c3p0, which then tests the physical Connection and
    ;; destroys it when the test fails. `createStatement` is that call: JDBC requires it to throw on a closed
    ;; Connection.
    (try
      (.close (.createStatement conn))
      (catch Throwable _))))
