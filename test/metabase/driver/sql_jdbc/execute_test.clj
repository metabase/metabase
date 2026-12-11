(ns ^:mb/driver-tests metabase.driver.sql-jdbc.execute-test
  (:require
   [clojure.core.async :as a]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [malli.error :as me]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.h2 :as h2]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr])
  (:import
   (java.sql Connection DatabaseMetaData ResultSet SQLException SQLNonTransientConnectionException SQLRecoverableException
             SQLTimeoutException SQLTransientConnectionException Statement)
   (javax.sql DataSource)
   (org.sqlite SQLiteErrorCode SQLiteException)))

(deftest ^:parallel ConnectionOptions-test
  (are [options error] (= error
                          (me/humanize (mr/explain sql-jdbc.execute/ConnectionOptions options)))
    nil                              nil
    {}                               nil
    {:stream? true}                  nil
    {:session-timezone nil}          nil
    {:session-timezone "US/Pacific"} nil
    {:session-timezone "X"}          {:session-timezone ["invalid timezone ID: \"X\"" "timezone offset string literal"]}))

(set! *warn-on-reflection* true)

(deftest connection-reuse-test
  (testing "resilient context reuses reconnected connections"
    (mt/test-drivers (descendants driver/hierarchy :sql-jdbc)
      (let [test-db-id (mt/id)  ;; Get the test database ID
            connection-count (volatile! 0)
            orig-do-with-resolved-connection-data-source (mt/original-fn #'sql-jdbc.execute/do-with-resolved-connection-data-source)]
        (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                    (fn [driver db opts]
                                      ;; Only count connections for our test database because on startup the audit-db will be
                                      ;; synced, which causes this to fail intermittently because it creates connections (to db
                                      ;; 13371337)
                                      (if (= db test-db-id)
                                        (reify javax.sql.DataSource
                                          (getConnection [_]
                                            (vswap! connection-count inc)
                                            (.getConnection ^DataSource (orig-do-with-resolved-connection-data-source driver db opts))))
                                        ;; For other databases (like audit DB), just pass through
                                        (orig-do-with-resolved-connection-data-source driver db opts)))]
          (let [closed-conn (doto (.getConnection ^DataSource
                                   (orig-do-with-resolved-connection-data-source driver/*driver* test-db-id {}))
                              (.close))]
            (driver/do-with-resilient-connection
             driver/*driver* test-db-id
             (fn [driver _]
               ;; reinit, as we it has been used for setup
               (vreset! connection-count 0)
               (sql-jdbc.execute/try-ensure-open-conn! driver closed-conn)
               (sql-jdbc.execute/try-ensure-open-conn! driver closed-conn)
               (sql-jdbc.execute/try-ensure-open-conn! driver closed-conn)
               (is (= 1 @connection-count))
               (.close (sql-jdbc.execute/try-ensure-open-conn! driver closed-conn))
               (sql-jdbc.execute/try-ensure-open-conn! driver closed-conn)
               (is (= 2 @connection-count))))))))))

(deftest resilient-reconnect-preserves-connection-type-test
  (testing "resilient reconnection preserves *connection-type* binding"
    (mt/test-drivers (descendants driver/hierarchy :sql-jdbc)
      (let [test-db-id               (mt/id)
            captured-connection-type (volatile! nil)
            orig-fn                  (mt/original-fn #'sql-jdbc.execute/do-with-resolved-connection-data-source)]
        (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                    (fn [driver db opts]
                                      (when (and (= db test-db-id) (:keep-open? opts))
                                        (vreset! captured-connection-type @#'driver.conn/*connection-type*))
                                      (orig-fn driver db opts))]
          (let [closed-conn (doto (.getConnection ^DataSource
                                   (orig-fn driver/*driver* test-db-id {}))
                              (.close))]
            (driver.conn/with-write-connection
              (driver/do-with-resilient-connection
               driver/*driver*
               test-db-id
               (fn [driver _]
                 (sql-jdbc.execute/try-ensure-open-conn! driver closed-conn)
                 (is (= :write-data @captured-connection-type)
                     "Reconnection should preserve write-data connection type"))))))))))

(deftest try-ensure-open-conn-sets-non-recursive-options-test
  (testing "try-ensure-open-conn! sets connection options as non-recursive"
    ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
    #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
    (mt/test-drivers (disj (descendants driver/hierarchy :sql-jdbc)
                           ;; too tricky to stub the connection
                           :presto-jdbc :databricks :starburst :clickhouse)
      (let [test-db-id              (mt/id)
            connection-option-calls (volatile! [])
            is-default-options
            (identical? (get-method sql-jdbc.execute/do-with-connection-with-options :sql-jdbc)
                        (get-method sql-jdbc.execute/do-with-connection-with-options driver/*driver*))

            orig-do-with-resolved-connection-data-source (mt/original-fn #'sql-jdbc.execute/do-with-resolved-connection-data-source)
            closed-conn (proxy [Connection] []
                          (isClosed [] true)
                          (close [] nil))

            new-conn (proxy [Connection] []
                       (isClosed [] false)
                       (close [] nil)
                       (isWrapperFor [_iface] false)
                       (isReadOnly [] true)
                       (getMetaData []
                         (reify DatabaseMetaData
                           (supportsTransactionIsolationLevel [_ _] false)))
                       (createStatement []
                         (reify java.sql.Statement
                           (execute [_ _] true)
                           (close [_] nil)))
                       (setReadOnly [read-only]
                         (vswap! connection-option-calls conj [:setReadOnly read-only]))
                       (setAutoCommit [auto-commit]
                         (vswap! connection-option-calls conj [:setAutoCommit auto-commit]))
                       (setTransactionIsolation [level]
                         (vswap! connection-option-calls conj [:setTransactionIsolation level]))
                       (setHoldability [holdability]
                         (vswap! connection-option-calls conj [:setHoldability holdability]))
                       (setNetworkTimeout [executor timeout-ms]
                         (vswap! connection-option-calls conj [:setNetworkTimeout timeout-ms])))]
        (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                    (fn [driver db options]
                                      (if (:keep-open? options)
                                        (reify javax.sql.DataSource
                                          (getConnection [_] new-conn))
                                        (orig-do-with-resolved-connection-data-source driver db options)))
                                    sql-jdbc.execute/recursive-connection?
                                    (let [original-recursive-fn (mt/original-fn #'sql-jdbc.execute/recursive-connection?)]
                                      (fn []
                                        (let [ret (original-recursive-fn)]
                                          (vswap! connection-option-calls conj [:recursive-connection-check ret])
                                          ret)))]
          (driver/do-with-resilient-connection
           driver/*driver* test-db-id
           (fn [driver _db]
             (let [result (sql-jdbc.execute/try-ensure-open-conn! driver closed-conn)]
               ;; Should return the new connection
               (is (identical? new-conn result))
               (is (some #(= % [:recursive-connection-check false]) @connection-option-calls))
               ;; Should have set connection options (since it's non-recursive)
               (when is-default-options
                 (let [calls @connection-option-calls]
                   (is (some #(= [:setReadOnly true] %) calls))
                   (is (some #(= [:setAutoCommit true] %) calls))
                   (is (some #(= (first %) :setHoldability) calls))
                   (is (some #(= (first %) :setNetworkTimeout) calls))))))))))))

(deftest is-conn-open-test
  (testing "is-conn-open with valid check"
    (testing "returns true when connection is open and valid"
      (let [conn (reify Connection
                   (isClosed [_] false)
                   (isValid [_ _] true))]
        (is (true? (sql-jdbc.execute/is-conn-open? conn :check-valid? true)))))
    (testing "returns false when connection is closed"
      (let [conn (reify Connection
                   (isClosed [_] true)
                   (isValid [_ _] true))]
        (is (false? (sql-jdbc.execute/is-conn-open? conn :check-valid? true)))))
    (testing "closes connection and returns false when connection is open but not valid"
      (let [close-called? (atom false)
            conn (reify Connection
                   (isClosed [_] @close-called?)
                   (isValid [_ _] false)
                   (close [_] (reset! close-called? true)))]
        (is (false? (sql-jdbc.execute/is-conn-open? conn :check-valid? true)))
        (is (true? @close-called?) "Connection should be closed when invalid")
        (is (true? (.isClosed conn)))))))

(deftest statement-is-closed-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
    (testing "can check isClosed on statement"
      (when (driver/database-supports? driver/*driver* :jdbc/statements nil)
        (sql-jdbc.execute/do-with-connection-with-options
         driver/*driver* (mt/id) nil
         (fn [^Connection conn]
           (let [stmt (sql-jdbc.execute/statement driver/*driver* conn)]
             (is (false? (.isClosed stmt)))
             (.close stmt)
             (is (true? (.isClosed stmt))))))))
    (testing "can check isClosed on prepared statement"
      (sql-jdbc.execute/do-with-connection-with-options
       driver/*driver* (mt/id) nil
       (fn [^Connection conn]
         (let [prepared-stmt (sql-jdbc.execute/prepared-statement driver/*driver* conn "select 1" [])]
           (is (false? (.isClosed prepared-stmt)))
           (.close prepared-stmt)
           (is (true? (.isClosed prepared-stmt)))))))))

(deftest write-op-metric-test
  (testing "write-op counter tracks default connection acquisitions"
    (mt/with-prometheus-system! [_ system]
      (mt/test-drivers (descendants driver/hierarchy :sql-jdbc)
        (sql-jdbc.execute/do-with-connection-with-options
         driver/*driver* (mt/id) nil
         (fn [_conn] nil))
        (is (pos? (mt/metric-value system :metabase-db-connection/write-op
                                   {:connection-type "default"}))))))
  (when config/ee-available?
    (testing "write-op counter tracks write-data connection acquisitions"
      (mt/with-premium-features #{:writable-connection}
        (mt/with-prometheus-system! [_ system]
          (mt/test-drivers (descendants driver/hierarchy :sql-jdbc)
            (let [db (mt/db)]
              (mt/with-temp-vals-in-db :model/Database (:id db) {:write_data_details (:details db)}
                (driver.conn/with-write-connection
                  (sql-jdbc.execute/do-with-connection-with-options
                   driver/*driver* (mt/id) nil
                   (fn [_conn] nil)))
                (is (pos? (mt/metric-value system :metabase-db-connection/write-op
                                           {:connection-type "write-data"})))))))))))

(deftest bad-connection-details-throw-client-error-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
    ;; needs a real Database row: the query goes through the HTTP API, not a metadata provider
    #_{:clj-kondo/ignore [:discouraged-var]}
    (mt/with-temp [:model/Database tmp-db {:details (tx/bad-connection-details driver/*driver*)
                                           :engine  driver/*driver*}]
      ;; It's not straightforward to trigger a `.getConnection` error for some drivers (e.g. sqlite)
      ;; so just mock the exception. Also need to mock this h2 method so that the query doesn't fail
      ;; before it gets to `do-with-resolved-connection-data-source`.
      (mt/with-dynamic-fn-redefs [h2/check-read-only-statements (fn [_query] nil)
                                  sql-jdbc.execute/do-with-resolved-connection-data-source
                                  (fn [_driver _db-or-id-or-spec _options]
                                    (reify javax.sql.DataSource
                                      (getConnection [_]
                                        (throw (java.sql.SQLException. "connection error")))))]
        (let [query    {:database (:id tmp-db)
                        :type     :native
                        :native   {:query "SELECT 1"}}
              response (mt/user-http-request :crowberto :post 400 "dataset" query)]
          (is (= "unable-to-acquire-connection" (:error_type response))))))))

(deftest connection-pool-checkout-timeout-returns-503-test
  (testing "A c3p0 checkout timeout (saturated pool) surfaces to the frontend as a retriable HTTP 503"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      ;; needs a real Database row: the query goes through the HTTP API, not a metadata provider
      #_{:clj-kondo/ignore [:discouraged-var]}
      (mt/with-temp [:model/Database tmp-db {:details (tx/bad-connection-details driver/*driver*)
                                             :engine  driver/*driver*}]
        (mt/with-dynamic-fn-redefs [h2/check-read-only-statements (fn [_query] nil)
                                    sql-jdbc.execute/do-with-resolved-connection-data-source
                                    (fn [_driver _db-or-id-or-spec _options]
                                      (reify javax.sql.DataSource
                                        (getConnection [_]
                                          (throw (java.sql.SQLException.
                                                  "An attempt by a client to checkout a Connection has timed out."
                                                  (com.mchange.v2.resourcepool.TimeoutException. "timed out"))))))]
          (let [query    {:database (:id tmp-db)
                          :type     :native
                          :native   {:query "SELECT 1"}}
                response (mt/user-http-request :crowberto :post 503 "dataset" query)]
            (is (= "connection-pool-checkout-timeout" (:error_type response)))))))))

(deftest checkout-queue-full?-test
  (let [full? #'sql-jdbc.execute/checkout-queue-full?]
    (testing "a limit of 0 (the default) disables the check even when many queries are waiting"
      (mt/with-temporary-setting-values [jdbc-data-warehouse-connection-pool-max-pending-checkouts 0]
        (is (false? (full? (reify com.mchange.v2.c3p0.PooledDataSource
                             (getNumThreadsAwaitingCheckoutDefaultUser [_] 100)))))))
    (testing "non-pooled data sources are never considered full"
      (mt/with-temporary-setting-values [jdbc-data-warehouse-connection-pool-max-pending-checkouts 1]
        (is (false? (full? (reify javax.sql.DataSource
                             (getConnection [_] nil)))))))
    (testing "full only once the waiting count reaches the limit"
      (mt/with-temporary-setting-values [jdbc-data-warehouse-connection-pool-max-pending-checkouts 3]
        (is (false? (full? (reify com.mchange.v2.c3p0.PooledDataSource
                             (getNumThreadsAwaitingCheckoutDefaultUser [_] 2)))))
        (is (true? (full? (reify com.mchange.v2.c3p0.PooledDataSource
                            (getNumThreadsAwaitingCheckoutDefaultUser [_] 3)))))))))

(deftest failed-checkout-destroys-empty-pool-test
  (testing "When a checkout fails, do-with-resolved-connection destroys the pool only if the pool has no Connections"
    (doseq [[num-connections destroyed?] [[0 true] [1 false]]]
      (let [db-id       Integer/MAX_VALUE
            cache-key   [db-id :default]
            data-source (reify com.mchange.v2.c3p0.PooledDataSource
                          (getConnection [_]
                            (throw (java.sql.SQLException. "password authentication failed")))
                          (getNumConnectionsDefaultUser [_] num-connections)
                          (getIdentityToken [_] "fake-pool"))
            pool-spec   {:datasource data-source}
            destroyed   (atom [])]
        (#'sql-jdbc.conn/swap-pools-state! assoc-in [:pools cache-key] pool-spec)
        (try
          (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                      (fn [_driver _db-or-id-or-spec _options] data-source)
                                      sql-jdbc.conn/destroy-pool!
                                      (fn [id spec] (swap! destroyed conj [id spec]))]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Unable to connect to the database"
                 (sql-jdbc.execute/do-with-resolved-connection :h2 db-id {} (fn [_conn] nil))))
            (is (= (if destroyed? [[db-id pool-spec]] [])
                   @destroyed))
            (is (= (not destroyed?)
                   (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) cache-key))))
          (finally
            (#'sql-jdbc.conn/swap-pools-state! update :pools dissoc cache-key)))))))

(deftest failed-checkout-destroys-empty-swapped-pool-test
  (testing "When a checkout fails, do-with-resolved-connection also destroys an empty swapped pool (#84206)"
    (doseq [[num-connections destroyed?] [[0 true] [1 false]]]
      (let [db-id       Integer/MAX_VALUE
            cache-key   [db-id 12345]
            data-source (reify com.mchange.v2.c3p0.PooledDataSource
                          (getConnection [_]
                            (throw (java.sql.SQLException. "password authentication failed")))
                          (getNumConnectionsDefaultUser [_] num-connections))
            pool-spec   {:datasource data-source}
            destroyed   (atom [])
            cache       ^com.google.common.cache.Cache (#'sql-jdbc.conn/swapped-connection-pools)]
        (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                    (fn [_driver _db-or-id-or-spec _options] data-source)
                                    sql-jdbc.conn/destroy-pool!
                                    (fn [id spec] (swap! destroyed conj [id spec]))]
          (.put cache cache-key pool-spec)
          (try
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Unable to connect to the database"
                 (sql-jdbc.execute/do-with-resolved-connection :h2 db-id {} (fn [_conn] nil))))
            (is (= (if destroyed? [[db-id pool-spec]] [])
                   @destroyed))
            (is (= (not destroyed?)
                   (some? (.getIfPresent cache cache-key))))
            (finally
              (.invalidate cache cache-key))))))))

(deftest failed-checkout-keeps-newer-swapped-pool-test
  (testing "A failed checkout does not remove a newer swapped pool that another thread put under the same key"
    (let [db-id       Integer/MAX_VALUE
          cache-key   [db-id 12345]
          data-source (reify com.mchange.v2.c3p0.PooledDataSource
                        (getConnection [_]
                          (throw (java.sql.SQLException. "password authentication failed")))
                        (getNumConnectionsDefaultUser [_] 0))
          newer-spec  {:datasource (reify com.mchange.v2.c3p0.PooledDataSource)}
          cache       ^com.google.common.cache.Cache (#'sql-jdbc.conn/swapped-connection-pools)
          ;; simulate the race: another thread replaces the cache entry after `invalidate-empty-pool!` read it
          ;; but before it removes it. The first `:datasource` lookup runs in that window. Only the first lookup
          ;; replaces the entry: a second `put` of the newer pool would evict that pool itself.
          replaced?   (atom false)
          old-spec    (reify clojure.lang.ILookup
                        (valAt [this k] (.valAt this k nil))
                        (valAt [_ k not-found]
                          (if (= k :datasource)
                            (do (when (compare-and-set! replaced? false true)
                                  (.put cache cache-key newer-spec))
                                data-source)
                            not-found)))
          destroyed   (atom [])]
      (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                  (fn [_driver _db-or-id-or-spec _options] data-source)
                                  sql-jdbc.conn/destroy-pool!
                                  (fn [id spec] (swap! destroyed conj [id spec]))]
        (.put cache cache-key old-spec)
        (try
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Unable to connect to the database"
               (sql-jdbc.execute/do-with-resolved-connection :h2 db-id {} (fn [_conn] nil))))
          (is (identical? newer-spec (.getIfPresent cache cache-key)))
          (is (not-any? (fn [[_ spec]] (identical? spec newer-spec)) @destroyed))
          (finally
            (.invalidate cache cache-key)))))))

(deftest connection-pool-full-checkout-queue-returns-503-test
  (testing "When the checkout queue is full, additional queries fail fast with a retriable HTTP 503"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      ;; needs a real Database row: the query goes through the HTTP API, not a metadata provider
      #_{:clj-kondo/ignore [:discouraged-var]}
      (mt/with-temp [:model/Database tmp-db {:details (tx/bad-connection-details driver/*driver*)
                                             :engine  driver/*driver*}]
        (mt/with-temporary-setting-values [jdbc-data-warehouse-connection-pool-max-pending-checkouts 1]
          (mt/with-dynamic-fn-redefs [h2/check-read-only-statements (fn [_query] nil)
                                      sql-jdbc.execute/do-with-resolved-connection-data-source
                                      (fn [_driver _db-or-id-or-spec _options]
                                        ;; a pool that already has more queries waiting than the configured max
                                        (reify com.mchange.v2.c3p0.PooledDataSource
                                          (getNumThreadsAwaitingCheckoutDefaultUser [_] 5)))]
            (let [query    {:database (:id tmp-db)
                            :type     :native
                            :native   {:query "SELECT 1"}}
                  response (mt/user-http-request :crowberto :post 503 "dataset" query)]
              (is (= "connection-pool-checkout-queue-full" (:error_type response))))))))))

(defn- venues-rows
  "Run an unaggregated venues query limited to `n` rows."
  [n]
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/limit n)
        qp/process-query
        mt/rows)))

(deftest cancel-statement-only-when-rows-remain-test
  (testing "the statement is canceled only when reduction stopped before the ResultSet ran out of rows"
    (mt/test-drivers (mt/normal-driver-select
                      {:+parent :sql-jdbc
                       :-fns    [#'sql-jdbc.execute/drivers-exempt-from-cancelation]})
      ;; take the dataset creation and sync queries before anything is counted
      (venues-rows 1)
      (let [cancels (atom 0)]
        ;; the stub reports that no cancelation was issued, so nothing downstream acts on one
        (mt/with-dynamic-fn-redefs [sql-jdbc.execute/cancel-statement! (fn [_driver _stmt]
                                                                         (swap! cancels inc)
                                                                         false)]
          (testing "rows ran out, so there is nothing left to cancel"
            (reset! cancels 0)
            (is (= 100 (count (venues-rows 1000))))
            (is (zero? @cancels)))
          (testing "reduction stopped at the row limit while the statement was still producing (#39018)"
            (reset! cancels 0)
            (is (= 4 (count (venues-rows 4))))
            (is (pos? @cancels))))))))

(defn- venues-sql
  "The SQL and params of an unaggregated venues query, for [[sql-jdbc.execute/reducible-query]]."
  []
  (let [mp                     (mt/metadata-provider)
        {:keys [query params]} (qp.compile/compile (lib/query mp (lib.metadata/table mp (mt/id :venues))))]
    (into [query] params)))

(defn- counting-cancel-stub
  "A stand-in for [[sql-jdbc.execute/cancel-statement!]] that issues no cancelation, counts its calls in `cancels`, and
  records in `open-at-cancel` whether each Statement was still open, since canceling a closed Statement does nothing."
  [cancels open-at-cancel]
  (fn [_driver ^Statement stmt]
    (swap! cancels inc)
    (swap! open-at-cancel conj (not (.isClosed stmt)))
    false))

(deftest reducible-query-cancels-statement-when-rows-remain-test
  (testing "reducible-query cancels the open statement only when reduction stopped before the ResultSet ran out of rows"
    (mt/test-drivers (mt/normal-driver-select
                      {:+parent :sql-jdbc
                       :-fns    [#'sql-jdbc.execute/drivers-exempt-from-cancelation]})
      (let [database       (lib.metadata/database (mt/metadata-provider))
            rows           (sql-jdbc.execute/reducible-query database (venues-sql))
            cancels        (atom 0)
            open-at-cancel (atom [])]
        (mt/with-dynamic-fn-redefs [sql-jdbc.execute/cancel-statement! (counting-cancel-stub cancels open-at-cancel)]
          (testing "rows ran out, so there is nothing left to cancel"
            (reset! cancels 0)
            (is (= 100 (count (into [] rows))))
            (is (zero? @cancels)))
          (testing "reduction stopped with `reduced`"
            (reset! cancels 0)
            (reset! open-at-cancel [])
            (is (= 4 (count (into [] (take 4) rows))))
            (is (= 1 @cancels))
            (is (= [true] @open-at-cancel)))
          (testing "reduction stopped with an exception"
            (reset! cancels 0)
            (reset! open-at-cancel [])
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stop here"
                                  (reduce (fn [_ _] (throw (ex-info "stop here" {}))) nil rows)))
            (is (= 1 @cancels))
            (is (= [true] @open-at-cancel))))))))

(deftest reducible-query-pool-reads-every-row-after-cancel-test
  (testing "after cancelations, the pool's Connections still read every row"
    (mt/test-drivers (mt/normal-driver-select
                      {:+parent :sql-jdbc
                       :-fns    [#'sql-jdbc.execute/drivers-exempt-from-cancelation]})
      ;; a fetch size below the row count leaves rows on the server when the reduction stops, so drivers that only
      ;; cancel a statement with rows outstanding really cancel it. The setting applies only to drivers that use the
      ;; default `statement` and `prepared-statement` methods, not to SQL Server, Oracle, Presto, Starburst, Spark SQL
      ;; or SQLite. On H2 and Postgres the cancel does nothing once the query has returned its ResultSet. A full read
      ;; follows each early stop, so it is likely to get the Connection that was just canceled back from the pool
      (let [database (lib.metadata/database (mt/metadata-provider))
            rows     (sql-jdbc.execute/reducible-query database (venues-sql))
            cancels  (atom 0)
            cancel!  (mt/original-fn #'sql-jdbc.execute/cancel-statement!)]
        (mt/with-temporary-setting-values [sql-jdbc-fetch-size 10]
          (mt/with-dynamic-fn-redefs [sql-jdbc.execute/cancel-statement! (fn [driver stmt]
                                                                           (swap! cancels inc)
                                                                           (cancel! driver stmt))]
            (dotimes [_ 5]
              (testing "stopped with `reduced`"
                (is (= 4 (count (into [] (take 4) rows))))
                (is (= 100 (count (into [] rows)))))
              (testing "stopped with an exception, which the cancel and the closes that follow it do not replace"
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stop here"
                                      (reduce (fn [_ _] (throw (ex-info "stop here" {}))) nil rows)))
                (is (= 100 (count (into [] rows))))))
            (is (= 10 @cancels))))))))

(deftest reducible-query-discards-connection-poisoned-by-cancel-test
  (testing "a Connection that a cancelation poisons is discarded after its Statement closes, as for a QP query"
    (mt/test-driver :h2
      (let [database          (lib.metadata/database (mt/metadata-provider))
            canceled-stmt     (atom nil)
            closed-at-discard (atom [])]
        ;; `with-redefs`, since a multimethod can't be proxied by `with-dynamic-fn-redefs`
        (with-redefs [sql-jdbc.execute/cancelation-poisons-connection? (constantly true)]
          (mt/with-dynamic-fn-redefs [sql-jdbc.execute/cancel-statement!       (fn [_driver stmt]
                                                                                 (reset! canceled-stmt stmt)
                                                                                 true)
                                      sql-jdbc.conn/discard-pooled-connection! (fn [_conn]
                                                                                 (swap! closed-at-discard conj
                                                                                        (.isClosed ^Statement @canceled-stmt)))]
            (testing "stopped with `reduced`"
              (is (= 4 (count (into [] (take 4) (sql-jdbc.execute/reducible-query database (venues-sql))))))
              (is (= [true] @closed-at-discard)))
            (testing "stopped with an exception"
              (reset! closed-at-discard [])
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stop here"
                                    (reduce (fn [_ _] (throw (ex-info "stop here" {})))
                                            nil
                                            (sql-jdbc.execute/reducible-query database (venues-sql)))))
              (is (= [true] @closed-at-discard)))
            (testing "rows ran out"
              (reset! closed-at-discard [])
              (is (= 100 (count (into [] (sql-jdbc.execute/reducible-query database (venues-sql))))))
              (is (empty? @closed-at-discard)))))))))

(deftest reducible-query-never-cancels-caller-connection-test
  (testing "reducible-query never cancels on a Connection that the caller owns, whether or not canceling poisons it"
    (mt/test-driver :h2
      (doseq [poisons? [true false]]
        (testing (str "cancelation-poisons-connection? " poisons?)
          (let [cancels (atom 0)]
            (sql-jdbc.execute/do-with-connection-with-options
             :h2 (mt/id) nil
             (fn [^Connection conn]
               ;; `with-redefs`, since a multimethod can't be proxied by `with-dynamic-fn-redefs`
               (with-redefs [sql-jdbc.execute/cancelation-poisons-connection? (constantly poisons?)]
                 (mt/with-dynamic-fn-redefs [sql-jdbc.execute/cancel-statement! (counting-cancel-stub cancels (atom []))]
                   (is (= 4 (count (into [] (take 4) (sql-jdbc.execute/reducible-query {:engine :h2 :connection conn}
                                                                                       (venues-sql))))))
                   (is (zero? @cancels))))))))))))

(deftest error-while-reading-rows-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
    (let [mp         (mt/metadata-provider)
          query      (qp/userland-query (lib/query mp (lib.metadata/table mp (mt/id :venues))))
          error-type (fn [e]
                       (mt/with-dynamic-fn-redefs [sql-jdbc.execute/row-thunk (fn [& _] #(throw e))]
                         (:error_type (qp/process-query query))))]
      (testing "A database error raised while rows are read is an invalid query, whatever its exception class"
        (doseq [e [(SQLException. "More than one row" "21000")
                   (SQLException. "Unique constraint violation" "23505")
                   (SQLNonTransientConnectionException. "Unknown column 'a' in 'field list'" "42S22")]]
          (testing (ex-message e)
            (is (= :invalid-query (error-type e))))))
      (testing "A connection failure while closing the result set is a QP error"
        (let [execute-statement (mt/original-fn #'sql-jdbc.execute/execute-statement-or-prepared-statement!)
              failure           (SQLNonTransientConnectionException. "Connection is broken" "08000")]
          (mt/with-dynamic-fn-redefs [sql-jdbc.execute/row-thunk (fn [& _] #(throw failure))
                                      sql-jdbc.execute/execute-statement-or-prepared-statement!
                                      (fn [& args]
                                        (let [^ResultSet rs (apply execute-statement args)]
                                          (reify ResultSet
                                            (getMetaData [_] (.getMetaData rs))
                                            (close [_]
                                              (.close rs)
                                              (throw failure)))))]
            (is (= :qp (:error_type (qp/process-query query)))))))
      (testing "A failed connection, a canceled or timed-out statement or a transient failure is a QP error"
        (doseq [e [(SQLException. "Unknown row-read failure")
                   (SQLTransientConnectionException. "Unknown connection failure")
                   (SQLTransientConnectionException. "Lock wait timeout exceeded" "HY000" 1205)
                   (SQLException. "Out of memory" "HY001" 1037)
                   (SQLException. "Query was canceled" nil 3)
                   (SQLException. "Out of memory" "53200")
                   (SQLException. "Lock not available" "55P03")
                   (SQLException. "I/O error" "58030")
                   (SQLException. "Idle transaction timeout" "25P03")
                   (SQLException. "Internal error" "XX000")
                   (SQLException. "Cached plan must not change result type" "0A000")
                   (SQLException. "Object closed" "90007")
                   (SQLiteException. "Database busy" SQLiteErrorCode/SQLITE_BUSY)
                   (SQLiteException. "I/O error" SQLiteErrorCode/SQLITE_IOERR)
                   (SQLiteException. "Disk full" SQLiteErrorCode/SQLITE_FULL)
                   (SQLException. "An I/O error occurred while sending to the backend" "08006")
                   (SQLNonTransientConnectionException. "Connection is broken" "90067")
                   (SQLRecoverableException. "Communications link failure")
                   (SQLTimeoutException. "Statement was canceled")
                   (SQLException. "Deadlock detected" "40P01")
                   (SQLException. "Terminating connection due to administrator command" "57P01")]]
          (testing (ex-message e)
            (is (= :qp (error-type e)))))
        (testing "when the query processor canceled the statement, whatever the driver reports"
          (mt/with-dynamic-fn-redefs [sql-jdbc.execute/wire-up-canceled-chan-to-cancel-Statement! (constantly nil)
                                      sql-jdbc.execute/row-thunk
                                      (fn [& _]
                                        #(do (a/offer! qp.pipeline/*canceled-chan* ::canceled)
                                             (throw (SQLException. "Query was canceled" "22012"))))]
            (is (= :qp (:error_type (qp/process-query query))))))
        (with-redefs [driver/query-canceled? (constantly true)]
          (is (= :qp (error-type (SQLException. "Query execution was interrupted" "22012")))))))))

(deftest ^:parallel default-query-error-evidence-test
  (let [classify (get-method sql-jdbc.execute/impl-error-in-query? :sql-jdbc)]
    (doseq [^String state ["21000" "22012" "23505" "42S22"]]
      (is (true? (classify nil (SQLException. "Query error" state)))))))

(deftest ^:parallel failed-query-error-keeps-sql-as-written-test
  (mt/test-driver :h2
    (testing "A failed query's error carries its SQL unformatted, as formatting takes time that grows faster than the SQL (#80261)"
      (let [mp     (mt/metadata-provider)
            sql    (str "SELECT 1 AS x FROM no_such_table WHERE x IN (" (str/join ", " (range 40000)) ")")
            sql-of (fn [thunk]
                     (try
                       (thunk)
                       nil
                       (catch Exception e
                         (some (comp :sql ex-data) (u/full-exception-chain e)))))]
        (testing "when running the query fails"
          (is (=? [#"-- Metabase.*" sql]
                  (sql-of #(qp/process-query (lib/native-query mp sql))))))
        (testing "when preparing the statement fails"
          (is (= [sql]
                 (sql-of #(into [] (sql-jdbc.execute/reducible-query (lib.metadata/database mp) [sql 1]))))))
        (testing "when running a query outside the query processor fails"
          (is (= [sql]
                 (sql-of #(into [] (sql-jdbc.execute/reducible-query (lib.metadata/database mp) [sql]))))))))))

(deftest notification-queries-stream-results-test
  (mt/test-driver :h2
    (testing "alert and dashboard subscription queries open their connection with the options of a download (#74447)"
      (let [mp      (mt/metadata-provider)
            options (atom [])
            orig    sql-jdbc.execute/do-with-connection-with-options]
        (with-redefs [sql-jdbc.execute/do-with-connection-with-options (fn [driver db opts f]
                                                                         (swap! options conj opts)
                                                                         (orig driver db opts f))]
          (doseq [context [:pulse :dashboard-subscription]]
            (testing context
              (reset! options [])
              (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                  (lib/limit 1)
                  (assoc :info {:context context})
                  qp/process-query)
              (is (=? [{:download? true, :stream? true}]
                      @options)))))))))
