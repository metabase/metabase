(ns metabase.app-db.sql-errors-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.sql-errors :as sql-errors])
  (:import
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

(deftest ^:parallel error-kind-test
  (testing "missing tables"
    (are [state] (= :table-not-found (sql-errors/error-kind (SQLException. "missing" state)))
      "42P01" "42S02" "42S03" "42S04"))
  (testing "A missing MySQL index requires both SQLSTATE 42000 and error 1176"
    (is (= :index-not-found (sql-errors/error-kind (SQLException. "missing index" "42000" 1176))))
    (is (nil? (sql-errors/error-kind (SQLException. "syntax" "42000" 1064))))
    (is (nil? (sql-errors/error-kind (SQLException. "other" "HY000" 1176)))))
  (testing "duplicate keys"
    (is (= :duplicate-key (sql-errors/error-kind (SQLException. "duplicate" "23505"))))
    (testing "MySQL and MariaDB report a catch-all state, disambiguated by the vendor code"
      (is (= :duplicate-key (sql-errors/error-kind (SQLException. "Duplicate entry" "23000" 1062))))
      (is (nil? (sql-errors/error-kind (SQLException. "Cannot add foreign key" "23000" 1452))))))
  (testing "unrecognized errors"
    (is (nil? (sql-errors/error-kind (SQLException. "syntax" "42000"))))
    (is (nil? (sql-errors/error-kind (SQLException. "no state"))))
    (is (nil? (sql-errors/error-kind (ex-info "plain" {}))))))

(deftest ^:parallel error-kind-cause-chain-test
  (testing "the first recognized cause wins, however deeply it is wrapped"
    (let [wrapped (ex-info "outer" {} (RuntimeException. "middle" (SQLException. "missing" "42P01")))]
      (is (= :table-not-found (sql-errors/error-kind wrapped)))
      (is (true? (sql-errors/table-not-found? wrapped)))))
  (testing "an unrecognized outer SQLException does not hide a recognized cause"
    (is (= :duplicate-key (sql-errors/error-kind (SQLException. "outer" "HY000" 0 (SQLException. "dup" "23505"))))))
  (testing "a chain with no recognized cause"
    (let [wrapped (ex-info "outer" {} (SQLException. "syntax" "42000"))]
      (is (nil? (sql-errors/error-kind wrapped)))
      (is (false? (sql-errors/table-not-found? wrapped))))))

(deftest ^:parallel error-kind-next-exception-chain-test
  (testing "a recognized JDBC sibling is reached through getNextException"
    (let [batch-error (doto (SQLException. "batch failed" "HY000")
                        (.setNextException (SQLException. "missing" "42S02")))]
      (is (= :table-not-found (sql-errors/error-kind batch-error)))
      (is (true? (sql-errors/table-not-found? batch-error)))))
  (testing "cycles across cause and next-exception links terminate"
    (let [outer (SQLException. "outer" "HY000")
          inner (SQLException. "inner" "42000" outer)]
      (.setNextException outer inner)
      (is (nil? (sql-errors/error-kind outer))))))

(deftest ^:parallel program-limit-exceeded?-test
  (is (true? (sql-errors/program-limit-exceeded? (ex-info "outer" {} (SQLException. "too long for tsvector" "54000")))))
  (are [e] (false? (sql-errors/program-limit-exceeded? e))
    (SQLException. "too long" "22001")
    (SQLException. "no state")
    (ex-info "plain" {})))

(deftest ^:parallel row-rejected?-test
  (testing "data exceptions and integrity-constraint violations mean the app DB rejected a row"
    (are [state] (true? (sql-errors/row-rejected? (SQLException. "rejected" state)))
      "22001" "22003" "22007" "23000" "23502" "23505"))
  (testing "a rejected row is found through causes and JDBC next-exception links"
    (is (true? (sql-errors/row-rejected? (ex-info "outer" {} (SQLException. "too long" "22001")))))
    (is (true? (sql-errors/row-rejected? (doto (SQLException. "batch failed" "HY000")
                                           (.setNextException (SQLException. "too long" "22001")))))))
  (testing "connection failures, timeouts, and other errors do not mean a row was rejected"
    (are [e] (false? (sql-errors/row-rejected? e))
      (SQLException. "connection refused" "08001")
      (java.sql.SQLTransientConnectionException. "pool checkout timed out")
      (SQLException. "syntax" "42000")
      (SQLException. "no state")
      (ex-info "plain" {}))))

(deftest ^:parallel call-retrying-duplicate-keys-test
  (let [duplicate (fn [] (SQLException. "duplicate" "23505"))
        calls     (atom 0)]
    (testing "a thunk that does not fail is called once"
      (is (= :ok (sql-errors/call-retrying-duplicate-keys #(do (swap! calls inc) :ok))))
      (is (= 1 @calls)))
    (testing "a duplicate key error is retried, and the second value is returned"
      (reset! calls 0)
      (is (= :second (sql-errors/call-retrying-duplicate-keys
                      #(if (= 1 (swap! calls inc)) (throw (duplicate)) :second)))))
    (testing "a duplicate key error that does not stop is thrown on the third call"
      (reset! calls 0)
      (is (thrown? SQLException (sql-errors/call-retrying-duplicate-keys #(do (swap! calls inc) (throw (duplicate))))))
      (is (= 3 @calls)))
    (testing "another error is thrown at once"
      (reset! calls 0)
      (is (thrown? RuntimeException (sql-errors/call-retrying-duplicate-keys #(do (swap! calls inc) (throw (RuntimeException. "x"))))))
      (is (= 1 @calls)))))
