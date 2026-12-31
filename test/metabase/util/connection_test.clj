(ns metabase.util.connection-test
  (:require
   [clojure.test :refer :all]
   [metabase.connection-pool :as connection-pool]
   [metabase.util :as u]
   [metabase.util.connection :as u.connection])
  (:import
   (com.mchange.v2.c3p0 DataSources)
   (java.lang.reflect InvocationHandler InvocationTargetException Method Proxy)
   (java.sql Connection DatabaseMetaData DriverManager Statement)
   (javax.sql DataSource)))

(set! *warn-on-reflection* true)

(defn- fake-metadata
  ^DatabaseMetaData [driver-name product-version major]
  (reify DatabaseMetaData
    (getDriverName [_] driver-name)
    (getDatabaseProductVersion [_] product-version)
    (getDatabaseMajorVersion [_] major)))

(defn- fake-connection
  ^Connection [driver-name product-version major]
  (reify Connection
    (getMetaData [_] (fake-metadata driver-name product-version major))))

(deftest server-rejects-query-timeout?-test
  (testing "MySQL 26+ trips the driver's version-only check and gets MariaDB syntax it cannot parse"
    (is (true? (u.connection/server-rejects-query-timeout?
                (fake-connection "MariaDB Connector/J" "26.7.0" 26)))))
  (testing "a MariaDB server understands the syntax, however high its version"
    (is (false? (u.connection/server-rejects-query-timeout?
                 (fake-connection "MariaDB Connector/J" "10.6.16-MariaDB-1:10.6.16+maria~ubu2004" 10))))
    (is (false? (u.connection/server-rejects-query-timeout?
                 (fake-connection "MariaDB Connector/J" "11.4.2-MariaDB" 11)))))
  (testing "MySQL below 26 stays under the driver's threshold"
    (is (false? (u.connection/server-rejects-query-timeout?
                 (fake-connection "MariaDB Connector/J" "8.0.36" 8))))
    (is (false? (u.connection/server-rejects-query-timeout?
                 (fake-connection "MariaDB Connector/J" "9.7.1" 9)))))
  (testing "only the MariaDB driver builds the timeout out of SQL"
    (is (false? (u.connection/server-rejects-query-timeout?
                 (fake-connection "PostgreSQL JDBC Driver" "16.2" 16)))))
  (testing "an unreadable server version is assumed to be fine"
    (is (false? (u.connection/server-rejects-query-timeout?
                 (reify Connection
                   (getMetaData [_] (throw (ex-info "no metadata" {})))))))))

(defn- recording-statement
  "A `Statement` over `conn` that records the timeouts set on it into `timeouts`."
  ^Statement [^Connection conn timeouts]
  (reify Statement
    (getConnection [_] conn)
    (setQueryTimeout [_ seconds] (swap! timeouts conj seconds))))

(deftest set-query-timeout!-test
  (testing "the timeout is set, and reported as set, when the server can take it"
    (let [timeouts (atom [])
          stmt     (recording-statement (fake-connection "MariaDB Connector/J" "8.0.36" 8) timeouts)]
      (is (true? (u.connection/set-query-timeout! stmt 7)))
      (is (= [7] @timeouts))))
  (testing "on MySQL 26 the call is skipped entirely, so the caller can bound the statement itself"
    (let [timeouts (atom [])
          stmt     (recording-statement (fake-connection "MariaDB Connector/J" "26.7.0" 26) timeouts)]
      (is (false? (u.connection/set-query-timeout! stmt 7)))
      (is (= [] @timeouts)))))

(defn- sleep-through-interrupts [ms]
  (let [timer (u/start-timer)]
    (loop [interrupted? false]
      (let [left (- ms (u/since-ms timer))]
        (cond
          (pos? left)  (recur (or (try
                                    (Thread/sleep (long (Math/ceil left)))
                                    false
                                    (catch InterruptedException _ true))
                                  interrupted?))
          interrupted? (.interrupt (Thread/currentThread)))))))

