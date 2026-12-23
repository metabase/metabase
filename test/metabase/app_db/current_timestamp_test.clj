(ns metabase.app-db.current-timestamp-test
  "Funny SQL's database-clock functions run on the app DB under test."
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.db :as mdb.db]
   [metabase.test :as mt]
   [metabase.util.connection :as u.connection]
   [toucan2.core :as t2]
   [toucan2.jdbc.options :as jdbc.options])
  (:import
   (java.time.temporal ChronoField ChronoUnit Temporal TemporalAccessor)))

(set! *warn-on-reflection* true)

(deftest current-timestamp-keeps-sub-second-precision-test
  (testing "neither clock is truncated to whole seconds, which a bare `current_timestamp` is on MySQL and MariaDB"
    ;; One sample lands on a whole second once in a million; five in a row with gaps between them never will.
    (let [samples (repeatedly 5 #(do (Thread/sleep 3)
                                     (t2/query-one {:select [[[:current-timestamp 6] :now]
                                                             [[:current-timestamp-plus-ms 0] :plus_zero]]})))
          nanos   (fn [k] (map #(.get ^TemporalAccessor (get % k) ChronoField/NANO_OF_SECOND) samples))]
      (is (some pos? (nanos :now)))
      (is (some pos? (nanos :plus_zero))))))

(deftest current-timestamp-plus-ms-runs-on-the-app-db-test
  (testing "both timestamps read one statement's clock, so they differ by exactly the offset"
    ;; Offset both, so they come back as one type: on MariaDB `current_timestamp` reads as an OffsetDateTime and
    ;; `timestampadd` as a LocalDateTime.
    (let [{:keys [now later]} (t2/query-one {:select [[[:current-timestamp-plus-ms 0] :now]
                                                      [[:current-timestamp-plus-ms 60000] :later]]})]
      (is (= 60000 (.until ^Temporal now ^Temporal later ChronoUnit/MILLIS))))))

(deftest mysql-native-query-timeout-restores-session-settings-test
  ;; CI has no MySQL server that rejects JDBC timeouts, so force the native fallback on every MySQL server.
  ;; MariaDB has no `max_execution_time`.
  (when (and (= :mysql (mdb/db-type)) (not (mdb/mariadb?)))
    (mt/with-dynamic-fn-redefs [u.connection/server-rejects-query-timeout? (constantly true)]
      (t2/with-connection [conn]
        (let [session-timeouts #(t2/query-one conn {:select [[[:system-variable :innodb_lock_wait_timeout] :row_lock]
                                                             [[:system-variable :lock_wait_timeout] :metadata_lock]
                                                             [[:system-variable :max_execution_time] :select_ms]]})
              before           (session-timeouts)]
          (is (= {:metadata_lock 1, :row_lock 1, :select_ms 1000}
                 (binding [jdbc.options/*options* {:timeout 1}]
                   (session-timeouts))))
          (is (= before (session-timeouts)))
          (is (thrown? Exception
                       (binding [jdbc.options/*options* {:timeout 1}]
                         (t2/query conn {:select [:missing_timeout_test_column]}))))
          (is (= before (session-timeouts))))))))

(deftest native-query-timeout-reaches-the-reducing-function-test
  (testing "a query run while reducing another one keeps the timeout, on servers that reject the JDBC one"
    ;; H2 takes a branch of its own before this one.
    (when-not (= :h2 (mdb/db-type))
      (mt/with-dynamic-fn-redefs [u.connection/server-rejects-query-timeout? (constantly true)
                                  mdb.db/do-with-mysql-session-timeouts      (fn [_conn _seconds thunk] (thunk))]
        (binding [jdbc.options/*options* {:timeout 7}]
          (is (= [7]
                 (transduce (map (fn [_row] (:timeout jdbc.options/*options*)))
                            conj
                            []
                            (t2/reducible-query {:select [[[:inline 1] :one]]})))))))))
