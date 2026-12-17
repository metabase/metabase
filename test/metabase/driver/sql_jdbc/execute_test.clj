(ns metabase.driver.sql-jdbc.execute-test
  (:require
   [clojure.test :refer :all]
   [malli.error :as me]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.test :as mt]
   [metabase.util.malli.registry :as mr])
  (:import
   (java.sql Connection SQLException)))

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

(deftest ^:parallel default-query-error-evidence-test
  (let [classify (get-method sql-jdbc.execute/impl-error-in-query? :sql-jdbc)]
    (doseq [^String state ["21000" "22012" "23505" "42S22"]]
      (is (true? (classify nil (SQLException. "Query error" state)))))))
