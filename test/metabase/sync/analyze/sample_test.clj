(ns metabase.sync.analyze.sample-test
  (:require
   [clojure.core.async :as a]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.util :as driver.u]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.analyze.fingerprint-run :as fingerprint-run]
   [metabase.sync.analyze.sample :as sample]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.models.field :as field]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private better-calls
  "The drivers whose better sample was asked for."
  (atom []))

(defn- register-sampler!
  "Register `driver`, a child of `:h2` that supports `:table-random-sample` for itself only, whose
  [[driver/table-random-sample]] records the call in [[better-calls]] and returns `(sample table fields rff opts)`."
  [driver sample]
  (driver/register! driver, :parent :h2)
  (defmethod driver/database-supports? [driver :table-random-sample]
    [d _feature _database]
    (= d driver))
  (defmethod driver/table-random-sample driver
    [d table fields rff opts]
    (swap! better-calls conj {:driver d :opts opts})
    (sample table fields rff opts)))

(defn- first-rows-of
  "The rows of `table` that [[table-rows-sample/table-rows-sample]] reads, reduced with `rff`."
  [table fields rff opts]
  (table-rows-sample/table-rows-sample table fields rff (select-keys opts [:truncation-size])))

(register-sampler! ::better
                   (fn [table fields rff opts]
                     {:method :block, :runs 7, :fraction 0.5, :result (first-rows-of table fields rff opts)}))

;; A child of a driver with a better sample, which does not declare the feature.
(driver/register! ::better-child, :parent ::better)

(register-sampler! ::failing (fn [_table _fields _rff _opts] (throw (ex-info "no sample for you" {}))))

(register-sampler! ::slow (fn [_table _fields _rff _opts] (Thread/sleep 3000) {:method :block :result []}))

;; A driver whose better sample takes more than a tenth of a 1 s time limit, but less than the limit.
(register-sampler! ::not-so-slow (fn [table fields rff opts]
                                   (Thread/sleep 300)
                                   {:method :block :result (first-rows-of table fields rff opts)}))

(register-sampler! ::bad-shape (fn [_table _fields _rff _opts] {:method :block :runs 7.5 :result []}))

(register-sampler! ::erroring (fn [_table _fields _rff _opts] (throw (AssertionError. "a bug, not a failed sample"))))

(register-sampler! ::empty-better (fn [_table _fields rff _opts]
                                    (let [rf (rff nil)]
                                      {:method :block :result (rf (rf))})))

;; A driver that declines the better sample for every table, and leaves the first rows to sync.
(register-sampler! ::declining (fn [_table _fields _rff _opts] {:method :first-rows}))

;; A driver that returns the reduced rows themselves, not a map.
(register-sampler! ::not-a-map (fn [table fields rff opts] (first-rows-of table fields rff opts)))

;; A driver that returns its rows under a key other than :result.
(register-sampler! ::rows-outside-result (fn [_table _fields _rff _opts]
                                           {:method :block :rows [["SECRET-VALUE-4711" 42]]}))

;; A driver whose sample has a key that the closed result schema does not name.
(register-sampler! ::extra-key (fn [table fields rff opts]
                                 {:method :block :result (first-rows-of table fields rff opts) :debug "a note"}))

;; A driver whose warehouse cannot be reached.
(register-sampler! ::unreachable (fn [_table _fields _rff _opts]
                                   (throw (java.net.ConnectException. "warehouse is down"))))

(def ^:private slow-sample-seen
  "What the better sample of `::cancel-observing` saw: its cancel channel, and a promise delivered on its interrupt."
  (atom {}))

