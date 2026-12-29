(ns metabase.util.connection
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [toucan2.core :as t2])
  (:import
   (com.mchange.v2.c3p0 PoolBackedDataSource WrapperConnectionPoolDataSource)
   (com.mchange.v2.c3p0.impl NewPooledConnection)
   (java.sql Connection DatabaseMetaData ResultSet ResultSetMetaData Statement)
   (java.util Collections Set WeakHashMap)
   (java.util.concurrent.atomic AtomicInteger)
   (javax.sql DataSource)))

(set! *warn-on-reflection* true)

(defn- seed-c3p0-registry-cache!
  "Puts a new instance of `klass` into the private `C3P0Registry` cache named `cache-field`, keyed by class name."
  [^String cache-field ^Class klass]
  (let [field (doto (.getDeclaredField com.mchange.v2.c3p0.C3P0Registry cache-field)
                (.setAccessible true))]
    (.put ^java.util.Map (.get field com.mchange.v2.c3p0.C3P0Registry)
          (.getName klass) (.newInstance (.getDeclaredConstructor klass (into-array Class [])) (object-array 0)))))

(defn register-c3p0-connection-customizer!
  "Seeds c3p0's customizer cache with an instance of `klass`, since c3p0's `Class/forName` can't see classes defined in
  Clojure's dynamic class loader (https://github.com/swaldman/c3p0/issues/166)."
  [^Class klass]
  (seed-c3p0-registry-cache! "classNamesToConnectionCustomizers" klass))

(defn register-c3p0-connection-tester!
  "Seeds c3p0's connection tester cache with an instance of `klass`, so a pool can name it in its
  `connectionTesterClassName` property. Like [[register-c3p0-connection-customizer!]], this is needed because c3p0's
  `Class/forName` can't see classes defined in Clojure's dynamic class loader."
  [^Class klass]
  (seed-c3p0-registry-cache! "classNamesToConnectionTesters" klass))

;;; ------------------------------------------ waiting for a pool to close ------------------------------------------

;; `connecting` counts the calls to `getConnection` in progress, since a pool can close while it is still connecting.
;; `connections` holds each connection weakly, so one the pool has dropped can be collected.
(deftype ^:private TrackingDataSource [^DataSource data-source ^AtomicInteger connecting ^Set connections]
  DataSource
  (getConnection [_]
    (.incrementAndGet connecting)
    (try
      (u/prog1 (.getConnection data-source)
        (.add connections <>))
      (finally
        (.decrementAndGet connecting))))
  (getConnection [_ user password]
    (.incrementAndGet connecting)
    (try
      (u/prog1 (.getConnection data-source user password)
        (.add connections <>))
      (finally
        (.decrementAndGet connecting)))))

(defn- nested-data-source
  ^DataSource [^PoolBackedDataSource pool]
  (.getNestedDataSource ^WrapperConnectionPoolDataSource (.getConnectionPoolDataSource pool)))

(defn unpooled-data-source
  "The data source that the c3p0 `pool` gets its connections from."
  ^DataSource [pool]
  (let [data-source (nested-data-source pool)]
    (if (instance? TrackingDataSource data-source)
      (.-data_source ^TrackingDataSource data-source)
      data-source)))

(defn track-connections!
  "Make [[await-connections-closed!]] work for the c3p0 `pool`, which must not have been used yet. Returns `pool`."
  [^PoolBackedDataSource pool]
  (.setNestedDataSource ^WrapperConnectionPoolDataSource (.getConnectionPoolDataSource pool)
                        (->TrackingDataSource (unpooled-data-source pool)
                                              (AtomicInteger.)
                                              (Collections/synchronizedSet
                                               (Collections/newSetFromMap (WeakHashMap.)))))
  pool)

(defn- open-connection-count [^TrackingDataSource data-source]
  (let [connections (.-connections data-source)]
    (+ (.get ^AtomicInteger (.-connecting data-source))
       (count (remove #(.isClosed ^Connection %)
                      (locking connections
                        (vec connections)))))))

(defn- closing-connections?
  "Whether any thread is closing a connection of any c3p0 pool."
  []
  ;; The thread that destroys a pool does so, and also a helper thread that was checking a connection in at that time.
  (let [class-name (.getName NewPooledConnection)]
    (boolean (some (fn [^StackTraceElement frame]
                     (and (= "close" (.getMethodName frame))
                          (= class-name (.getClassName frame))))
                   (mapcat seq (vals (Thread/getAllStackTraces)))))))

(def ^:private close-timeout-ms 10000)

