(ns metabase.driver.sql.parameters.substitution-test
  "Most of the code in [[metabase.driver.sql.parameters.substitution]] is actually tested by
  [[metabase.driver.sql.parameters.substitute-test]]."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver.sql.parameters.substitution :as sql.params.substitution]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   ;; reads the provider that mt/with-metadata-provider binds in the ambient store
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.test :as mt]
   [metabase.util.honey-sql-2 :as h2x]))

(set! *warn-on-reflection* true)

(deftest ^:parallel field->field-filter-clause-test
  (mt/test-driver :h2
    (is (=? [:field
             {:base-type                                                           :type/BigInteger,
              :metabase.query-processor.util.add-alias-info/source-table           (meta/id :venues),
              :metabase.driver.sql.parameters.substitution/compiling-field-filter? true}
             (meta/id :venues :id)]
            (#'sql.params.substitution/field->field-ref
             driver/*driver*
             (meta/field-metadata :venues :id)
             :number/=
             nil)))))

(deftest ^:parallel honeysql->replacement-snippet-info-test
  (testing "make sure we handle quotes inside names correctly!"
    (is (= {:replacement-snippet     "\"test-data\".\"PUBLIC\".\"checkins\".\"date\""
            :prepared-statement-args nil}
           (#'sql.params.substitution/honeysql->replacement-snippet-info :h2 :test-data.PUBLIC.checkins.date)))))

(deftest ^:parallel field-filter->replacement-snippet-info-test
  (testing "Ensure native snippet expansion uses proper names for fields (#15460)"
    (mt/with-metadata-provider meta/metadata-provider
      (is (= {:replacement-snippet     "(\"PUBLIC\".\"VENUES\".\"NAME\" = ?)"
              :prepared-statement-args ["Doohickey"]}
             (#'sql.params.substitution/field-filter->replacement-snippet-info
              :h2
              (lib/parsed-field-filter-param
               (lib.metadata/field (qp.store/metadata-provider) (meta/id :venues :name))
               {:type  :string/=
                :value ["Doohickey"]})))))))

(deftest ^:parallel field-filter-nil-schema-snippet-test
  (testing "field-filter snippet omits schema when the field's table has no schema (#29786)"
    (let [mp (lib.tu/merged-mock-metadata-provider
              meta/metadata-provider
              {:tables [{:id (meta/id :venues) :schema nil}]})]
      (mt/with-metadata-provider mp
        (is (= {:replacement-snippet     "(\"VENUES\".\"NAME\" = ?)"
                :prepared-statement-args ["Doohickey"]}
               (#'sql.params.substitution/field-filter->replacement-snippet-info
                :h2
                (lib/parsed-field-filter-param
                 (lib.metadata/field (qp.store/metadata-provider) (meta/id :venues :name))
                 {:type  :string/=
                  :value ["Doohickey"]}))))))))

(deftest ^:parallel field-filter->replacement-snippet-info-test-2
  (testing "Compound filters should be wrapped in parens"
    (mt/dataset test-data
      (mt/with-metadata-provider meta/metadata-provider
        (is (= {:replacement-snippet     "((\"PUBLIC\".\"PEOPLE\".\"STATE\" <> ?) OR (\"PUBLIC\".\"PEOPLE\".\"STATE\" IS NULL))"
                :prepared-statement-args ["OR"]}
               (#'sql.params.substitution/field-filter->replacement-snippet-info
                :h2
                (lib/parsed-field-filter-param
                 (lib.metadata/field (qp.store/metadata-provider) (meta/id :people :state))
                 {:type :string/!=, :slug "state", :value ["OR"]}))))))))

(deftest ^:parallel card-with-params->replacement-snippet-test
  (testing "Make sure Card params are preserved when expanding a Card reference (#12236)"
    (is (= {:replacement-snippet     "(SELECT * FROM table WHERE x LIKE ?)"
            :prepared-statement-args ["G%"]}
           (sql.params.substitution/->replacement-snippet-info
            :h2
            (lib/parsed-referenced-card-query-param 1 "SELECT * FROM table WHERE x LIKE ?" ["G%"]))))))

;;; ------------------------------------ align-temporal-unit-with-param-type-and-value test ------------------------------------

(driver/register! ::temporal-unit-alignment-original :abstract? true :parent :sql)
(driver/register! ::temporal-unit-alignment-override :abstract? true :parent :sql)

(doseq [driver [::temporal-unit-alignment-original ::temporal-unit-alignment-override]]
  (defmethod driver/database-supports? [driver :set-timezone]
    [_driver _feature _db]
    false))

(defmethod sql.params.substitution/align-temporal-unit-with-param-type-and-value ::temporal-unit-alignment-override
  [_driver _field _param-type _value]
  nil)

(defmethod sql.qp/date [::temporal-unit-alignment-original :minute]
  [_driver _unit expr]
  (h2x/minute expr))

(defmethod sql.qp/date [::temporal-unit-alignment-original :day]
  [_driver _unit expr]
  (h2x/day expr))

(deftest ^:parallel align-temporal-unit-with-param-type-test
  (mt/with-clock #t "2018-07-01T12:30:00.000Z"
    (mt/with-metadata-provider meta/metadata-provider
      (testing "date"
        (let [field-filter (lib/parsed-field-filter-param
                            (lib.metadata/field (qp.store/metadata-provider) (meta/id :orders :created-at))
                            {:type :date/all-options, :value "next3days"})
              expected-args [(t/zoned-date-time 2018 7 2 0 0 0 0 (t/zone-id "UTC"))
                             (t/zoned-date-time 2018 7 5 0 0 0 0 (t/zone-id "UTC"))]]
          (testing "default implementation"
            (driver/with-driver ::temporal-unit-alignment-original
              (is (= {:prepared-statement-args expected-args
                      ;; `sql.qp/date [driver :day]` was called due to `:day` returned from the multimethod by default
                      :replacement-snippet "\"PUBLIC\".\"ORDERS\".\"CREATED_AT\" >= ? AND \"PUBLIC\".\"ORDERS\".\"CREATED_AT\" < ?"}
                     (sql.params.substitution/->replacement-snippet-info ::temporal-unit-alignment-original field-filter)))))
          (testing "override"
            (driver/with-driver ::temporal-unit-alignment-override
              (is (= {:prepared-statement-args expected-args
                      ;; no extra `sql.qp/date` calls due to `nil` returned from the override
                      :replacement-snippet "\"PUBLIC\".\"ORDERS\".\"CREATED_AT\" >= ? AND \"PUBLIC\".\"ORDERS\".\"CREATED_AT\" < ?"}
                     (sql.params.substitution/->replacement-snippet-info ::temporal-unit-alignment-override field-filter)))))))
      (testing "datetime"
        (let [field-filter (lib/parsed-field-filter-param
                            (lib.metadata/field (qp.store/metadata-provider) (meta/id :orders :created-at))
                            {:type :date/all-options, :value "past30minutes"})
              expected-args [(t/zoned-date-time 2018 7 1 12 0 0 0 (t/zone-id "UTC"))
                             (t/zoned-date-time 2018 7 1 12 30 0 0 (t/zone-id "UTC"))]]
          (testing "default implementation"
            (driver/with-driver ::temporal-unit-alignment-original
              (is (= {:prepared-statement-args expected-args
                      ;; `sql.qp/date [driver :day]` was called due to `:day` returned from the multimethod by default
                      :replacement-snippet "\"PUBLIC\".\"ORDERS\".\"CREATED_AT\" >= ? AND \"PUBLIC\".\"ORDERS\".\"CREATED_AT\" < ?"}
                     (sql.params.substitution/->replacement-snippet-info ::temporal-unit-alignment-original field-filter)))))
          (testing "override"
            (driver/with-driver ::temporal-unit-alignment-override
              (is (= {:prepared-statement-args expected-args
                      ;; no extra `sql.qp/date` calls due to `nil` returned from the override
                      :replacement-snippet "\"PUBLIC\".\"ORDERS\".\"CREATED_AT\" >= ? AND \"PUBLIC\".\"ORDERS\".\"CREATED_AT\" < ?"}
                     (sql.params.substitution/->replacement-snippet-info ::temporal-unit-alignment-override field-filter))))))))))

(deftest ^:parallel table-query->replacement-snippet-test
  (testing "Basic table reference without source-filters"
    (mt/with-metadata-provider meta/metadata-provider
      (is (= {:replacement-snippet     "\"PUBLIC\".\"ORDERS\""
              :prepared-statement-args []}
             (sql.params.substitution/->replacement-snippet-info
              :h2
              (lib/parsed-referenced-table-query-param (meta/id :orders)))))))
  (testing "Basic table reference with alias"
    (mt/with-metadata-provider meta/metadata-provider
      (is (= {:replacement-snippet     "\"PUBLIC\".\"ORDERS\" AS \"my_orders\""
              :prepared-statement-args []}
             (sql.params.substitution/->replacement-snippet-info
              :h2
              (lib/parsed-referenced-table-query-param (meta/id :orders) nil "my_orders")))))))

(deftest ^:parallel table-query-with-source-filters->replacement-snippet-test
  (testing "Table reference with a single source-filter produces a filtered subquery"
    (mt/with-metadata-provider meta/metadata-provider
      (is (= {:replacement-snippet     "(SELECT * FROM \"PUBLIC\".\"ORDERS\" WHERE (\"TOTAL\" > 100))"
              :prepared-statement-args []}
             (sql.params.substitution/->replacement-snippet-info
              :h2
              (lib/parsed-referenced-table-query-param
               (meta/id :orders)
               [{:field-id (meta/id :orders :total)
                 :op       :>
                 :value    100}])))))))

(deftest ^:parallel table-query-with-source-filters->replacement-snippet-test-2
  (testing "Table reference with multiple source-filters joins them with AND"
    (mt/with-metadata-provider meta/metadata-provider
      (is (= {:replacement-snippet     "(SELECT * FROM \"PUBLIC\".\"ORDERS\" WHERE (\"TOTAL\" > 100) AND (\"TOTAL\" <= 500))"
              :prepared-statement-args []}
             (sql.params.substitution/->replacement-snippet-info
              :h2
              (lib/parsed-referenced-table-query-param
               (meta/id :orders)
               [{:field-id (meta/id :orders :total)
                 :op       :>
                 :value    100}
                {:field-id (meta/id :orders :total)
                 :op       :<=
                 :value    500}])))))))

(deftest ^:parallel table-query-with-source-filters->replacement-snippet-test-3
  (testing "Table reference with a timestamp source-filter value"
    (driver/with-driver ::temporal-unit-alignment-override
      (mt/with-metadata-provider meta/metadata-provider
        (let [ts (t/offset-date-time 2024 1 15 0 0 0 0 (t/zone-offset 0))]
          (is (= {:replacement-snippet     "(SELECT * FROM \"PUBLIC\".\"ORDERS\" WHERE (\"CREATED_AT\" > ?))"
                  :prepared-statement-args [ts]}
                 (sql.params.substitution/->replacement-snippet-info
                  ::temporal-unit-alignment-override
                  (lib/parsed-referenced-table-query-param
                   (meta/id :orders)
                   [{:field-id (meta/id :orders :created-at)
                     :op       :>
                     :value    ts}])))))))))

(deftest ^:parallel table-query-with-source-filters->replacement-snippet-test-4
  (testing "Table reference with source-filters and alias"
    (mt/with-metadata-provider meta/metadata-provider
      (is (= {:replacement-snippet     "(SELECT * FROM \"PUBLIC\".\"ORDERS\" WHERE (\"TOTAL\" > 100)) AS \"src\""
              :prepared-statement-args []}
             (sql.params.substitution/->replacement-snippet-info
              :h2
              (lib/parsed-referenced-table-query-param
               (meta/id :orders)
               [{:field-id (meta/id :orders :total)
                 :op       :>
                 :value    100}]
               "src")))))))

(driver/register! ::field-sql-with-args, :parent :h2)

;; a driver that compiles every Field to SQL with a parameter of its own, as ClickHouse compiles the key of a `Map`
(defmethod sql.qp/->honeysql [::field-sql-with-args :field]
  [driver clause]
  [:coalesce ((get-method sql.qp/->honeysql [:h2 :field]) driver clause) "field-arg"])

(defn- placeholder-count [sql]
  (count (re-seq #"\?" sql)))

(deftest ^:parallel field-filter-alias-drops-field-sql-args-test
  (mt/with-metadata-provider meta/metadata-provider
    (driver/with-driver ::field-sql-with-args
      (letfn [(snippet-info [field-id param alias]
                (sql.params.substitution/->replacement-snippet-info
                 ::field-sql-with-args
                 (cond-> (lib/parsed-field-filter-param (lib.metadata/field (qp.store/metadata-provider) field-id) param)
                   alias (assoc :alias alias))))]
        (testing "category"
          (testing "without an alias, the Field's SQL keeps its arg"
            (is (= {:replacement-snippet     "COALESCE(\"PUBLIC\".\"VENUES\".\"NAME\", ?) IN (?, ?)"
                    :prepared-statement-args ["field-arg" "A" "B"]}
                   (snippet-info (meta/id :venues :name) {:type :category, :value ["A" "B"]} nil))))
          (testing "with an alias, the alias replaces the Field's SQL and its arg"
            (is (= {:replacement-snippet     "t.x IN (?, ?)"
                    :prepared-statement-args ["A" "B"]}
                   (snippet-info (meta/id :venues :name) {:type :category, :value ["A" "B"]} "t.x")))))
        (testing "single date on a Date Field"
          (testing "without an alias, the Field's SQL keeps its arg"
            (is (= {:replacement-snippet     "COALESCE(\"PUBLIC\".\"CHECKINS\".\"DATE\", ?) = ?"
                    :prepared-statement-args ["field-arg" (t/local-date 2018 7 1)]}
                   (snippet-info (meta/id :checkins :date) {:type :date/single, :value "2018-07-01"} nil))))
          (testing "with an alias, the alias replaces the Field's SQL and its arg"
            (is (= {:replacement-snippet     "t.x = ?"
                    :prepared-statement-args [(t/local-date 2018 7 1)]}
                   (snippet-info (meta/id :checkins :date) {:type :date/single, :value "2018-07-01"} "t.x")))))
        (testing "date range on a DateTime Field"
          (let [start (t/zoned-date-time 2018 7 1 0 0 0 0 (t/zone-id "UTC"))
                end   (t/zoned-date-time 2018 7 6 0 0 0 0 (t/zone-id "UTC"))]
            (testing "without an alias, the Field's SQL and its arg come before each bound"
              (let [{:keys [replacement-snippet prepared-statement-args]}
                    (snippet-info (meta/id :orders :created-at) {:type :date/range, :value "2018-07-01~2018-07-05"} nil)]
                (is (= (str "COALESCE(\"PUBLIC\".\"ORDERS\".\"CREATED_AT\", ?) >= ?"
                            " AND COALESCE(\"PUBLIC\".\"ORDERS\".\"CREATED_AT\", ?) < ?")
                       replacement-snippet))
                (is (= ["field-arg" start "field-arg" end]
                       prepared-statement-args))
                (is (= (placeholder-count replacement-snippet)
                       (count prepared-statement-args)))))
            (testing "with an alias, the alias replaces the Field's SQL and its arg"
              (let [{:keys [replacement-snippet prepared-statement-args]}
                    (snippet-info (meta/id :orders :created-at) {:type :date/range, :value "2018-07-01~2018-07-05"} "t.x")]
                (is (= "t.x >= ? AND t.x < ?"
                       replacement-snippet))
                (is (= [start end]
                       prepared-statement-args))
                (is (= (placeholder-count replacement-snippet)
                       (count prepared-statement-args)))))))))))
