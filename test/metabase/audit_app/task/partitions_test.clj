(ns metabase.audit-app.task.partitions-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.task.partitions :as partitions]
   [metabase.test.fixtures :as fixtures]
   [next.jdbc :as next.jdbc]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn partitions-for-months [& months]
  (set (for [m months] (format "query_execution_2026_%02d" m))))

(def now (t/local-date 2026 07 01))
(def mid-month (t/local-date 2026 07 15))
(def next-month (t/local-date 2026 8 01))
(def nnext-month (t/local-date 2026 9 01))

(deftest partitions-to-create-test
  (is (= [] (partitions/partitions-to-create ["query_execution_2026_08"] now)))
  (let [existing (partitions-for-months 7 8)]
    (is (= [] (partitions/partitions-to-create existing now)))
    (is (= [] (partitions/partitions-to-create existing mid-month)))
    (is (= [{:name "query_execution_2026_09" :from "2026-09-01" :to "2026-10-01"}]
           (partitions/partitions-to-create existing next-month)))
    (is (= [{:name "query_execution_2026_09" :from "2026-09-01" :to "2026-10-01"}
            {:name "query_execution_2026_10" :from "2026-10-01" :to "2026-11-01"}]
           (partitions/partitions-to-create existing nnext-month)))))

(deftest partitions-to-drop-test
  (let [existing (partitions-for-months 4 5 6 7)]
    (is (= [] (partitions/partitions-to-drop existing now 0)))
    (is (= [] (partitions/partitions-to-drop existing now ##Inf)))
    (is (= (partitions-for-months 4 5)
           (set (partitions/partitions-to-drop existing now 7))))
    (is (= (partitions-for-months 4 5 6)
           (set (partitions/partitions-to-drop existing mid-month 7))))
    (is (= (partitions-for-months 4 5)
           (set (partitions/partitions-to-drop existing now 30))))
    (is (= [] (partitions/partitions-to-drop existing now 100)))
    (testing "future months"
      (is (= (partitions-for-months 4 5 6)
             (set (partitions/partitions-to-drop existing next-month 7))))
      (is (= (partitions-for-months 4 5 6)
             (set (partitions/partitions-to-drop existing next-month 30))))
      (is (= (partitions-for-months 4)
             (set (partitions/partitions-to-drop existing next-month 90))))
      (is (= (partitions-for-months 4 5 6 7)
             (set (partitions/partitions-to-drop existing nnext-month 30))))
      (is (= (partitions-for-months 4)
             (set (partitions/partitions-to-drop existing nnext-month 100)))))))

(defn drop-all-tables [conn]
  ;; can't use current-partitions because we want to get rid of them regardless
  ;; of whether they're attached currently or not
  (doseq [t (next.jdbc/execute! conn ["SELECT table_name, table_schema
                                         FROM information_schema.tables
                                        WHERE table_name LIKE 'query_execution_%'"])]
    (next.jdbc/execute! conn [(format "DROP TABLE %s.%s"
                                      (:tables/table_schema t)
                                      (:tables/table_name t))])))

(deftest manage-partitions
  (when (= :postgres (mdb/db-type))
    (with-open [conn (.getConnection (mdb/data-source))]
      (try
        (testing "Normal progression of time"
          (drop-all-tables conn)
          (partitions/manage-partitions conn now 25)
          (is (= #{"query_execution_2026_07"
                   "query_execution_2026_08"}
                 (set (partitions/current-partitions conn))))
          (partitions/manage-partitions conn next-month 25)
          (is (= #{"query_execution_2026_07"
                   "query_execution_2026_08"
                   "query_execution_2026_09"}
                 (set (partitions/current-partitions conn))))
          (partitions/manage-partitions conn nnext-month 45)
          (is (= #{"query_execution_2026_07"
                   "query_execution_2026_08"
                   "query_execution_2026_09"
                   "query_execution_2026_10"}
                 (set (partitions/current-partitions conn))))
          (partitions/manage-partitions conn nnext-month 25)
          (is (= #{"query_execution_2026_08"
                   "query_execution_2026_09"
                   "query_execution_2026_10"}
                 (set (partitions/current-partitions conn)))))
        (testing "Initial run with a multi-month legacy partition"
          (drop-all-tables conn)
          (partitions/create-partition conn {:name "query_execution_2026_08"
                                             :from "1970-01-01"
                                             :to "2026-08-01"})
          (partitions/manage-partitions conn now 25)
          (is (= #{"query_execution_2026_08"}
                 (set (partitions/current-partitions conn)))))
        (finally
          (drop-all-tables conn)
          ;; make sure we end up in a good state for other tests
          (partitions/create-partition conn {:name "query_execution_2026_08"
                                             :from "1970-01-01"
                                             :to "2099-01-01"}))))))

(defn insert-execution! [started-at]
  (t2/insert! :model/QueryExecution {:started_at started-at
                                     :hash (.getBytes "lol")
                                     :result_rows 0
                                     :running_time 2
                                     :context :exploration
                                     :native false}))

;; this simulates an old install that has a bunch of query_execution rows that
;; switches over to partitioned tables. we want to make sure that we can detect
;; fully-on-partitions? in these cases.
(deftest initial-partition-to-fully-managed
  (when (= :postgres (mdb/db-type))
    (with-open [conn (.getConnection (mdb/data-source))]
      (try
        (testing "no partitions"
          (drop-all-tables conn)
          (is (not (partitions/fully-on-partitions?))))
        (testing "initial partition"
          ;; initial partition, upper bound is exclusive
          (partitions/create-partition conn {:name "query_execution_2026_09"
                                             :from "1970-01-01"
                                             :to "2026-10-01"})
          ;; successive partition
          (partitions/create-partition conn {:name "query_execution_2026_10"
                                             :from "2026-10-01"
                                             :to "2026-11-01"})
          ;; initial data
          (insert-execution! #t "2026-02-01")
          (insert-execution! #t "2026-07-01")
          (insert-execution! #t "2026-08-01")
          (insert-execution! #t "2026-09-01")
          (insert-execution! #t "2026-10-02")
          (is (not (partitions/fully-on-partitions?))))
        (testing "after second partition is added"
          (partitions/manage-partitions conn #t "2026-09-01" 25)
          (is (not (partitions/fully-on-partitions?))))
        (testing "after third partition is added"
          ;; we won't drop the initial partition yet because its end date is
          ;; still within the 25-day retention window
          (partitions/manage-partitions conn #t "2026-10-01" 25)
          (is (not (partitions/fully-on-partitions?))))
        (testing "after fourth partition is added"
          ;; by now the rows from 2026-10-02 have cycled out of retention
          (partitions/manage-partitions conn #t "2026-11-01" 25)
          (is (partitions/fully-on-partitions?)))
        (finally
          (drop-all-tables conn)
          ;; make sure we end up in a good state for other tests
          (partitions/create-partition conn {:name "query_execution_2026_08"
                                             :from "1970-01-01"
                                             :to "2099-01-01"}))))))

(deftest current-partitions-current-schema-only
  (when (= :postgres (mdb/db-type))
    (with-open [conn (.getConnection (mdb/data-source))]
      (try
        (drop-all-tables conn)
        (partitions/manage-partitions conn #t "2026-11-01" 25)
        (next.jdbc/execute! conn ["CREATE SCHEMA IF NOT EXISTS metabase2"])
        (next.jdbc/execute! conn ["CREATE TABLE IF NOT EXISTS metabase2.query_execution
                                   (started_at TIMESTAMP) PARTITION BY RANGE (started_at)"])
        (next.jdbc/execute! conn ["CREATE TABLE metabase2.query_execution_2026_01
                                      PARTITION OF metabase2.query_execution
                                     FOR VALUES FROM ('2026-01-01') TO ('2026-02-01')"])
        (next.jdbc/execute! conn ["CREATE TABLE metabase2.query_execution_2026_11
                                      PARTITION OF metabase2.query_execution
                                     FOR VALUES FROM ('2026-11-01') TO ('2026-12-01')"])
        (is (= ["query_execution_2026_11" "query_execution_2026_12"]
               (sort (partitions/current-partitions conn))))
        (finally
          (drop-all-tables conn)
          ;; make sure we end up in a good state for other tests
          (partitions/create-partition conn {:name "query_execution_2026_08"
                                             :from "1970-01-01"
                                             :to "2099-01-01"}))))))

(deftest test-app-db-accepts-next-month-test
  (testing "the shared test app DB, which may be loaded from a dated snapshot, has a partition for next month"
    (when (= :postgres (mdb/db-type))
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (is (some? (insert-execution! (t/offset-date-time (t/adjust (t/local-date) :first-day-of-next-month)
                                                          (t/local-time 12)
                                                          (t/zone-offset 0)))))))))