(defn await-connections-closed!
  "Wait until every connection of the c3p0 `pool` is closed, once it has been destroyed.
  Destroying a pool returns at once and closes its connections on other threads.
  Throws if some are still open after `timeout-ms`, by default ten seconds, or if [[track-connections!]] was not called
  for `pool`."
  ([pool]
   (await-connections-closed! pool close-timeout-ms))
  ([^PoolBackedDataSource pool timeout-ms]
   (let [data-source (nested-data-source pool)]
     (when-not (instance? TrackingDataSource data-source)
       (throw (ex-info "This pool's connections are not tracked" {:pool (.getDataSourceName pool)})))
     (when-not (u/poll {;; a driver can report a connection closed just before it closes the socket
                        :thunk       #(and (zero? (open-connection-count data-source))
                                           (not (closing-connections?)))
                        :done?       true?
                        :timeout-ms  timeout-ms
                        :interval-ms 5})
       (throw (ex-info (format "Pool %s still had open connections %d ms after it was destroyed"
                               (.getDataSourceName pool) timeout-ms)
                       {:pool (.getDataSourceName pool), :open (open-connection-count data-source)}))))))

(defn- consume-rset [^ResultSet rset cb]
  (into {} (iteration
            (fn [_]
              (when (.next rset)
                (cb rset))))))

(defn app-db-column-types
  "Returns a map of all column names to their respective type names for the given `table-name` in the provided
  application-db."
  [app-db table-name']
  (let [table-name (cond-> (name table-name')
                     (= (:db-type app-db) :h2) u/upper-case-en)]
    (t2/with-connection [^Connection conn]
      (let [md (.getMetaData conn)]
        (with-open [cols (.getColumns md nil nil table-name nil)
                    pks  (.getPrimaryKeys md nil nil table-name)
                    fks  (.getImportedKeys md nil nil table-name)]
          (let [pks (consume-rset pks (fn [^ResultSet pks]
                                        [(.getString pks "COLUMN_NAME") true]))
                fks (consume-rset fks (fn [^ResultSet fks]
                                        [(.getString fks "FKCOLUMN_NAME")
                                         (str (.getString fks "PKTABLE_NAME")
                                              "."
                                              (.getString fks "PKCOLUMN_NAME"))]))]
            (consume-rset cols (fn [^ResultSet cols]
                                 (let [col (.getString cols "COLUMN_NAME")]
                                   [col {:type    (.getString cols "TYPE_NAME")
                                         :notnull (= (.getInt cols "NULLABLE")
                                                     ResultSetMetaData/columnNoNulls)
                                         :pk      (get pks col)
                                         :fk      (get fks col)
                                         :default (.getString cols "COLUMN_DEF")}])))))))))

(defn- group-rset [^ResultSet rset cb]
  (u/group-by first some? second (constantly true) conj #{}
              (iteration (fn [_]
                           (when (.next rset)
                             (or (cb rset) []))))))

(defn app-db-cascading-deletes
  "Returns a map of the downstream relations that will have deletes cascade to them, for the given table."
  [app-db table-names]
  (t2/with-connection [^Connection conn]
    (let [md (.getMetaData conn)]
      (reduce (partial merge-with set/union)
              nil
              (for [table-name' table-names]
                (let [table-name (cond-> (name table-name')
                                   (= (:db-type app-db) :h2) u/upper-case-en)]
                  (with-open [fks (.getImportedKeys md nil nil table-name)]
                    (group-rset fks (fn [^ResultSet fks]
                                      (when (= (.getInt fks "DELETE_RULE") DatabaseMetaData/importedKeyCascade)
                                        [(u/lower-case-en (.getString fks "PKTABLE_NAME"))
                                         {:child-table   (name table-name')
                                          :child-column  (u/lower-case-en (.getString fks "FKCOLUMN_NAME"))
                                          :parent-column (u/lower-case-en (.getString fks "PKCOLUMN_NAME"))}]))))))))))

;;; ------------------------------------------ statement timeouts ------------------------------------------

(defn server-rejects-query-timeout?
  "Whether calling `.setQueryTimeout` on `conn` makes the driver send SQL this server cannot parse.

  MariaDB Connector/J implements the timeout by prefixing the statement with `SET STATEMENT max_statement_time=N FOR`,
  and turns that on for any server reporting version 10.1.2 or newer.
  It never consults the MariaDB flag it already read from the handshake, so MySQL — below 10 until the
  calendar-versioned 26.x releases — now clears the check and gets syntax only MariaDB understands."
  [^Connection conn]
  (boolean
   (try
     (let [md (.getMetaData conn)]
       (and (str/includes? (str (.getDriverName md)) "MariaDB")
            (not (str/includes? (str (.getDatabaseProductVersion md)) "MariaDB"))
            (>= (.getDatabaseMajorVersion md) 10)))
     (catch Throwable e
       (log/debugf "Could not read server version; assuming statement timeouts work: %s" (ex-message e))
       false))))

(defn set-query-timeout!
  "Bound `stmt` to `timeout-seconds` with `.setQueryTimeout`, unless that would send the server unparseable SQL.
  Returns false when the timeout could not be set, leaving it to the caller to bound the statement another way."
  [^Statement stmt timeout-seconds]
  (if (server-rejects-query-timeout? (.getConnection stmt))
    false
    (do
      (.setQueryTimeout stmt (int timeout-seconds))
      true)))