(defn- slow-to-close!
  "`conn`, taking `close-ms` to close. Like some drivers, it reports that it is closed before it is, and that it is not
  valid. An interrupt does not stop it from closing, since c3p0 interrupts its helper threads when a pool is destroyed.
  `sockets` is an atom of how many such connections are really open."
  ^Connection [^Connection conn close-ms sockets]
  (let [closed? (atom false)]
    (swap! sockets inc)
    (Proxy/newProxyInstance
     (.getClassLoader Connection)
     (into-array Class [Connection])
     (reify InvocationHandler
       (invoke [_ _ method args]
         (case (.getName ^Method method)
           "isClosed" @closed?
           "isValid"  false
           "close"    (when (compare-and-set! closed? false true)
                        (sleep-through-interrupts close-ms)
                        (.close conn)
                        (swap! sockets dec)
                        nil)
           (try
             (.invoke ^Method method conn args)
             (catch InvocationTargetException e
               (throw (.getCause e))))))))))

(defn- slow-data-source! ^DataSource [close-ms sockets]
  (reify DataSource
    (getConnection [_]
      (slow-to-close! (DriverManager/getConnection "jdbc:h2:mem:slow-to-close") close-ms sockets))))

(defn- used-pool!
  "A tracked pool over `data-source` that has had three connections, one of them still checked out."
  [data-source]
  (let [pool (u.connection/track-connections!
              (DataSources/pooledDataSource ^DataSource data-source
                                            (connection-pool/map->properties {"initialPoolSize" 3, "maxPoolSize" 3})))
        [a b _] (vec (repeatedly 3 #(.getConnection ^DataSource pool)))]
    (.close ^Connection a)
    (.close ^Connection b)
    pool))

(deftest await-connections-closed-test
  (testing "the wait ends once every connection has really closed, those checked out included"
    (let [sockets (atom 0)
          pool    (used-pool! (slow-data-source! 100 sockets))]
      (is (= 3 @sockets))
      (DataSources/destroy pool)
      (is (pos? @sockets) "destroying the pool does not wait by itself")
      (u.connection/await-connections-closed! pool 10000)
      (is (= 0 @sockets))))
  (testing "a connection that a helper thread of c3p0 was already closing has really closed too"
    (let [sockets  (atom 0)
          physical (promise)
          ;; the pool may open another one in its place, which must not hide it by closing as slowly
          source   (reify DataSource
                     (getConnection [_]
                       (u/prog1 (.getConnection (slow-data-source! (if (realized? physical) 0 500) sockets))
                         (deliver physical <>))))
          pool     (u.connection/track-connections!
                    (DataSources/pooledDataSource ^DataSource source
                                                  (connection-pool/map->properties {"initialPoolSize"         1
                                                                                    "minPoolSize"             0
                                                                                    "maxPoolSize"             1
                                                                                    "testConnectionOnCheckin" true})))
          conn     (.getConnection ^DataSource pool)]
      ;; it fails the test on its way back to the pool, so the helper thread that tests it closes it
      (.close conn)
      (is (true? (u/poll {:thunk #(.isClosed ^Connection @physical), :done? true?, :timeout-ms 10000, :interval-ms 1})))
      (DataSources/destroy pool)
      (is (pos? @sockets))
      (u.connection/await-connections-closed! pool 10000)
      (is (= 0 @sockets))))
  (testing "a connection that is not closed in time is an error"
    (let [sockets (atom 0)
          pool    (used-pool! (slow-data-source! 500 sockets))]
      (DataSources/destroy pool)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"still had open connections 100 ms after"
                            (u.connection/await-connections-closed! pool 100)))
      ;; leaves no closing thread for another test to wait for
      (u.connection/await-connections-closed! pool 10000)))
  (testing "a pool made from a spec, as the warehouse ones are, can be tracked too"
    (let [{pool :datasource} (connection-pool/connection-pool-spec
                              {:subprotocol "h2", :subname "mem:tracked-spec", :classname "org.h2.Driver"}
                              {"initialPoolSize" 1})
          conn               (.getConnection ^DataSource (u.connection/track-connections! pool))
          physical           (.unwrap conn org.h2.jdbc.JdbcConnection)]
      (DataSources/destroy pool)
      (u.connection/await-connections-closed! pool 10000)
      (is (.isClosed ^Connection physical))))
  (testing "a pool that is not tracked is refused"
    (let [pool (DataSources/pooledDataSource (slow-data-source! 0 (atom 0)))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not tracked"
                            (u.connection/await-connections-closed! pool 0)))
      (DataSources/destroy pool))))