;; A slow driver that records the cancel channel it runs with, and whether its thread is interrupted.
(register-sampler! ::cancel-observing (fn [_table _fields _rff _opts]
                                        (swap! slow-sample-seen assoc :canceled-chan qp.pipeline/*canceled-chan*)
                                        (try
                                          (Thread/sleep 3000)
                                          (catch InterruptedException _
                                            (some-> @slow-sample-seen :interrupted (deliver true))))
                                        {:method :block :result []}))

;; A driver that reports a row count estimate for every table, and that, like a block sample, declines a table with
;; no estimate.
(register-sampler! ::estimating (fn [table fields rff opts]
                                  (if (:row-count opts)
                                    {:method :block :result (first-rows-of table fields rff opts)}
                                    {:method :first-rows})))

(defmethod driver/describe-database* ::estimating
  [driver database]
  (update ((get-method driver/describe-database* :h2) driver database)
          :tables #(into #{} (map (fn [table] (assoc table :estimated_row_count 1000000))) %)))

;; A parent that declares the flag for its children too, and a child of it that inherits the flag and the method.
(driver/register! ::flag-for-all, :parent :h2)

(defmethod driver/database-supports? [::flag-for-all :table-random-sample]
  [_driver _feature _database]
  true)

(defmethod driver/table-random-sample ::flag-for-all
  [driver _table _fields _rff _opts]
  (swap! better-calls conj {:driver driver})
  {:method :block :result []})

(driver/register! ::flag-for-all-child, :parent ::flag-for-all)

(defn- sample-with-driver
  "Sample `venues` and `checkins` of a copy of test-data whose engine is `driver`, in one sync run, returning the
  `:method` of each sample."
  [driver & {:keys [row-count]}]
  (reset! better-calls [])
  (mt/with-temp-copy-of-db
    (t2/update! :model/Database :id (mt/id) {:engine driver})
    (fingerprint-run/do-with-run
     (fn []
       (mapv (fn [table-key]
               (let [table  (cond-> (t2/select-one :model/Table :id (mt/id table-key))
                              row-count (assoc :estimated_row_count row-count))
                     fields (t2/select :model/Field :table_id (:id table) :active true)]
                 (:method (sample/sample nil table fields (constantly conj) {:truncation-size 1234}))))
             [:venues :checkins])))))

(deftest ^:parallel the-sample-size-is-the-first-rows-sample-size-test
  (is (= table-rows-sample/max-sample-rows @#'sample/sample-rows)))

(deftest a-driver-with-the-feature-gives-the-sample-test
  (mt/test-driver :h2
    (testing "a driver that supports :table-random-sample gives the sample"
      (is (= [:block :block] (sample-with-driver ::better :row-count 1000000)))
      (testing "with the sample size, the row count estimate and the truncation size"
        (is (= {:rows 10000 :row-count 1000000 :truncation-size 1234} (:opts (first @better-calls))))))
    (testing "a table with no more rows than the sample reads its first rows, which are the whole table"
      (is (= [:unspecified :unspecified] (sample-with-driver ::better :row-count 100)))
      (is (= [] @better-calls)))
    (testing "a table with no row count estimate gets the better sample"
      (is (= [:block :block] (sample-with-driver ::better))))))

(deftest a-run-reads-the-database-once-test
  (mt/test-driver :h2
    (testing "within a run, whether the driver supports the better sample is read once per Database, not per table"
      (let [reads         (atom 0)
            read-database (mt/original-fn #'driver.u/lib-database)]
        (mt/with-dynamic-fn-redefs [driver.u/lib-database (fn [database-id]
                                                            (swap! reads inc)
                                                            (read-database database-id))]
          (is (= [:block :block] (sample-with-driver ::better :row-count 1000000))))
        (is (= 1 @reads))))))

(deftest drivers-without-the-feature-keep-table-rows-sample-test
  (mt/test-driver :h2
    (testing "a driver without the feature reads with table-rows-sample"
      (is (= [:unspecified :unspecified] (sample-with-driver :h2 :row-count 1000000))))
    (testing "a child of a driver with the feature, which does not declare it, keeps its own table-rows-sample"
      (is (= [:unspecified :unspecified] (sample-with-driver ::better-child :row-count 1000000)))
      (is (= [] @better-calls)))))

(deftest a-child-that-supports-the-feature-uses-the-method-it-inherits-test
  (mt/test-driver :h2
    (testing "a child whose parent declares the flag for it too gets the better sample of the parent's method"
      (is (= [:block :block] (sample-with-driver ::flag-for-all-child :row-count 1000000)))
      (is (= [::flag-for-all-child ::flag-for-all-child] (map :driver @better-calls))))))

(deftest a-wrong-or-fatal-better-sample-test
  (mt/test-driver :h2
    (testing "a better sample of the wrong shape gives the first rows, and is not tried again in the run"
      (is (= [:unspecified :unspecified] (sample-with-driver ::bad-shape :row-count 1000000)))
      (is (= 1 (count @better-calls))))
    (testing "an Error is not a failed sample: sample rethrows it"
      (is (thrown-with-msg? AssertionError #"a bug"
                            (sample-with-driver ::erroring :row-count 1000000))))))

(deftest a-better-sample-that-is-not-a-map-gives-the-first-rows-test
  (mt/test-driver :h2
    (testing "a better sample that is not a map gives the first rows, and is not tried again in the run"
      (is (= [:unspecified :unspecified] (sample-with-driver ::not-a-map :row-count 1000000)))
      (is (= 1 (count @better-calls))))))

(deftest a-better-sample-with-a-key-the-schema-does-not-name-gives-the-first-rows-test
  (mt/test-driver :h2
    (testing "the result is a closed map: a better sample with another key gives the first rows, and is not tried again"
      (is (= [:unspecified :unspecified] (sample-with-driver ::extra-key :row-count 1000000)))
      (is (= 1 (count @better-calls))))))

(deftest the-wrong-shape-warning-logs-no-warehouse-values-test
  (mt/test-driver :h2
    (testing "a better sample of the right shape logs no warning"
      (is (= [] (mt/with-log-messages-for-level [messages [metabase.sync :warn]]
                  (sample-with-driver ::better :row-count 1000000)
                  (messages)))))
    (testing "a better sample of the wrong shape is logged without the values that the driver put outside :result"
      (let [warnings (mt/with-log-messages-for-level [messages [metabase.sync :warn]]
                       (sample-with-driver ::rows-outside-result :row-count 1000000)
                       (mapv :message (messages)))]
        (is (= 1 (count warnings)))
        (is (not-any? #(str/includes? % "SECRET-VALUE-4711") warnings))
        (testing "and names what is wrong"
          (is (str/includes? (first warnings) ":result")))))))

(deftest the-first-sync-of-a-database-gives-new-tables-the-better-sample-test
  (mt/test-driver :h2
    (let [venues      #(t2/select-one :model/Table :db_id % :name "VENUES")
          name-origin #(let [field-id (t2/select-one-pk :model/Field :table_id (:id (venues %)) :name "NAME")]
                         (get (field/fingerprint-origins [field-id]) field-id))]
      (testing "a table that has the driver's row count estimate when the analyze step runs gets the better sample"
        (mt/with-temp [:model/Database {db-id :id} {:engine ::estimating :details (:details (mt/db))}]
          (sync/sync-db-metadata! db-id)
          (sync/sync-db-metadata! db-id)
          (is (= 1000000 (:estimated_row_count (venues db-id))))
          (sync/analyze-db! db-id)
          (is (=? {:method :block :row-count 1000000} (name-origin db-id)))))
      (testing "the first full sync of a database fingerprints its new tables with the better sample"
        (mt/with-temp [:model/Database {db-id :id} {:engine ::estimating :details (:details (mt/db))}]
          (sync/sync-database! db-id)
          (is (=? {:method :block :row-count 1000000} (name-origin db-id))))))))

(deftest a-failing-better-sample-falls-back-for-the-rest-of-the-run-test
  (mt/test-driver :h2
    (testing "a better sample that throws gives the first rows, and is not tried again in the run"
      (is (= [:unspecified :unspecified] (sample-with-driver ::failing :row-count 1000000)))
      (is (= 1 (count @better-calls))))
    (testing "a better sample that takes too long gives the first rows, and is not tried again in the run"
      (mt/with-temporary-setting-values [fingerprint-driver-timeout-seconds 1]
        (is (= [:unspecified :unspecified] (sample-with-driver ::slow :row-count 1000000)))
        (is (= 1 (count @better-calls)))))
    (testing "a better sample that takes more than a tenth of the time limit, but less than the limit, is kept"
      (mt/with-temporary-setting-values [fingerprint-driver-timeout-seconds 1]
        (is (= [:block :block] (sample-with-driver ::not-so-slow :row-count 1000000)))
        (is (= 2 (count @better-calls)))))))

(deftest a-slow-better-sample-is-canceled-test
  (mt/test-driver :h2
    (mt/with-temporary-setting-values [fingerprint-driver-timeout-seconds 1]
      (reset! slow-sample-seen {:interrupted (promise)})
      (is (= [:unspecified :unspecified] (sample-with-driver ::cancel-observing :row-count 1000000)))
      (testing "the better sample runs with a cancel channel, and the time limit puts a value on it"
        (is (some? (:canceled-chan @slow-sample-seen)))
        (is (some? (some-> (:canceled-chan @slow-sample-seen) a/poll!))))
      (testing "the thread of the better sample is interrupted"
        (is (true? (deref (:interrupted @slow-sample-seen) 2000 false)))))))

(deftest an-unreachable-warehouse-fails-the-step-test
  (mt/test-driver :h2
    (mt/with-temp-copy-of-db
      (t2/update! :model/Database :id (mt/id) {:engine ::unreachable})
      (reset! better-calls [])
      (fingerprint-run/do-with-run
       (fn []
         (doseq [table-key [:venues :checkins]]
           (testing (str "an unreachable warehouse fails the sample of " table-key ", and does not turn the better "
                         "sample off for the run")
             (let [table (assoc (t2/select-one :model/Table :id (mt/id table-key)) :estimated_row_count 1000000)]
               (is (thrown-with-msg? java.net.ConnectException #"warehouse is down"
                                     (sample/sample nil table (t2/select :model/Field :table_id (:id table))
                                                    (constantly conj) {})))))))))
    (is (= 2 (count @better-calls)))))

(defn- unfingerprint!
  "Make the fields of the tables with `table-keys` need a fingerprint again."
  [& table-keys]
  (doseq [table-key table-keys]
    (t2/update! :model/Field {:table_id (mt/id table-key)} {:fingerprint_version 0})))

(deftest the-db-fingerprint-passes-are-each-one-run-test
  (mt/test-driver :h2
    (is (nil? @#'fingerprint-run/*run*))
    (testing "fingerprint-fields-for-db! asks a failing driver once for all its tables"
      (mt/with-temp-copy-of-db
        (t2/update! :model/Database :id (mt/id) {:engine ::failing})
        (unfingerprint! :venues :checkins)
        (reset! better-calls [])
        (sync.fingerprint/fingerprint-fields-for-db! (lib.metadata/database (mt/metadata-provider)) (constantly nil))
        (is (= 1 (count @better-calls)))))
    (testing "refingerprint-fields-for-db! asks a failing driver once for all its tables"
      (mt/with-temp-copy-of-db
        (t2/update! :model/Database :id (mt/id) {:engine ::failing})
        (reset! better-calls [])
        (sync.fingerprint/refingerprint-fields-for-db! (lib.metadata/database (mt/metadata-provider)) (constantly nil))
        (is (= 1 (count @better-calls)))))))

(deftest the-background-resync-of-unhidden-tables-is-one-run-test
  (mt/test-driver :h2
    (testing "the re-sync of tables that become visible asks a failing driver once for all its tables"
      (mt/with-temp-copy-of-db
        (t2/update! :model/Database :id (mt/id) {:engine ::failing})
        (unfingerprint! :venues :checkins)
        (reset! better-calls [])
        (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))]
          (sync/sync-tables-in-background! (t2/select :model/Table :id [:in [(mt/id :venues) (mt/id :checkins)]])))
        (is (= 1 (count @better-calls)))))))

(deftest a-table-of-exactly-the-sample-size-reads-its-first-rows-test
  (mt/test-driver :h2
    (testing "an estimate equal to the sample size, 10,000 rows, reads the first rows without asking the driver"
      (is (= [:unspecified :unspecified] (sample-with-driver ::failing :row-count 10000)))
      (is (= [] @better-calls)))
    (testing "an estimate one row larger asks the driver"
      (is (= [:unspecified :unspecified] (sample-with-driver ::failing :row-count 10001)))
      (is (= 1 (count @better-calls))))))

(deftest an-empty-better-sample-writes-first-rows-fingerprints-test
  (mt/test-driver :h2
    (testing "a better sample with no rows makes the step write fingerprints from the first rows, as :first-rows"
      (mt/with-temp-copy-of-db
        (t2/update! :model/Database :id (mt/id) {:engine ::empty-better})
        (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 1000000})
        (t2/update! :model/Field :id (mt/id :venues :name) {:fingerprint nil :fingerprint_origin nil})
        (binding [sync.fingerprint/*refingerprint?* true]
          (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (mt/id :venues))))
        (is (=? {:fingerprint        {:global {:distinct-count pos-int?}}
                 :fingerprint_origin {:method :first-rows :row-count 1000000}}
                (first (field/with-fingerprint-origins
                         [(t2/select-one [:model/Field :id :fingerprint] :id (mt/id :venues :name))]))))))))

(deftest fingerprint-records-the-sample-method-test
  (mt/test-driver :h2
    (testing "the fingerprint step stores the method of the sample in the origin of each fingerprint"
      (mt/with-temp-copy-of-db
        (t2/update! :model/Database :id (mt/id) {:engine ::better})
        (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 1000000})
        (binding [sync.fingerprint/*refingerprint?* true]
          (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (mt/id :venues))))
        (is (=? {:source :sample :method :block :runs 7 :fraction 0.5 :row-count 1000000}
                (get (field/fingerprint-origins [(mt/id :venues :name)]) (mt/id :venues :name))))))))

(deftest a-driver-can-decline-the-better-sample-test
  (mt/test-driver :h2
    (testing "a driver that returns {:method :first-rows} with no result leaves the first rows to sync"
      (testing "sync reads them, records :first-rows, and asks the driver again for the next table"
        (is (= [:first-rows :first-rows] (sample-with-driver ::declining :row-count 1000000)))
        (is (= 2 (count @better-calls)))))))
