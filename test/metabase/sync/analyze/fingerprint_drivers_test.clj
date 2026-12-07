(ns ^:mb/driver-tests metabase.sync.analyze.fingerprint-drivers-test
  "The tests from [[metabase.sync.analyze.fingerprint-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [metabase.driver.util :as driver.u]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.analyze.test-util :as analyze.tu]
   [metabase.sync.interface :as sync.interface]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.util :as u]
   [toucan2.core :as t2])
  (:import
   [com.mchange.v2.resourcepool CannotAcquireResourceException]
   [java.sql SQLException]))

(set! *warn-on-reflection* true)

(deftest fingerprint-failure-test
  (testing "if fingerprinting fails, the exception should be caught and included in the stats map"
    (mt/test-drivers (mt/normal-drivers)
      (let [mock-ex (Exception. "expected")]
        (with-redefs [sync.fingerprint/sample-fingerprints (fn [_ _] (throw mock-ex))
                      sync.fingerprint/*refingerprint?* true]
          (is (= (assoc (sync.fingerprint/empty-stats-map 0)
                        :throwable mock-ex)
                 (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (data/id :venues))))))))))

(deftest fingerprint-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "Fingerprints should actually get saved with the correct values"
      (testing "Text fingerprints"
        (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (data/id :venues)))
        (is (=? {:global {:distinct-count 100
                          :nil%           0.0}
                 :type   {:type/Text {:percent-json   0.0
                                      :percent-url    0.0
                                      :percent-email  0.0
                                      :average-length #(< 15 % 16)
                                      :percent-state  0.0}}}
                (t2/select-one-fn :fingerprint :model/Field :id (mt/id :venues :name))))))))

(deftest refingerprint-fields-for-db!-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "refingerprints up to a limit"
      (with-redefs [sync.fingerprint/save-fingerprints! (constantly nil)
                    sync.fingerprint/max-refingerprint-field-count 31] ;; prime number so we don't have exact matches
        (let [results (sync.fingerprint/refingerprint-fields-for-db!
                       (lib.metadata/database (mt/metadata-provider))
                       (constantly nil))
              attempted (:fingerprints-attempted results)]
          ;; it can exceed the max field count as our resolution is after each table check it.
          (is (<= @#'sync.fingerprint/max-refingerprint-field-count attempted))
          (is (<= attempted
                  ;; but it is bounded! it's less than the max fingerprint count PLUS the number of fields in the
                  ;; biggest table in (mt/db).
                  (+ @#'sync.fingerprint/max-refingerprint-field-count
                     (:count (t2/query-one {:select [[[:count :*] :count]]
                                            :from (t2/table-name :model/Field)
                                            :join [[(t2/table-name :model/Table) :table] [:= :table.id :table_id]]
                                            :where [:= :table.db_id (mt/id)]
                                            :group-by [:table_id]
                                            :order-by [[:count :desc]]
                                            :limit 1}))))))))))

(deftest abandon-failed-fingerprint-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "fingerprinting stops after the first table if we can't connect to the db"
      (let [tables-fingerprinted (atom 0)]
        (with-redefs [sync.fingerprint/sample-fingerprints (fn [_table _fields]
                                                             (swap! tables-fingerprinted inc)
                                                             (throw (CannotAcquireResourceException. "Unable to acquire resource")))
                      sync.fingerprint/*refingerprint?* true]
          (is (= (assoc (sync.fingerprint/empty-stats-map 0)
                        :failed-fingerprints 1)
                 (sync.fingerprint/fingerprint-fields-for-db! (lib.metadata/database (mt/metadata-provider)) (constantly nil))))
          (is (= 1 @tables-fingerprinted)))))))

(def ^:private stub-fingerprint
  {:global {:distinct-count 2, :nil% 0.0}})

(defn- stub-sample-fingerprints
  "Fingerprints of `fields` as [[sync.fingerprint/sample-fingerprints]] gives them, each the same, with no warehouse
  query."
  [_table fields]
  {:rows  (mapv #(assoc (sync.fingerprint/incomplete-analysis-kvs) :id (:id %) :fingerprint stub-fingerprint) fields)
   :stats (assoc (sync.fingerprint/empty-stats-map (count fields)) :updated-fingerprints (count fields))})

(defn- fingerprint-db!
  [database]
  (sync.fingerprint/fingerprint-fields-for-db! database (constantly nil)))

(deftest fingerprint-statement-count-test
  (mt/test-driver :h2
    (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints stub-sample-fingerprints]
      (testing "fingerprinting issues as many statements for 16 Tables as for 4"
        (testing "on first analysis"
          (let [[small large] (analyze.tu/statement-counts-by-tables (constantly {:fingerprint_version 0}) (constantly nil) fingerprint-db!)]
            (is (= small large))))
        (testing "when nothing needs fingerprinting"
          (let [[small large] (analyze.tu/statement-counts-by-tables (constantly {:fingerprint_version 0}) fingerprint-db! fingerprint-db!)]
            (is (= small large))))))))

(deftest fingerprint-save-failure-is-isolated-per-table-test
  (mt/test-driver :h2
    (testing "when saving the fingerprints of one Table fails, those of the other Tables are saved"
      (mt/with-temp [:model/Database db      {:engine :h2}
                     :model/Table    good    {:db_id (u/the-id db) :name "GOOD"}
                     :model/Table    bad     {:db_id (u/the-id db) :name "BAD"}
                     :model/Field    good-fd {:table_id (u/the-id good) :base_type :type/Text :fingerprint_version 0}
                     :model/Field    bad-fd  {:table_id (u/the-id bad) :base_type :type/Text :fingerprint_version 0}]
        (let [save! (mt/original-fn #'sync.fingerprint/save-fingerprints!)]
          (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints stub-sample-fingerprints
                                      sync.fingerprint/save-fingerprints!  (fn [rows fields]
                                                                             (when (some #(and (= (:id %) (u/the-id bad-fd)) (:fingerprint %)) rows)
                                                                               (throw (ex-info "save failed" {})))
                                                                             (save! rows fields))]
            (is (= {:no-data-fingerprints 0, :failed-fingerprints 1, :updated-fingerprints 1, :fingerprints-attempted 1}
                   (fingerprint-db! (driver.u/lib-database (u/the-id db)))))
            (is (= stub-fingerprint (t2/select-one-fn :fingerprint :model/Field :id (u/the-id good-fd))))
            (testing "and the Fields of the failed Table are not retried on every sync"
              (is (=? {:fingerprint         nil
                       :fingerprint_version sync.interface/*latest-fingerprint-version*}
                      (t2/select-one [:model/Field :fingerprint :fingerprint_version] :id (u/the-id bad-fd)))))))))))

(deftest fingerprint-sample-failure-is-isolated-per-table-test
  (mt/test-driver :h2
    (testing "when sampling one Table fails with a query error, the other Tables are still fingerprinted"
      (mt/with-temp [:model/Database db      {:engine :h2}
                     :model/Table    missing {:db_id (u/the-id db) :name "MISSING"}
                     :model/Table    good    {:db_id (u/the-id db) :name "GOOD"}
                     :model/Field    gone-fd {:table_id (u/the-id missing) :base_type :type/Text :fingerprint_version 0}
                     :model/Field    good-fd {:table_id (u/the-id good) :base_type :type/Text :fingerprint_version 0}]
        (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints (fn [table fields]
                                                                           (if (= (u/the-id table) (u/the-id missing))
                                                                             (throw (SQLException. "table does not exist"))
                                                                             (stub-sample-fingerprints table fields)))]
          (is (= {:no-data-fingerprints 0, :failed-fingerprints 1, :updated-fingerprints 1, :fingerprints-attempted 1}
                 (fingerprint-db! (driver.u/lib-database (u/the-id db)))))
          (is (= stub-fingerprint (t2/select-one-fn :fingerprint :model/Field :id (u/the-id good-fd))))
          (testing "and the Fields of the failed Table are not retried on every sync"
            (is (=? {:fingerprint         nil
                     :fingerprint_version sync.interface/*latest-fingerprint-version*}
                    (t2/select-one [:model/Field :fingerprint :fingerprint_version] :id (u/the-id gone-fd))))))))))

(deftest fingerprint-save-error-is-not-retried-per-table-test
  (mt/test-driver :h2
    (testing "an Error of saving the fingerprints of all Tables is thrown without saving those of each Table"
      (mt/with-temp [:model/Database db      {:engine :h2}
                     :model/Table    table-1 {:db_id (u/the-id db) :name "T1"}
                     :model/Table    table-2 {:db_id (u/the-id db) :name "T2"}
                     :model/Field    _       {:table_id (u/the-id table-1) :base_type :type/Text :fingerprint_version 0}
                     :model/Field    _       {:table_id (u/the-id table-2) :base_type :type/Text :fingerprint_version 0}]
        (let [saves (atom 0)]
          (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints stub-sample-fingerprints
                                      sync.fingerprint/save-fingerprints!  (fn [_rows _fields]
                                                                             (swap! saves inc)
                                                                             (throw (StackOverflowError.)))]
            (is (thrown? StackOverflowError
                         (fingerprint-db! (driver.u/lib-database (u/the-id db))))))
          (is (= 1 @saves)))))))
