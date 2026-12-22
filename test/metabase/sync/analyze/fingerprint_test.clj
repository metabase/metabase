(ns metabase.sync.analyze.fingerprint-test
  "Basic tests to make sure the fingerprint generatation code is doing something that makes sense."
  (:require
   [clojure.test :refer :all]
   [metabase.analyze.core :as analyze]
   [metabase.analyze.db :as analyze.db]
   [metabase.analyze.fingerprint.fingerprinters :as fingerprinters]
   [metabase.app-db.core :as app-db]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.sync.analyze.classify :as classify]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.analyze.fingerprint-run :as fingerprint-run]
   [metabase.sync.analyze.sample :as sample]
   [metabase.sync.analyze.test-util :as analyze.tu]
   [metabase.sync.field-values :as sync.field-values]
   [metabase.sync.interface :as sync.interface]
   [metabase.sync.sync :as sync.sync]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [metabase.warehouse-schema.models.field :as field]
   [toucan2.core :as t2])
  (:import
   (com.mchange.v2.resourcepool CannotAcquireResourceException)
   (java.net ConnectException)
   (java.sql SQLException SQLTimeoutException)))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                   TESTS FOR WHICH FIELDS NEED FINGERPRINTING                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

;; Check that our `base-types->descendants` function properly returns a set of descendants including parent type
(deftest ^:parallel base-type->descendats-test
  (is (= #{"type/URL" "type/ImageURL" "type/AvatarURL"}
         (#'analyze.db/base-types->descendants #{:type/URL})))
  (is (= #{"type/ImageURL" "type/AvatarURL"}
         (#'analyze.db/base-types->descendants #{:type/ImageURL :type/AvatarURL}))))

(def ^:private skip-fingerprint-base-types
  (into #{"type/*"
          "type/Structured"
          "type/SerializedJSON"
          "type/JSON"
          "type/Dictionary"
          "type/Array"
          "type/Collection"
          "type/XML"
          "type/fingerprint-unsupported"}
        (comp (mapcat descendants)
              (map u/qualified-name))
        [:type/Collection
         :type/Structured
         :type/Large
         :type/fingerprint-unsupported]))

(deftest ^:parallel needs-fingerprint-update-clause-test
  (testing (str "Make sure we generate the correct HoneySQL WHERE clause based on whatever `version->base-types` "
                "is passed in")
    (is (= [:and
            [:= :active true]
            [:or
             [:not (app-db/isa :semantic_type :type/PK)]
             [:= :semantic_type nil]]
            [:not-in :visibility_type ["retired" "sensitive"]]
            [:not-in :base_type skip-fingerprint-base-types]
            [:or
             [:and
              [:< :fingerprint_version 1]
              [:in :base_type #{"type/URL" "type/ImageURL" "type/AvatarURL"}]]]]
           (#'analyze.db/needs-fingerprint-update-clause false {1 #{:type/URL}})))))

(deftest ^:parallel needs-fingerprint-update-clause-test-2
  (is (= [:and
          [:= :active true]
          [:or
           [:not (app-db/isa :semantic_type :type/PK)]
           [:= :semantic_type nil]]
          [:not-in :visibility_type ["retired" "sensitive"]]
          [:not-in :base_type skip-fingerprint-base-types]
          [:or
           [:and
            [:< :fingerprint_version 2]
            [:in :base_type #{"type/Decimal" "type/Latitude" "type/Longitude" "type/Coordinate" "type/Currency" "type/Float"
                              "type/Share" "type/Income" "type/Price" "type/Discount" "type/GrossMargin" "type/Cost" "type/Percentage"}]]
           [:and
            [:< :fingerprint_version 1]
            [:in :base_type #{"type/ImageURL" "type/AvatarURL"}]]]]
         (#'analyze.db/needs-fingerprint-update-clause false {1 #{:type/ImageURL :type/AvatarURL}
                                                              2 #{:type/Float}}))))

(deftest ^:parallel needs-fingerprint-update-clause-test-3
  (testing "our SQL generation code is clever enough to remove version checks when a newer version completely eclipses them"
    (is (= [:and
            [:= :active true]
            [:or
             [:not (app-db/isa :semantic_type :type/PK)]
             [:= :semantic_type nil]]
            [:not-in :visibility_type ["retired" "sensitive"]]
            [:not-in :base_type skip-fingerprint-base-types]
            [:or
             [:and
              [:< :fingerprint_version 2]
              [:in :base_type #{"type/Decimal" "type/Latitude" "type/Longitude" "type/Coordinate" "type/Currency" "type/Float"
                                "type/Share" "type/Income" "type/Price" "type/Discount" "type/GrossMargin" "type/Cost" "type/Percentage"}]]
             ;; no type/Float stuff should be included for 1
             [:and
              [:< :fingerprint_version 1]
              [:in :base_type #{"type/URL" "type/ImageURL" "type/AvatarURL"}]]]]
           (#'analyze.db/needs-fingerprint-update-clause false {1 #{:type/Float :type/URL}
                                                                2 #{:type/Float}})))))

(deftest ^:parallel needs-fingerprint-update-clause-test-4
  (testing "our SQL generation code is also clever enough to completely skip completely eclipsed versions"
    (is (= [:and
            [:= :active true]
            [:or
             [:not (app-db/isa :semantic_type :type/PK)]
             [:= :semantic_type nil]]
            [:not-in :visibility_type ["retired" "sensitive"]]
            [:not-in :base_type skip-fingerprint-base-types]
            [:or
             [:and
              [:< :fingerprint_version 4]
              [:in :base_type #{"type/Decimal" "type/Latitude" "type/Longitude" "type/Coordinate" "type/Currency" "type/Float"
                                "type/Share" "type/Income" "type/Price" "type/Discount" "type/GrossMargin" "type/Cost" "type/Percentage"}]]
             [:and
              [:< :fingerprint_version 3]
              [:in :base_type #{"type/URL" "type/ImageURL" "type/AvatarURL"}]]
             ;; version 2 can be eliminated completely since everything relevant there is included in 4
             ;; The only things that should go in 1 should be `:type/City` since `:type/Coordinate` is included in 4
             [:and
              [:< :fingerprint_version 1]
              [:in :base_type #{"type/City"}]]]]
           (#'analyze.db/needs-fingerprint-update-clause false {1 #{:type/Coordinate :type/City}
                                                                2 #{:type/Coordinate}
                                                                3 #{:type/URL}
                                                                4 #{:type/Float}})))))

(deftest ^:parallel needs-fingerprint-update-clause-test-5
  (testing "when refingerprinting doesn't check for versions"
    (is (= [:and
            [:= :active true]
            [:or
             [:not (app-db/isa :semantic_type :type/PK)]
             [:= :semantic_type nil]]
            [:not-in :visibility_type ["retired" "sensitive"]]
            [:not-in :base_type skip-fingerprint-base-types]]
           (#'analyze.db/needs-fingerprint-update-clause true {1 #{:type/URL}})))))

;; Make sure that the above functions are used correctly to determine which Fields get (re-)fingerprinted
(defn- field-was-fingerprinted?! [fingerprint-versions field-properties]
  (let [fingerprinted? (atom false)]
    (binding [sync.interface/*fingerprint-version->types-that-should-be-re-fingerprinted* fingerprint-versions]
      (mt/with-dynamic-fn-redefs [qp/process-query              (fn process-query
                                                                  [_query rff]
                                                                  (transduce identity (rff :metadata) [[1] [2] [3] [4] [5]]))
                                  sync.fingerprint/save-fingerprints! (fn [rows _]
                                                                        (when (some :fingerprint rows)
                                                                          (reset! fingerprinted? true)))]
        (mt/with-temp [:model/Table table {}
                       :model/Field _     (assoc field-properties :table_id (u/the-id table))]
          [(sync.fingerprint/fingerprint-table! table)
           @fingerprinted?])))))

(def ^:private default-stat-map
  {:no-data-fingerprints 0, :failed-fingerprints 0, :updated-fingerprints 0, :fingerprints-attempted 0})

(def ^:private one-updated-map
  (merge default-stat-map {:updated-fingerprints 1, :fingerprints-attempted 1}))

(deftest fingerprint-table!-limits-fields-per-table-test
  (testing "fingerprints up to fingerprint-max-fields-per-table fields and skips the rest (avoids OOM on very wide tables)"
    (let [saved (atom 0)]
      (binding [sync.interface/*fingerprint-version->types-that-should-be-re-fingerprinted* {2 #{:type/Float}}]
        (mt/with-dynamic-fn-redefs [qp/process-query                   (fn [_query rff]
                                                                         (transduce identity (rff :metadata) [[1 1] [2 2] [3 3] [4 4] [5 5]]))
                                    sync.fingerprint/save-fingerprints! (fn [rows _] (swap! saved + (count (filter :fingerprint rows))))]
          (mt/with-temp [:model/Table table {}
                         :model/Field _ {:table_id (u/the-id table) :base_type :type/Decimal :fingerprint_version 1 :active true}
                         :model/Field _ {:table_id (u/the-id table) :base_type :type/Decimal :fingerprint_version 1 :active true}]
            (testing "limit of 1 -> only the first eligible field is fingerprinted, the rest skipped"
              (reset! saved 0)
              (mt/with-temporary-setting-values [fingerprint-max-fields-per-table 1]
                (sync.fingerprint/fingerprint-table! table)
                (is (= 1 @saved))))
            (testing "limit above the field count -> all eligible fields are fingerprinted"
              (reset! saved 0)
              (mt/with-temporary-setting-values [fingerprint-max-fields-per-table 10000]
                (sync.fingerprint/fingerprint-table! table)
                (is (= 2 @saved))))))))))

(deftest  fingerprint-table!-test
  (testing "field is a substype of newer fingerprint version"
    (is (= [one-updated-map true]
           (field-was-fingerprinted?!
            {2 #{:type/Float}}
            {:base_type :type/Decimal, :fingerprint_version 1})))))

(deftest fingerprint-table!-test-2
  (testing "field is a substype of newer fingerprint version, but it is a subtype of :type/Structured"
    (doseq [base-type (descendants :type/Structured)]
      (is (= [default-stat-map false]
             (field-was-fingerprinted?!
              {2 #{:type/Structured}}
              {:base_type base-type, :fingerprint_version 1}))))))

(deftest fingerprint-table!-test-3
  (testing "field is *not* a subtype of newer fingerprint version"
    (is (= [default-stat-map false]
           (field-was-fingerprinted?!
            {2 #{:type/Text}}
            {:base_type :type/Decimal, :fingerprint_version 1})))))

(deftest fingerprint-table!-test-4
  (testing "Field is a subtype of one of several types for newer fingerprint version"
    (is (= [one-updated-map true]
           (field-was-fingerprinted?!
            {2 #{:type/Float :type/Text}}
            {:base_type :type/Decimal, :fingerprint_version 1})))))

(deftest fingerprint-table!-test-5
  (testing "Field has same version as latest fingerprint version"
    (is (= [default-stat-map false]
           (field-was-fingerprinted?!
            {1 #{:type/Float}}
            {:base_type :type/Decimal, :fingerprint_version 1})))))

(deftest fingerprint-table!-test-6
  (testing "field has newer version than latest fingerprint version (should never happen)"
    (is (= [default-stat-map false]
           (field-was-fingerprinted?!
            {1 #{:type/Float}}
            {:base_type :type/Decimal, :fingerprint_version 2})))))

(deftest fingerprint-table!-test-7
  (testing "field has same exact type as newer fingerprint version"
    (is (= [one-updated-map true]
           (field-was-fingerprinted?!
            {2 #{:type/Float}}
            {:base_type :type/Float, :fingerprint_version 1})))))

(deftest fingerprint-table!-test-8
  (testing "field is parent type of newer fingerprint version type"
    (is (= [default-stat-map false]
           (field-was-fingerprinted?!
            {2 #{:type/Decimal}}
            {:base_type :type/Float, :fingerprint_version 1})))))

(deftest fingerprint-table!-test-9
  (testing "several new fingerprint versions exist"
    (is (= [one-updated-map true]
           (field-was-fingerprinted?!
            {2 #{:type/Float}
             3 #{:type/Text}}
            {:base_type :type/Decimal, :fingerprint_version 1})))))

(deftest fingerprint-table!-test-10
  (is (= [one-updated-map true]
         (field-was-fingerprinted?!
          {2 #{:type/Text}
           3 #{:type/Float}}
          {:base_type :type/Decimal, :fingerprint_version 1}))))

(deftest fingerprint-table!-test-11
  (testing "field is sensitive"
    (is (= [default-stat-map false]
           (field-was-fingerprinted?!
            {1 #{:type/Text}}
            {:base_type :type/Text, :fingerprint_version 1, :visibility_type :sensitive})))))

(deftest fingerprint-table!-test-12
  (testing "field is refingerprinted"
    (testing "not fingerprinted because fingerprint version is up to date"
      (is (= [default-stat-map false]
             (field-was-fingerprinted?!
              {1 #{:type/Text}}
              {:base_type :type/Text, :fingerprint_version 1}))))))

(deftest fingerprint-table!-test-13
  (testing "field is refingerprinted"
    (testing "not fingerprinted because fingerprint version is up to date"
      (is (= [default-stat-map false]
             (field-was-fingerprinted?!
              {1 #{:type/Text}}
              {:base_type :type/Text, :fingerprint_version 1}))))))

(deftest fingerprint-fields!-test
  (testing "the `fingerprint!` function is correctly updating the correct columns of Field"
    (mt/with-temp [:model/Field field {:base_type           :type/Integer
                                       :table_id            (data/id :venues)
                                       :fingerprint         nil
                                       :fingerprint_version 1
                                       :last_analyzed       #t "2017-08-09T00:00:00"}]
      (binding [sync.interface/*latest-fingerprint-version* 3]
        ;; fingerprinters/fingerprinter is a multimethod, so we can't use with-dynamic-fn-redefs
        (with-redefs [qp/process-query             (fn [_query rff]
                                                     (transduce identity (rff :metadata) [[1] [2] [3] [4] [5]]))
                      fingerprinters/fingerprinter (constantly (fingerprinters/constant-fingerprinter {:global {:distinct-count 5, :nil% 0.0}}))]
          (is (= {:no-data-fingerprints   0
                  :failed-fingerprints    0
                  :updated-fingerprints   1
                  :fingerprints-attempted 1}
                 (#'sync.fingerprint/fingerprint-fields! (t2/select-one :model/Table :id (data/id :venues)) [field])))
          (is (= {:fingerprint         {:global {:distinct-count 5, :nil% 0.0}}
                  :fingerprint_version 3
                  :last_analyzed       nil}
                 (into {} (t2/select-one [:model/Field :fingerprint :fingerprint_version :last_analyzed] :id (u/the-id field))))))))))

(deftest ^:mb/driver-tests fingerprint-failure-test
  (testing "if fingerprinting fails, the exception should be caught and included in the stats map"
    (mt/test-drivers (mt/normal-drivers)
      (let [mock-ex (Exception. "expected")]
        (with-redefs [sync.fingerprint/sample-fingerprints (fn [_ _ _] (throw mock-ex))
                      sync.fingerprint/*refingerprint?* true]
          (is (= (assoc (sync.fingerprint/empty-stats-map 0)
                        :throwable mock-ex)
                 (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (data/id :venues))))))))))

(deftest ^:mb/driver-tests fingerprint-test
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

(deftest fingerprinting-test
  (testing "fingerprinting truncates text fields (see #13288)"
    (doseq [size [4 8 10]]
      (let [table (t2/select-one :model/Table :id (mt/id :categories))
            field (t2/select-one :model/Field :id (mt/id :categories :name))]
        (binding [sync.fingerprint/*truncation-size* size]
          (is (=? {:updated-fingerprints 1}
                  (#'sync.fingerprint/fingerprint-fields! table [field])))
          (let [field' (t2/select-one [:model/Field :fingerprint] :id (u/id field))
                fingerprinted-size (get-in field' [:fingerprint :type :type/Text :average-length])]
            (is fingerprinted-size)
            (is (<= fingerprinted-size size))))))))

(deftest ^:mb/driver-tests refingerprint-fields-for-db!-test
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

(defn- fingerprint-version-after-failure!
  "Create a fresh text Field at fingerprint_version 0 (eligible for fingerprinting up to version 5), run
  `fingerprint-table!` with the sample/fingerprint step failing as configured, and return the Field's
  `fingerprint_version` afterwards. A version of 0 means the Field will be re-selected and retried on the next
  sync; a version of 5 (the bound latest) means fingerprinting gave up and will not retry."
  [redefs]
  (mt/with-temp [:model/Table table {:db_id (mt/id)}
                 :model/Field field {:table_id            (u/the-id table)
                                     :active              true
                                     :base_type           :type/Text
                                     :fingerprint         nil
                                     :fingerprint_version 0}]
    (binding [sync.interface/*latest-fingerprint-version*                                 5
              sync.interface/*fingerprint-version->types-that-should-be-re-fingerprinted* {5 #{:type/Text}}]
      (with-redefs-fn redefs
        (fn [] (sync.fingerprint/fingerprint-table! table))))
    (t2/select-one-fn :fingerprint_version :model/Field :id (u/the-id field))))

(defn- table-error-redefs
  "Sampling query throws `ex` — exercises the whole-table failure path in `fingerprint-table!`."
  [ex]
  {#'qp/process-query (fn [& _] (throw ex))})

(def ^:private field-error-redefs
  "Query returns rows but each Field's fingerprinter yields a Throwable — exercises the per-field failure path in
  `sample-fingerprints`."
  {#'qp/process-query             (fn [_query rff] (transduce identity (rff :metadata) [["a"] ["b"]]))
   #'fingerprinters/fingerprinter (constantly (fingerprinters/constant-fingerprinter (ex-info "fingerprinter boom" {})))})

(deftest retry-loop-on-failed-fingerprint-test
  (testing "GHY-3695: a Field whose fingerprint reliably fails must not be re-attempted on every sync"
    (testing "transient connection errors leave fingerprint_version untouched so the next sync retries"
      (is (= 0 (fingerprint-version-after-failure! (table-error-redefs (ConnectException. "connection refused")))))
      (is (= 0 (fingerprint-version-after-failure! (table-error-redefs (CannotAcquireResourceException. "pool exhausted"))))))
    (testing "query timeouts give up — a slow view stays slow, retrying just leaks another long query (GHY-3266)"
      (is (= 5 (fingerprint-version-after-failure! (table-error-redefs (SQLTimeoutException. "query timed out"))))))
    (testing "other query errors (permission denied, bad SQL, unsupported type) give up"
      (is (= 5 (fingerprint-version-after-failure! (table-error-redefs (SQLException. "permission denied"))))))
    (testing "per-field fingerprinter errors (unsupported coercion/dispatch) give up"
      (is (= 5 (fingerprint-version-after-failure! field-error-redefs))))))

(deftest ^:mb/driver-tests abandon-failed-fingerprint-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "fingerprinting stops after the first table if we can't connect to the db"
      (let [tables-fingerprinted (atom 0)]
        (with-redefs [sync.fingerprint/sample-fingerprints (fn [_database _table _fields]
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
  [_database _table fields]
  {:rows  (mapv #(assoc (sync.fingerprint/incomplete-analysis-kvs) :id (:id %) :fingerprint stub-fingerprint) fields)
   :stats (assoc (sync.fingerprint/empty-stats-map (count fields)) :updated-fingerprints (count fields))})

(defn- fingerprint-db!
  [database]
  (sync.fingerprint/fingerprint-fields-for-db! database (constantly nil)))

(deftest ^:mb/driver-tests fingerprint-statement-count-test
  (mt/test-driver :h2
    (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints stub-sample-fingerprints]
      (testing "fingerprinting issues as many statements for 16 Tables as for 4"
        (testing "on first analysis"
          (let [[small large] (analyze.tu/statement-counts-by-tables (constantly {:fingerprint_version 0}) (constantly nil) fingerprint-db!)]
            (is (= small large))))
        (testing "when nothing needs fingerprinting"
          (let [[small large] (analyze.tu/statement-counts-by-tables (constantly {:fingerprint_version 0}) fingerprint-db! fingerprint-db!)]
            (is (= small large))))))))

(deftest ^:mb/driver-tests fingerprint-save-failure-is-isolated-per-table-test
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

(deftest ^:mb/driver-tests fingerprint-sample-failure-is-isolated-per-table-test
  (mt/test-driver :h2
    (testing "when sampling one Table fails with a query error, the other Tables are still fingerprinted"
      (mt/with-temp [:model/Database db      {:engine :h2}
                     :model/Table    missing {:db_id (u/the-id db) :name "MISSING"}
                     :model/Table    good    {:db_id (u/the-id db) :name "GOOD"}
                     :model/Field    gone-fd {:table_id (u/the-id missing) :base_type :type/Text :fingerprint_version 0}
                     :model/Field    good-fd {:table_id (u/the-id good) :base_type :type/Text :fingerprint_version 0}]
        (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints
                                    (fn [database table fields]
                                      (if (= (u/the-id table) (u/the-id missing))
                                        (throw (SQLException. "table does not exist"))
                                        (stub-sample-fingerprints database table fields)))]
          (is (= {:no-data-fingerprints 0, :failed-fingerprints 1, :updated-fingerprints 1, :fingerprints-attempted 1}
                 (fingerprint-db! (driver.u/lib-database (u/the-id db)))))
          (is (= stub-fingerprint (t2/select-one-fn :fingerprint :model/Field :id (u/the-id good-fd))))
          (testing "and the Fields of the failed Table are not retried on every sync"
            (is (=? {:fingerprint         nil
                     :fingerprint_version sync.interface/*latest-fingerprint-version*}
                    (t2/select-one [:model/Field :fingerprint :fingerprint_version] :id (u/the-id gone-fd))))))))))

(deftest ^:mb/driver-tests fingerprint-save-error-is-not-retried-per-table-test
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

(deftest fingerprint-records-its-origin-test
  (testing "a fingerprint that sync saves records its origin"
    (mt/with-temp-copy-of-db
      (testing "(venues has 100 rows, so an estimate of 7 cannot be the number of rows the sample read)"
        (let [mp (mt/metadata-provider)]
          (is (= [[100]] (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                             (lib/aggregate (lib/count))
                             qp/process-query
                             mt/rows)))))
      ;; the copy holds the origins that the load of test-data wrote, so clear them first
      (t2/update! :model/Field {:table_id (mt/id :venues)} {:fingerprint_origin nil})
      (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 7})
      (mt/with-clock #t "2026-01-01T21:04:05-06:00[America/Chicago]"
        (binding [sync.fingerprint/*refingerprint?* true]
          (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (mt/id :venues)))))
      (let [origin (get (field/fingerprint-origins [(mt/id :venues :name)]) (mt/id :venues :name))]
        (testing "a sample read with table-rows-sample, whose method sync cannot know"
          (is (=? {:source :sample, :method :unspecified} origin)))
        (testing "with the row count estimate of the Table at that time"
          (is (= 7 (:row-count origin))))
        (testing "and the time, in UTC on a clock in another zone"
          (is (= "2026-01-02T03:04:05Z" (:collected-at origin))))))))

(driver/register! ::catalog, :parent :h2)

(defmethod driver/database-supports? [::catalog :table-statistics]
  [driver _feature _database]
  (= driver ::catalog))

(def ^:private catalog-calls
  "The options of the calls of the `::catalog` driver's `table-statistics`."
  (atom []))

(def ^:private catalog-answer
  "The function of the fields given to the `::catalog` driver's `table-statistics` that gives its answer, or throws."
  (atom (constantly {})))

(defmethod driver/table-statistics ::catalog
  [_driver _database _table fields opts]
  (swap! catalog-calls conj opts)
  (@catalog-answer fields))

(driver/register! ::catalog-child, :parent ::catalog)

(defmethod driver/database-supports? [::catalog-child :table-statistics]
  [driver _feature _database]
  (= driver ::catalog-child))

;; inherits the method and the `(= driver ::catalog)` declaration, which is false for it
(driver/register! ::catalog-undeclared-child, :parent ::catalog)

(defn- answer-for
  "An answer of `table-statistics` that gives `field-answer` for the fields whose name is in `field-names`, and
  `other-answer`, when given, for the others."
  [field-names field-answer & [other-answer]]
  (fn [fields]
    {:fields (into {}
                   (keep (fn [{:keys [id name]}]
                           (when-let [answer (if (contains? field-names name) field-answer other-answer)]
                             [id answer])))
                   fields)}))

(def ^:private name-answer
  {:fingerprint {:global {:distinct-count 9999}}
   :origin      {:source :catalog :kind :sampled :collected-at "2026-11-23T02:10:00Z"}})

(def ^:private bad-field-answer
  {:fingerprint {:global {:nil% 2.0}}
   :origin      {:source :catalog :kind :exact}})

(defn- failing-answer [_fields]
  (throw (ex-info "no catalog" {})))

(defn- slow-answer [fields]
  (Thread/sleep 3000)
  ((answer-for #{"NAME"} name-answer) fields))

(defn- fingerprint-in-one-run!
  "Fingerprint `venues` and `checkins` of a copy of test-data whose engine is `driver`, `::catalog` by default, in one
  run, after writing a marker fingerprint, a distinct count of 12345, on `venues.name`. The catalog gives
  `(answer fields)`. Returns the fingerprint and origin of the Fields of `venues` by name, and `:off?`, whether the
  catalog is turned off at the end of the run. `prepare!`, when given, is called before the run."
  [{:keys [driver answer prepare!] :or {driver ::catalog answer (constantly {})}}]
  (reset! catalog-calls [])
  (reset! catalog-answer answer)
  (mt/with-temp-copy-of-db
    (t2/update! :model/Database :id (mt/id) {:engine driver})
    (t2/update! :model/Field :id (mt/id :venues :name) {:fingerprint        {:global {:distinct-count 12345}}
                                                        :fingerprint_origin nil})
    (when prepare!
      (prepare!))
    (fingerprint-run/do-with-run
     (fn []
       (binding [sync.fingerprint/*refingerprint?* true]
         (doseq [table-key [:venues :checkins]]
           (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (mt/id table-key)))))
       (assoc (into {}
                    (map (juxt :name identity))
                    (field/with-fingerprint-origins
                      (t2/select [:model/Field :id :name :fingerprint] :table_id (mt/id :venues))))
              :off? (fingerprint-run/off? :catalog (mt/id)))))))

(defn- fingerprint-pass!
  "Run the database-level fingerprint pass on the current database."
  []
  (sync.fingerprint/fingerprint-fields-for-db! (driver.u/lib-database (mt/id)) (constantly nil)))

(deftest catalog-statistics-fill-fingerprint-parts-test
  (mt/test-driver :h2
    (testing "a part of a fingerprint that the catalog knows comes from the catalog, the rest from the sample"
      (let [{{:keys [fingerprint fingerprint_origin]} "NAME"} (fingerprint-in-one-run!
                                                               {:answer (answer-for #{"NAME"} name-answer)})]
        (is (= 9999 (get-in fingerprint [:global :distinct-count])))
        (is (some? (get-in fingerprint [:global :nil%])))
        (is (some? (get-in fingerprint [:type :type/Text])))
        (testing "with the origin of each part from the catalog"
          (is (=? {:source :sample
                   :parts  [{:part "global.distinct-count" :source :catalog :kind :sampled
                             :collected-at "2026-11-23T02:10:00Z"}]}
                  fingerprint_origin)))
        (testing "asked at the cost of catalog reads only, for the fingerprint"
          (is (= [{:max-cost :metadata :want #{:fingerprint}}] (distinct @catalog-calls))))))
    (testing "a driver without the feature: the fingerprint is the sample's"
      (let [{{:keys [fingerprint fingerprint_origin]} "NAME"} (fingerprint-in-one-run! {:driver :h2})]
        (is (= 100 (get-in fingerprint [:global :distinct-count])))
        (is (nil? (:parts fingerprint_origin)))))
    (testing "a field answer of a wrong shape is dropped, and the others are used"
      (let [{{:keys [fingerprint]} "NAME"} (fingerprint-in-one-run!
                                            {:answer (answer-for #{"NAME"} name-answer bad-field-answer)})]
        (is (= 9999 (get-in fingerprint [:global :distinct-count])))))
    (testing "a field answer without an origin is dropped, and the field gets the sample's fingerprint"
      (let [{{:keys [fingerprint fingerprint_origin]} "NAME"} (fingerprint-in-one-run!
                                                               {:answer (answer-for #{"NAME"}
                                                                                    (dissoc name-answer :origin))})]
        (is (= 100 (get-in fingerprint [:global :distinct-count])))
        (is (nil? (:parts fingerprint_origin)))))))

(deftest catalog-statistics-are-a-catalog-read-test
  (mt/test-driver :h2
    (testing "the catalog statistics call is counted with the other catalog reads"
      (mt/with-prometheus-system! [_ system]
        (fingerprint-in-one-run! {:answer (answer-for #{"NAME"} name-answer)})
        (is (= 2.0 (mt/metric-value system :metabase-sync/catalog-reads
                                    {:driver "catalog" :read "table-statistics"})))))))

(deftest catalog-statistics-read-the-database-once-per-pass-test
  (mt/test-driver :h2
    (testing "the database-level pass gives the catalog call its Database, and does not read it again for each table"
      (reset! catalog-answer (answer-for #{"NAME"} name-answer))
      (mt/with-temp-copy-of-db
        (t2/update! :model/Database :id (mt/id) {:engine ::catalog})
        (t2/update! :model/Field {:table_id [:in [(mt/id :venues) (mt/id :checkins)]]}
                    {:fingerprint nil :fingerprint_version 0 :last_analyzed nil})
        (let [reads    (atom 0)
              database (driver.u/lib-database (mt/id))
              orig     (mt/original-fn #'driver.u/lib-database)]
          (mt/with-dynamic-fn-redefs [driver.u/lib-database (fn [& args] (swap! reads inc) (apply orig args))]
            (sync.fingerprint/fingerprint-fields-for-db! database (constantly nil)))
          (is (= 9999 (get-in (t2/select-one-fn :fingerprint :model/Field :id (mt/id :venues :name))
                              [:global :distinct-count])))
          (is (zero? @reads)))))))

(def ^:private sample-fingerprint
  {:global {:distinct-count 40 :nil% 0.1}
   :type   {:type/Number {:min 5.0 :max 10.0 :avg 7.0}}})

(defn- merge-catalog
  [catalog-fingerprint kind]
  (#'sync.fingerprint/with-catalog-parts sample-fingerprint {:source :sample}
                                         {:fingerprint catalog-fingerprint
                                          :origin      {:source :catalog :kind kind}}))

(deftest ^:parallel with-catalog-parts-test
  (testing "the catalog's distinct count and nil fraction describe the whole table, so they replace the sample's"
    (let [[fingerprint origin] (merge-catalog {:global {:distinct-count 51 :nil% 0.2}} :sampled)]
      (is (= {:distinct-count 51 :nil% 0.2} (:global fingerprint)))
      (is (= #{"global.distinct-count" "global.nil%"} (set (map :part (:parts origin)))))))
  (testing "a distinct count that is not exact and is lower than the sample's keeps the sample's, and its origin"
    (is (= [sample-fingerprint {:source :sample}] (merge-catalog {:global {:distinct-count 5}} :sampled))))
  (testing "an exact distinct count replaces the sample's"
    (is (= 5 (get-in (first (merge-catalog {:global {:distinct-count 5}} :exact)) [:global :distinct-count]))))
  (doseq [kind [:sampled :exact]]
    (testing (str "a part other than the distinct count and the nil fraction, from a " kind " catalog, is not used")
      (is (= [sample-fingerprint {:source :sample}]
             (merge-catalog {:type {:type/Number {:min 1.0 :max 8.0 :avg 3.0}}} kind)))
      (is (= ["global.distinct-count"]
             (map :part (:parts (second (merge-catalog {:global {:distinct-count 51}
                                                        :type   {:type/Number {:min 1.0}}}
                                                       kind))))))))
  (testing "a nil in the answer is no value"
    (is (= sample-fingerprint (first (merge-catalog {:global {:nil% nil}} :exact)))))
  (testing "a catalog origin that the stored origin's schema does not accept gives the sample's, since the stored
           origin would read back as nil"
    (doseq [collected-at ["2026-01-01T00:00Z" "2026-13-01T00:00:00Z"]]
      (is (= [sample-fingerprint {:source :sample}]
             (#'sync.fingerprint/with-catalog-parts sample-fingerprint {:source :sample}
                                                    {:fingerprint {:global {:distinct-count 51}}
                                                     :origin      {:source :catalog :kind :exact
                                                                   :collected-at collected-at}})))))
  (testing "a field the sample has no rows for is not changed"
    (let [no-data {:global {:distinct-count 0 :nil% nil}}]
      (is (= [no-data {:source :sample}]
             (#'sync.fingerprint/with-catalog-parts no-data {:source :sample}
                                                    {:fingerprint {:global {:distinct-count 51}}
                                                     :origin      {:source :catalog :kind :exact}}))))))

(deftest ^:parallel with-catalog-parts-keeps-a-nil-fraction-that-the-sample-contradicts-test
  (testing "control: a nil fraction between 0 and 1 replaces the sample's"
    (is (= 0.3 (get-in (first (merge-catalog {:global {:nil% 0.3}} :sampled)) [:global :nil%]))))
  (testing "a sampled nil fraction of 0, where the sample saw NULLs, keeps the sample's"
    (is (= [sample-fingerprint {:source :sample}] (merge-catalog {:global {:nil% 0.0}} :sampled))))
  (testing "a sampled nil fraction of 1, where the sample saw values, keeps the sample's"
    (is (= [sample-fingerprint {:source :sample}] (merge-catalog {:global {:nil% 1.0}} :estimate))))
  (testing "an exact nil fraction replaces the sample's"
    (is (= 0.0 (get-in (first (merge-catalog {:global {:nil% 0.0}} :exact)) [:global :nil%])))))

(deftest ^:parallel with-catalog-parts-does-not-use-a-distinct-count-of-0-test
  (testing "control: a positive count is used, and recorded as a catalog part"
    (is (= ["global.distinct-count"]
           (map :part (:parts (second (merge-catalog {:global {:distinct-count 50}} :sampled)))))))
  (doseq [kind [:sampled :exact]]
    (testing (str "a count of 0 from a " kind " catalog changes neither the fingerprint nor the origin")
      (is (= [sample-fingerprint {:source :sample}] (merge-catalog {:global {:distinct-count 0}} kind))))))

(deftest ^:parallel with-catalog-parts-checks-the-merged-fingerprint-test
  (testing "a merged fingerprint whose nil fraction is not a fraction gives the sample's"
    (is (= [sample-fingerprint {:source :sample}] (merge-catalog {:global {:nil% 2.0}} :exact)))))

(deftest catalog-that-fails-is-asked-once-in-a-run-test
  (mt/test-driver :h2
    (testing "a catalog that fails is not asked again for its database in the same run"
      (is (:off? (fingerprint-in-one-run! {:answer failing-answer})))
      (is (= 1 (count @catalog-calls))))))

(deftest catalog-that-takes-too-long-is-asked-once-in-a-run-test
  (mt/test-driver :h2
    (testing "a catalog that takes longer than the time limit is not asked again for its database in the same run"
      (mt/with-temporary-setting-values [fingerprint-driver-timeout-seconds 1]
        (is (:off? (fingerprint-in-one-run! {:answer slow-answer}))))
      (is (= 1 (count @catalog-calls))))))

(deftest catalog-that-fails-or-is-slow-still-gives-a-new-sample-fingerprint-test
  (mt/test-driver :h2
    (mt/with-temporary-setting-values [fingerprint-driver-timeout-seconds 1]
      (doseq [[description answer] [["failing" failing-answer] ["slow" slow-answer]]]
        (testing (str "a " description " catalog: the marker fingerprint is replaced by the sample's, with the sample's
                      origin")
          (let [{:keys [fingerprint fingerprint_origin]} (get (fingerprint-in-one-run! {:answer answer}) "NAME")]
            (is (= 100 (get-in fingerprint [:global :distinct-count])))
            (is (=? {:source :sample} fingerprint_origin))
            (is (nil? (:parts fingerprint_origin)))))))))

(deftest catalog-answer-of-a-wrong-shape-as-a-whole-turns-the-catalog-off-test
  (mt/test-driver :h2
    (doseq [answer [[:not-a-map] {:fields [:not-a-map]}]]
      (testing (str "an answer of " (pr-str answer) " gives the sample's fingerprint, and the catalog is not asked again
                    in the run")
        (let [{:strs [NAME] :keys [off?]} (fingerprint-in-one-run! {:answer (constantly answer)})]
          (is (= 100 (get-in NAME [:fingerprint :global :distinct-count])))
          (is (nil? (get-in NAME [:fingerprint_origin :parts])))
          (is (true? off?))
          (is (= 1 (count @catalog-calls))))))))

(deftest catalog-answer-checks-only-the-fields-test
  (mt/test-driver :h2
    (testing "a row count of a wrong shape, which sync does not ask for, neither drops the fields nor turns the catalog
             off"
      (mt/with-log-messages-for-level [messages [metabase.sync.analyze.fingerprint :warn]]
        (let [{:strs [NAME] :keys [off?]} (fingerprint-in-one-run!
                                           {:answer #(assoc ((answer-for #{"NAME"} name-answer) %) :row-count -1)})]
          (is (= 9999 (get-in NAME [:fingerprint :global :distinct-count])))
          (is (false? off?))
          (is (empty? (messages))))))
    (testing "an answer of a row count alone, with no fields, gives the sample's fingerprint and leaves the catalog on"
      (let [{:strs [NAME] :keys [off?]} (fingerprint-in-one-run! {:answer (constantly {:row-count -1})})]
        (is (= 100 (get-in NAME [:fingerprint :global :distinct-count])))
        (is (false? off?))))))

(deftest catalog-error-leaves-fields-for-the-next-pass-test
  (mt/test-driver :h2
    (doseq [[description throwable] [["an Error" (AssertionError. "a bug in the driver")]
                                     ["an interrupt" (InterruptedException. "interrupted")]]]
      (testing (str description " in the catalog call leaves the table's Fields for the next pass to fingerprint")
        (mt/with-temp-copy-of-db
          (t2/update! :model/Database :id (mt/id) {:engine ::catalog})
          (t2/update! :model/Field {:table_id (mt/id :venues)}
                      {:fingerprint nil :fingerprint_version 0 :last_analyzed nil})
          (reset! catalog-answer (fn [_fields] (throw throwable)))
          (fingerprint-pass!)
          (reset! catalog-answer (answer-for #{"NAME"} name-answer))
          (fingerprint-pass!)
          (is (= 9999 (get-in (t2/select-one-fn :fingerprint :model/Field :id (mt/id :venues :name))
                              [:global :distinct-count]))))))
    (testing "a transient failure in the catalog call keeps the sample's fingerprint"
      (mt/with-temp-copy-of-db
        (t2/update! :model/Database :id (mt/id) {:engine ::catalog})
        (t2/update! :model/Field {:table_id (mt/id :venues)}
                    {:fingerprint nil :fingerprint_version 0 :last_analyzed nil})
        (reset! catalog-answer (fn [_fields] (throw (ConnectException. "no route to the warehouse"))))
        (fingerprint-pass!)
        (is (= 100 (get-in (t2/select-one-fn :fingerprint :model/Field :id (mt/id :venues :name))
                           [:global :distinct-count])))))))

(deftest catalog-collected-at-the-stored-origin-refuses-is-logged-test
  (mt/test-driver :h2
    (let [collected-at-warnings (fn [messages]
                                  (filter #(re-find #"collected-at" (:message %)) messages))]
      (testing "control: a :collected-at with seconds is merged"
        (mt/with-log-messages-for-level [messages [metabase.sync.analyze.fingerprint :warn]]
          (is (= 9999 (get-in (fingerprint-in-one-run! {:answer (answer-for #{"NAME"} name-answer)})
                              ["NAME" :fingerprint :global :distinct-count])))
          (is (empty? (collected-at-warnings (messages))))))
      (testing "a :collected-at at a whole minute, which the stored origin does not accept, is refused with a warning
               at the driver's answer, and the field keeps the sample's fingerprint"
        (mt/with-log-messages-for-level [messages [metabase.sync.analyze.fingerprint :warn]]
          (is (= 100 (get-in (fingerprint-in-one-run!
                              {:answer (answer-for #{"NAME"} (assoc-in name-answer [:origin :collected-at]
                                                                       "2026-11-23T02:10Z"))})
                             ["NAME" :fingerprint :global :distinct-count])))
          (is (=? [{:level :warn}] (collected-at-warnings (messages)))))))))

(deftest catalog-answer-with-a-key-the-schema-does-not-name-is-not-used-test
  (mt/test-driver :h2
    (testing "control: the field's answer is used"
      (is (= ["global.distinct-count"]
             (map :part (get-in (fingerprint-in-one-run! {:answer (answer-for #{"NAME"} name-answer)})
                                ["NAME" :fingerprint_origin :parts])))))
    (testing "an answer whose origin has a key that the closed schema does not name is not used"
      (let [answer (assoc-in name-answer [:origin :debug] {:values ["a value of the column"]})
            field  (get (fingerprint-in-one-run! {:answer (answer-for #{"NAME"} answer)}) "NAME")]
        (is (= 100 (get-in field [:fingerprint :global :distinct-count])))
        (is (nil? (get-in field [:fingerprint_origin :parts])))))))

(deftest catalog-answer-with-another-fingerprint-part-is-not-used-test
  (mt/test-driver :h2
    (testing "an answer with a fingerprint part other than the distinct count and the nil fraction, even an exact one,
             is not used"
      (let [answer (-> name-answer
                       (assoc-in [:fingerprint :type :type/Text :average-length] 3.0)
                       (assoc-in [:origin :kind] :exact))
            field  (get (fingerprint-in-one-run! {:answer (answer-for #{"NAME"} answer)}) "NAME")]
        (is (= 100 (get-in field [:fingerprint :global :distinct-count])))
        (is (not= 3.0 (get-in field [:fingerprint :type :type/Text :average-length])))
        (is (nil? (get-in field [:fingerprint_origin :parts])))))))

(deftest catalog-does-not-give-a-primary-key-a-fingerprint-test
  (mt/test-driver :h2
    (let [fields (fingerprint-in-one-run!
                  {:answer   (answer-for #{"ID" "NAME"} {:fingerprint {:global {:distinct-count 9999 :nil% 0.0}}
                                                         :origin      (:origin name-answer)})
                   ;; a column `ID` on its first analysis, which the fingerprinter takes for a PK
                   :prepare! #(t2/update! :model/Field :id (mt/id :venues :id)
                                          {:semantic_type nil :last_analyzed nil :fingerprint nil
                                           :fingerprint_origin nil})})]
      (testing "control: a field with a fingerprint from rows gets the catalog's distinct count"
        (is (= 9999 (get-in fields ["NAME" :fingerprint :global :distinct-count]))))
      (testing "premise: the primary key was fingerprinted"
        (is (=? {:source :sample} (get-in fields ["ID" :fingerprint_origin]))))
      (testing "a primary key, whose fingerprint is nil by design, keeps no fingerprint and no catalog parts"
        (is (nil? (get-in fields ["ID" :fingerprint])))
        (is (nil? (get-in fields ["ID" :fingerprint_origin :parts])))))))

(defn- failing-calls-in
  "How many times `thunk`, run on a copy of test-data whose engine is `::catalog` with a catalog that fails, asks the
  catalog."
  [thunk]
  (reset! catalog-calls [])
  (reset! catalog-answer failing-answer)
  (mt/with-temp-copy-of-db
    (t2/update! :model/Database :id (mt/id) {:engine ::catalog})
    (thunk))
  (count @catalog-calls))

(deftest fingerprint-passes-are-one-run-test
  (mt/test-driver :h2
    (testing "the database-level fingerprint pass asks a failing catalog once, over all the tables of the database"
      (is (= 1 (failing-calls-in #(binding [sync.fingerprint/*refingerprint?* true]
                                    (fingerprint-pass!))))))
    (testing "the refingerprint pass asks a failing catalog once, over all the tables of the database"
      (is (= 1 (failing-calls-in #(sync.fingerprint/refingerprint-fields-for-db! (driver.u/lib-database (mt/id))
                                                                                 (constantly nil))))))
    (testing "the re-sync of tables that become visible asks a failing catalog once, over the tables"
      (is (= 1 (failing-calls-in
                (fn []
                  (let [tables (t2/select :model/Table :id [:in [(mt/id :venues) (mt/id :checkins)]])]
                    (t2/update! :model/Field {:table_id [:in (map :id tables)]}
                                {:fingerprint nil :fingerprint_version 0 :last_analyzed nil})
                    (.get ^java.util.concurrent.Future (sync.sync/sync-tables-in-background! tables))))))))))

(deftest catalog-is-asked-only-of-a-driver-that-declares-the-feature-test
  (mt/test-driver :h2
    (testing "control: the driver that declares the feature is asked"
      (is (= 9999 (get-in (fingerprint-in-one-run! {:answer (answer-for #{"NAME"} name-answer)})
                          ["NAME" :fingerprint :global :distinct-count]))))
    (testing "a child driver that declares the feature is asked, with the method it inherits"
      (is (= 9999 (get-in (fingerprint-in-one-run! {:driver ::catalog-child
                                                    :answer (answer-for #{"NAME"} name-answer)})
                          ["NAME" :fingerprint :global :distinct-count]))))
    (testing "a child driver that does not declare the feature is not asked"
      (let [{:keys [fingerprint fingerprint_origin]} (get (fingerprint-in-one-run!
                                                           {:driver ::catalog-undeclared-child
                                                            :answer (answer-for #{"NAME"} name-answer)})
                                                          "NAME")]
        (is (= 100 (get-in fingerprint [:global :distinct-count])))
        (is (nil? (:parts fingerprint_origin)))
        (is (empty? @catalog-calls))))))

(defn- field-with-origin
  [table origin]
  {:table_id (:id table) :fingerprint_origin origin})

(deftest tables-grown-since-fingerprints-test
  (testing "a Table counts as grown when its estimate is at least twice the largest row count of its fingerprints"
    (mt/with-temp [:model/Database db          {}
                   :model/Table    grew        {:db_id (:id db) :estimated_row_count 450}
                   :model/Table    same        {:db_id (:id db) :estimated_row_count 250}
                   :model/Table    unknown     {:db_id (:id db) :estimated_row_count 19999}
                   :model/Table    unknown-big {:db_id (:id db) :estimated_row_count 20000}
                   :model/Table    no-origin   {:db_id (:id db) :estimated_row_count 1000000}
                   :model/Table    gone        {:db_id (:id db) :estimated_row_count nil}
                   :model/Table    pk          {:db_id (:id db) :estimated_row_count 250}
                   :model/Table    tried       {:db_id (:id db) :estimated_row_count 450}
                   :model/Field    _           (field-with-origin grew {:source :sample :row-count 100})
                   :model/Field    _           (field-with-origin grew {:source :sample :row-count 200})
                   :model/Field    _           (field-with-origin same {:source :sample :row-count 100})
                   :model/Field    _           (field-with-origin same {:source :sample :row-count 200})
                   ;; an origin with no row count counts as one from a sample of 10,000 rows
                   :model/Field    _           (field-with-origin unknown {:source :sample :row-count nil})
                   :model/Field    _           (field-with-origin unknown-big {:source :sample})
                   ;; a fingerprint with no origin at all is never sampled again by this rule
                   :model/Field    _           {:table_id (:id no-origin)}
                   :model/Field    _           (field-with-origin gone {:source :sample :row-count 100})
                   ;; a field that sync no longer fingerprints, such as one a classifier made a PK, does not count
                   :model/Field    _           {:table_id (:id pk) :semantic_type :type/PK
                                                :fingerprint_origin {:source :sample :row-count 10}}
                   :model/Field    _           (field-with-origin pk {:source :sample :row-count 200})
                   ;; a failed try to sample it again at 300 rows waits for 600
                   :model/Field    _           (field-with-origin tried
                                                                  {:source :sample :row-count 100 :tried-row-count 300})]
      (let [tables [grew same unknown unknown-big no-origin gone pk tried]
            grown  #(#'sync.fingerprint/tables-grown-since-fingerprints tables 2 %)]
        (is (= #{(:id grew) (:id unknown-big)} (grown nil)))
        (testing "with a cap, only Tables whose fingerprints read fewer rows than the cap"
          (is (= #{(:id grew)} (grown 10000)))
          (is (= #{} (grown 200)))
          (is (= #{(:id grew)} (grown 201))))))))

(driver/register! ::better-sample, :parent :h2)

(defmethod driver/database-supports? [::better-sample :table-random-sample]
  [_driver _feature _database]
  true)

(deftest ^:mb/driver-tests grown-tables-are-fingerprinted-again-by-the-database-pass-test
  (mt/test-driver :h2
    (doseq [[engine expected] [[:h2 #{"GREW"}]
                               [::better-sample #{"GREW" "UNKNOWN"}]]]
      (testing (str "the pass over a Database of " engine " samples again the Tables that grew twice")
        (mt/with-temporary-setting-values [fingerprint-max-fields-per-table 1]
          (mt/with-temp [:model/Database db      {:engine engine}
                         :model/Table    grew    {:db_id (:id db) :name "GREW" :estimated_row_count 200}
                         :model/Table    same    {:db_id (:id db) :name "SAME" :estimated_row_count 150}
                         :model/Table    unknown {:db_id (:id db) :name "UNKNOWN" :estimated_row_count 30000}
                         :model/Field    _       {:table_id (:id grew) :base_type :type/Text
                                                  :fingerprint_version sync.interface/*latest-fingerprint-version*
                                                  :fingerprint_origin {:source :sample :row-count 100}}
                         :model/Field    _       {:table_id (:id same) :base_type :type/Text
                                                  :fingerprint_version sync.interface/*latest-fingerprint-version*
                                                  :fingerprint_origin {:source :sample :row-count 100}}
                         :model/Field    _       {:table_id (:id unknown) :base_type :type/Text
                                                  :fingerprint_version sync.interface/*latest-fingerprint-version*
                                                  :fingerprint_origin {:source :sample :row-count nil}}]
            (let [sampled      (atom #{})
                  reads        (atom 0)
                  read-origins (dynamic-redefs/original-fn #'analyze/fingerprint-origins-of-tables)]
              (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints
                                          (fn [database table fields]
                                            (swap! sampled conj (:name table))
                                            (stub-sample-fingerprints database table fields))
                                          analyze/fingerprint-origins-of-tables
                                          (fn [table-ids]
                                            (swap! reads inc)
                                            (read-origins table-ids))]
                (fingerprint-db! (driver.u/lib-database (:id db))))
              (testing "(the driver without a better sample only for a Table whose fingerprints read all its rows)"
                (is (= expected @sampled)))
              (testing "the origins are read once for the chunk of Tables, not again for each group of it"
                (is (= 1 @reads))))))))))

(deftest grown-table-failed-sample-waits-for-the-next-doubling-test
  (testing "a failed try to sample a grown Table again records its row count, so it is tried again only at twice that"
    (mt/with-temp-copy-of-db
      (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 100})
      (binding [sync.fingerprint/*refingerprint?* true]
        (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (mt/id :venues))))
      (let [fingerprint! #(sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (mt/id :venues)))
            origin       #(get (field/fingerprint-origins [(mt/id :venues :name)]) (mt/id :venues :name))]
        (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 200})
        (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints
                                    (fn [_database _table _fields] (throw (SQLException. "the query timed out")))]
          (is (instance? SQLException (:throwable (fingerprint!)))))
        (is (=? {:row-count 100 :tried-row-count 200} (origin)))
        (testing "not tried again before it doubles from the failed try"
          (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 300})
          (is (zero? (:fingerprints-attempted (fingerprint!)))))
        (testing "tried again once it has"
          (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 400})
          (is (pos? (:updated-fingerprints (fingerprint!))))
          (is (=? {:row-count 400 :tried-row-count (symbol "nil #_\"key is not present.\"")} (origin))))))))

(deftest grown-table-is-fingerprinted-again-test
  (testing "a Table that grew a lot since its fingerprints gets new ones, with its new row count in their origin"
    (mt/with-temp-copy-of-db
      (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 100})
      (binding [sync.fingerprint/*refingerprint?* true]
        (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (mt/id :venues))))
      (let [table        #(t2/select-one :model/Table :id (mt/id :venues))
            fingerprint! #(sync.fingerprint/fingerprint-table! (table))]
        (testing "no new fingerprints while the table has grown less than twice"
          (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 150})
          (is (zero? (:updated-fingerprints (fingerprint!)))))
        (testing "new fingerprints once it has grown twice"
          (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 200})
          (is (pos? (:updated-fingerprints (fingerprint!))))
          (is (= 200 (:row-count (get (field/fingerprint-origins [(mt/id :venues :name)]) (mt/id :venues :name))))))
        (testing "and not again until it doubles from there"
          (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 300})
          (is (zero? (:updated-fingerprints (fingerprint!)))))))))

(defn- stub-resample-fingerprints
  "[[stub-sample-fingerprints]] with the origin that sync saves with each fingerprint of a sample of `table`, which
  records the Table's row count estimate."
  [database table fields]
  (update (stub-sample-fingerprints database table fields) :rows
          (partial mapv #(assoc % :fingerprint_origin (#'sync.fingerprint/sample-origin table {:method :unspecified})))))

(defn- origin-of
  [field-id]
  (get (field/fingerprint-origins [field-id]) field-id))

(defn- fingerprinted-field
  "The columns of a text Field `field-name` of `table`, fingerprinted at the latest version from a sample of
  `row-count` rows."
  [table field-name row-count]
  {:table_id            (:id table)
   :name                field-name
   :base_type           :type/Text
   :fingerprint_version sync.interface/*latest-fingerprint-version*
   :fingerprint_origin  {:source :sample :row-count row-count}})

(defn- text-fingerprint
  [distinct-count average-length]
  {:global {:distinct-count distinct-count :nil% 0.0}
   :type   {:type/Text {:percent-json 0.0 :percent-url 0.0 :percent-email 0.0 :percent-state 0.0
                        :average-length average-length}}})

(defn- list-values-after-a-resample!
  "The row count of the origin and the FieldValues of an untyped text Field for which an admin chose a list and entered
  display values, after its Table doubled and sync sampled it again, with a new average length of `average-length`,
  classified it and updated its FieldValues. With `refingerprint?`, sync sampled it in a refingerprint run."
  [average-length & {:keys [refingerprint?]}]
  (mt/with-temp [:model/Database db    {:engine :h2}
                 :model/Table    table {:db_id (:id db) :name "T" :estimated_row_count 100}
                 :model/Field    field (assoc (fingerprinted-field table "KIND" 100)
                                              :database_type "TEXT"
                                              :fingerprint   (text-fingerprint 3 20.0)
                                              :last_analyzed (java.time.OffsetDateTime/now))]
    (mt/user-http-request :crowberto :put 200 (format "field/%d" (:id field)) {:has_field_values "list"})
    (mt/user-http-request :crowberto :post 200 (format "field/%d/values" (:id field))
                          {:values [["a" "Alpha"] ["b" "Bravo"] ["c" "Charlie"]]})
    (t2/update! :model/Table :id (:id table) {:estimated_row_count 200})
    (let [table (t2/select-one :model/Table :id (:id table))]
      (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints
                                  (fn [database table fields]
                                    (update (stub-resample-fingerprints database table fields) :rows
                                            (partial mapv #(assoc % :fingerprint
                                                                  (text-fingerprint 2000 average-length)))))]
        (binding [sync.fingerprint/*refingerprint?* (boolean refingerprint?)]
          (sync.fingerprint/fingerprint-table! table)))
      (classify/classify-fields! table)
      (sync.field-values/update-field-values-for-table! table))
    {:row-count    (:row-count (origin-of (:id field)))
     :field-values (mapv #(select-keys % [:values :human_readable_values])
                         (t2/select :model/FieldValues :field_id (:id field)))}))

(deftest ^:mb/driver-tests resample-keeps-the-list-values-an-admin-set-up-test
  (mt/test-driver :h2
    (let [admin-values [{:values ["a" "b" "c"] :human_readable_values ["Alpha" "Bravo" "Charlie"]}]]
      (testing "control: a new sample of short text keeps the list values"
        (is (= {:row-count 200 :field-values admin-values} (list-values-after-a-resample! 20.0))))
      (testing "a new sample whose text is longer than 50 characters on average keeps the list values and display values
               that an admin set up"
        (let [{:keys [row-count field-values]} (list-values-after-a-resample! 60.0)]
          (testing "premise: the Field was sampled again"
            (is (= 200 row-count)))
          (is (= admin-values field-values))))
      (testing "a refingerprint run still lets the classifier hide long text, which removes the list values"
        (is (= {:row-count 200 :field-values []} (list-values-after-a-resample! 60.0 :refingerprint? true)))))))

(deftest ^:mb/driver-tests grown-table-is-not-sampled-again-from-the-first-rows-test
  (mt/test-driver :h2
    (mt/with-temp [:model/Database db  {:engine ::better-sample}
                   :model/Table    big {:db_id (:id db) :name "BIG" :estimated_row_count 30000}
                   :model/Field    _   (fingerprinted-field big "A" 10000)]
      (let [sampled (atom 0)
            pass!   (fn [prepare!]
                      (reset! sampled 0)
                      (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints
                                                  (fn [database table fields]
                                                    (swap! sampled inc)
                                                    (stub-sample-fingerprints database table fields))]
                        (fingerprint-run/do-with-run
                         (fn []
                           (prepare!)
                           (fingerprint-db! (driver.u/lib-database (:id db))))))
                      @sampled)]
        (testing "control: with the better sample on, a Table that grew twice since a sample of 10,000 rows is sampled
                 again"
          (is (= 1 (pass! (constantly nil)))))
        (testing "with the better sample off for the run, such a Table is not sampled again, since the sample would read
                 the same first rows"
          (is (zero? (pass! #(fingerprint-run/give-up! :sample big
                                                       "the better sample of an earlier table timed out")))))))))

(deftest ^:mb/driver-tests origin-with-a-huge-row-count-does-not-stop-the-database-pass-test
  (mt/test-driver :h2
    (doseq [row-count [4000000000000000000 5000000000000000000]]
      (testing (str "with an origin of " row-count " rows on one Table, the pass fingerprints a new Field of another")
        (mt/with-temp [:model/Database db        {:engine :h2}
                       :model/Table    huge      {:db_id (:id db) :name "HUGE" :estimated_row_count row-count}
                       :model/Table    other     {:db_id (:id db) :name "OTHER"}
                       :model/Field    _         (fingerprinted-field huge "A" row-count)
                       :model/Field    new-field {:table_id (:id other) :base_type :type/Text :fingerprint_version 0}]
          (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints stub-sample-fingerprints]
            (is (=? {:updated-fingerprints 1} (fingerprint-db! (driver.u/lib-database (:id db))))))
          (is (= stub-fingerprint (t2/select-one-fn :fingerprint :model/Field :id (:id new-field)))))))))

(deftest ^:mb/driver-tests grown-table-whose-new-sample-saves-no-fingerprint-waits-for-the-next-doubling-test
  (mt/test-driver :h2
    (doseq [[description result] [["no rows"
                                   (fn [_fields rff] (let [rf (rff nil)] (rf (rf))))]
                                  ["a failure of the fingerprinter of every Field"
                                   (fn [fields _rff] (mapv (fn [_] (ex-info "the fingerprinter failed" {})) fields))]]]
      (testing (str "a grown Table whose new sample gives " description " is not sampled again at the same estimate")
        (mt/with-temp [:model/Database db {:engine :h2}
                       :model/Table    t  {:db_id (:id db) :name "T" :estimated_row_count 200}
                       :model/Field    _  (fingerprinted-field t "A" 100)
                       :model/Field    _  (fingerprinted-field t "B" 100)]
          (let [samples (atom 0)]
            (mt/with-dynamic-fn-redefs [sample/sample (fn [_database _table fields rff _opts]
                                                        (swap! samples inc)
                                                        {:method :unspecified :result (result fields rff)})]
              (fingerprint-db! (driver.u/lib-database (:id db)))
              (testing "premise: the first pass sampled it"
                (is (= 1 @samples)))
              (fingerprint-db! (driver.u/lib-database (:id db))))
            (is (= 1 @samples))))))))

(deftest ^:mb/driver-tests failed-sample-keeps-an-origin-written-during-the-pass-test
  (mt/test-driver :h2
    (testing "an origin that another writer saves between the failed sample of a Table and the save of its group is
             kept"
      (mt/with-temp [:model/Database db {:engine :h2}
                     :model/Table    table-1 {:db_id (:id db) :name "T1" :estimated_row_count 200}
                     :model/Table    table-2 {:db_id (:id db) :name "T2" :estimated_row_count 200}
                     :model/Field    _  (fingerprinted-field table-1 "A" 100)
                     :model/Field    _  (fingerprinted-field table-2 "B" 100)]
        (let [written {:source :sample :method :unspecified :row-count 200 :collected-at "2026-12-01T00:00:00Z"}
              sampled (atom [])
              groups  (atom [])
              failed  (atom nil)
              group!  (mt/original-fn #'sync.fingerprint/fingerprint-group!)]
          (mt/with-dynamic-fn-redefs [sync.fingerprint/fingerprint-group!
                                      (fn [database acc [group grown] & more]
                                        (swap! groups conj (mapv :name group))
                                        (apply group! database acc [group grown] more))
                                      sync.fingerprint/sample-fingerprints
                                      (fn [database table fields]
                                        (swap! sampled conj (:name table))
                                        (if (= 1 (count @sampled))
                                          (do (reset! failed (first fields))
                                              (throw (SQLException. "permission denied")))
                                          (do (t2/update! :model/Field :id (:id @failed)
                                                          {:fingerprint stub-fingerprint :fingerprint_origin written})
                                              (stub-resample-fingerprints database table fields))))]
            (fingerprint-db! (driver.u/lib-database (:id db))))
          (testing "premise: both Tables were sampled in one group"
            (is (= [["T1" "T2"]] @groups))
            (is (= ["T1" "T2"] @sampled)))
          (is (=? (select-keys written [:row-count :collected-at]) (origin-of (:id @failed)))))))))

(deftest ^:mb/driver-tests failure-of-a-table-that-did-not-grow-records-no-tried-row-count-test
  (mt/test-driver :h2
    (mt/with-temp [:model/Database db {:engine :h2}
                   :model/Table    t  {:db_id (:id db) :name "T" :estimated_row_count 150}
                   :model/Field    _  (fingerprinted-field t "A" 100)
                   :model/Field    b  (assoc (fingerprinted-field t "B" 100) :fingerprint_version 0)]
      (let [sampled      (atom [])
            fingerprint! (fn [sample-fingerprints]
                           (reset! sampled [])
                           (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints
                                                       (fn [database table fields]
                                                         (swap! sampled conj (mapv :name fields))
                                                         (sample-fingerprints database table fields))]
                             (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (:id t))))
                           @sampled)]
        (binding [sync.interface/*fingerprint-version->types-that-should-be-re-fingerprinted*
                  {sync.interface/*latest-fingerprint-version* #{:type/Text}}]
          (testing "premise: the Field of an older fingerprint version is sampled, and the sample fails"
            (is (= [["B"]] (fingerprint! (fn [_database _table _fields] (throw (SQLException. "permission denied"))))))
            (is (= sync.interface/*latest-fingerprint-version*
                   (t2/select-one-fn :fingerprint_version :model/Field :id (:id b))))))
        (testing "the failure of a Table that did not grow records no :tried-row-count"
          (is (=? {:row-count 100 :tried-row-count (symbol "nil #_\"key is not present.\"")} (origin-of (:id b)))))
        (testing "so the Table is sampled again once it has grown twice since its fingerprints"
          (t2/update! :model/Table :id (:id t) {:estimated_row_count 200})
          (is (= [["A" "B"]] (fingerprint! stub-resample-fingerprints))))))))

(deftest ^:mb/driver-tests grown-table-failed-save-records-tried-row-count-test
  (mt/test-driver :h2
    (testing "when saving the new fingerprints of a grown Table fails, the origin records the Table's estimate"
      (mt/with-temp [:model/Database db {:engine :h2}
                     :model/Table    t  {:db_id (:id db) :name "T" :estimated_row_count 200}
                     :model/Field    a  (fingerprinted-field t "A" 100)]
        (let [save! (mt/original-fn #'sync.fingerprint/save-fingerprints!)]
          (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints stub-resample-fingerprints
                                      sync.fingerprint/save-fingerprints!  (fn [rows fields]
                                                                             (when (some :fingerprint rows)
                                                                               (throw (ex-info "save failed" {})))
                                                                             (save! rows fields))]
            (is (=? {:failed-fingerprints 1} (fingerprint-db! (driver.u/lib-database (:id db)))))))
        (is (=? {:row-count 100 :tried-row-count 200} (origin-of (:id a))))))))

(deftest ^:mb/driver-tests grown-table-transient-error-is-tried-again-at-the-next-pass-test
  (mt/test-driver :h2
    (mt/with-temp [:model/Database db {:engine :h2}
                   :model/Table    t  {:db_id (:id db) :name "T" :estimated_row_count 200}
                   :model/Field    a  (fingerprinted-field t "A" 100)]
      (let [sampled (atom 0)]
        (testing "a transient error in the new sample of a grown Table leaves its origin as it was"
          (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints
                                      (fn [_database _table _fields]
                                        (swap! sampled inc)
                                        (throw (ConnectException. "connection refused")))]
            (fingerprint-db! (driver.u/lib-database (:id db))))
          (testing "(premise: the grown Table was sampled)"
            (is (= 1 @sampled)))
          (is (= {:source :sample :row-count 100} (origin-of (:id a)))))
        (testing "and the next pass samples it again, and records the new row count"
          (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints
                                      (fn [database table fields]
                                        (swap! sampled inc)
                                        (stub-resample-fingerprints database table fields))]
            (fingerprint-db! (driver.u/lib-database (:id db))))
          (is (= 2 @sampled))
          (is (= 200 (:row-count (origin-of (:id a))))))))))

(deftest primary-key-origin-alone-does-not-make-a-table-grown-test
  (testing "the origin of a primary key, which sync no longer fingerprints, does not count for the baseline"
    (mt/with-temp [:model/Database db      {}
                   :model/Table    pk-only {:db_id (:id db) :estimated_row_count 250}
                   :model/Table    control {:db_id (:id db) :estimated_row_count 250}
                   :model/Field    _       {:table_id (:id pk-only) :semantic_type :type/PK
                                            :fingerprint_origin {:source :sample :row-count 10}}
                   :model/Field    _       {:table_id (:id control)
                                            :fingerprint_origin {:source :sample :row-count 10}}]
      (let [grown #(#'sync.fingerprint/tables-grown-since-fingerprints [%] 2 nil)]
        (testing "control: the same origin on a Field that is not a primary key makes the Table grown"
          (is (= #{(:id control)} (grown control))))
        (is (= #{} (grown pk-only)))))))

(deftest ^:mb/driver-tests grown-tables-count-all-their-fields-in-the-group-budget-test
  (mt/test-driver :h2
    (mt/with-temporary-setting-values [fingerprint-max-fields-per-table 1]
      (mt/with-temp [:model/Database db {:engine :h2}
                     :model/Table    table-1 {:db_id (:id db) :name "T1" :estimated_row_count 200}
                     :model/Table    table-2 {:db_id (:id db) :name "T2" :estimated_row_count 200}
                     :model/Field    _  (fingerprinted-field table-1 "A" 100)
                     :model/Field    _  (fingerprinted-field table-1 "B" 100)
                     :model/Field    _  (fingerprinted-field table-2 "A" 100)
                     :model/Field    _  (fingerprinted-field table-2 "B" 100)]
        (let [groups       (atom [])
              reads        (atom 0)
              group!       (mt/original-fn #'sync.fingerprint/fingerprint-group!)
              read-origins (mt/original-fn #'analyze/fingerprint-origins-of-tables)]
          (mt/with-dynamic-fn-redefs [sync.fingerprint/sample-fingerprints stub-resample-fingerprints
                                      sync.fingerprint/fingerprint-group!
                                      (fn [database acc [group grown] & more]
                                        (swap! groups conj (mapv :name group))
                                        (apply group! database acc [group grown] more))
                                      analyze/fingerprint-origins-of-tables
                                      (fn [table-ids]
                                        (swap! reads inc)
                                        (read-origins table-ids))]
            (fingerprint-db! (driver.u/lib-database (:id db))))
          (testing "each grown Table counts its 2 Fields against a budget of 2, so the chunk splits in two"
            (is (= [["T1"] ["T2"]] @groups)))
          (testing "the origins are read once for the chunk"
            (is (= 1 @reads))))))))

(deftest grown-table-gets-new-fingerprints-for-all-its-fingerprinted-fields-test
  (testing "a new sample of a grown Table gives every Field that sync fingerprints the new row count"
    (mt/with-temp-copy-of-db
      (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 100})
      (binding [sync.fingerprint/*refingerprint?* true]
        (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (mt/id :venues))))
      (let [field-ids (map #(mt/id :venues %) [:category_id :latitude :longitude :name :price])]
        (t2/update! :model/Table :id (mt/id :venues) {:estimated_row_count 200})
        (sync.fingerprint/fingerprint-table! (t2/select-one :model/Table :id (mt/id :venues)))
        (is (= (zipmap field-ids (repeat 200))
               (update-vals (field/fingerprint-origins (vec field-ids)) :row-count)))))))
