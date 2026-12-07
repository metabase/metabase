(ns ^:mb/driver-tests metabase.query-processor.middleware.optimize-temporal-filters-drivers-test
  "The tests from [[metabase.query-processor.middleware.optimize-temporal-filters-test]] that exercise database drivers."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.util :as lib.schema.util]
   [metabase.lib.test-metadata :as meta]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.middleware.optimize-temporal-filters :as optimize-temporal-clauses]
   [metabase.query-processor.middleware.optimize-temporal-filters-test :as optimize-temporal-filters-test]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.date-2 :as u.date]))

(use-fixtures :once (fixtures/initialize :db))

(defn- optimize-filter-clauses-with-absolute-datetime [t]
  (let [query {:database (meta/id)
               :type     :query
               :query    {:source-table (meta/id :orders)
                          :filter       [:=
                                         [:field (meta/id :orders :created-at) {:temporal-unit :day}]
                                         [:absolute-datetime t :day]]}}]
    (lib/filters (optimize-temporal-filters-test/optimize-query query))))

(deftest timezones-test
  (driver/with-driver :metabase.query-processor.middleware.optimize-temporal-filters-test/timezone-driver
    (doseq [timezone-id ["UTC" "US/Pacific"]]
      (testing (format "%s timezone" timezone-id)
        (let [t     (u.date/parse "2015-11-18" timezone-id)
              lower (t/zoned-date-time (t/local-date 2015 11 18) (t/local-time 0) timezone-id)
              upper (t/zoned-date-time (t/local-date 2015 11 19) (t/local-time 0) timezone-id)]
          (mt/with-report-timezone-id! timezone-id
            (testing "lower-bound and upper-bound util fns"
              (is (= lower
                     (#'optimize-temporal-clauses/temporal-literal-lower-bound :day t))
                  (format "lower bound of day(%s) in the %s timezone should be %s" t timezone-id lower))
              (is (= upper
                     (#'optimize-temporal-clauses/temporal-literal-upper-bound :day t))
                  (format "upper bound of day(%s) in the %s timezone should be %s" t timezone-id upper)))
            (testing "optimize-with-datetime"
              (let [expected [[:and
                               {}
                               [:>=
                                {}
                                [:field {:temporal-unit :default} (meta/id :orders :created-at)]
                                [:absolute-datetime {} lower :default]]
                               [:<
                                {}
                                [:field {:temporal-unit :default} (meta/id :orders :created-at)]
                                [:absolute-datetime {} upper :default]]]]]
                (is (=? expected
                        (optimize-filter-clauses-with-absolute-datetime t))
                    (format "= %s in the %s timezone should be optimized to range %s -> %s"
                            t timezone-id lower upper))))))))))

(defn- local-date= [expected-date]
  (fn [actual]
    (= (t/local-date expected-date) (t/local-date actual))))

(defn- temporal? [x]
  (instance? java.time.temporal.Temporal x))

(deftest ^:parallel optimize-temporal-between-clauses-test
  (mt/test-drivers (mt/normal-driver-select {:+features [:test/date-type :test/timestamptz-type]})
    (mt/dataset attempted-murders-no-time
      (are [start-date end-date expect-expressions expect-rows]
           (let [mp (mt/metadata-provider)
                 attempts (lib.metadata/table mp (mt/id :attempts))
                 date (lib.metadata/field mp (mt/id :attempts :date))
                 datetime (lib.metadata/field mp (mt/id :attempts :datetime))
                 datetime-tz (lib.metadata/field mp (mt/id :attempts :datetime_tz))
                 query (-> (lib/query mp attempts)
                           (lib/expression "date_between" (lib/between date start-date end-date))
                           (lib/expression "datetime_between" (lib/between datetime start-date end-date))
                           (lib/expression "datetime_tz_between" (lib/between datetime-tz start-date end-date))
                           (lib/limit 10)
                           (as-> q (lib/with-fields q [(lib/expression-ref q "date_between")
                                                       (lib/expression-ref q "datetime_between")
                                                       (lib/expression-ref q "datetime_tz_between")])))
                 opt-expressions (-> query
                                     qp.preprocess/preprocess
                                     lib/expressions
                                     lib.schema.util/remove-lib-uuids)]
             (is (=? expect-expressions opt-expressions))
             (is (= expect-rows (mt/formatted-rows [mt/boolish->bool mt/boolish->bool mt/boolish->bool]
                                                   (qp/process-query query)))))

        ;; Date strings with no time component should have bucketing of `:day` and get optimized
        "2019-11-04" "2019-11-07"
        [[:between {:lib/expression-name "date_between"}
          [:field map? int?]
          [:absolute-datetime {} #t "2019-11-04" :default]
          [:absolute-datetime {} #t "2019-11-07" :default]]
         [:and {:lib/expression-name "datetime_between"}
          [:>= {}
           [:field map? int?]
           [:absolute-datetime {} (local-date= "2019-11-04") :default]]
          [:< {}
           [:field map? int?]
           [:absolute-datetime {} (local-date= "2019-11-08") :default]]]
         [:and {:lib/expression-name "datetime_tz_between"}
          [:>= {}
           [:field map? int?]
           [:absolute-datetime {} (local-date= "2019-11-04") :default]]
          [:< {}
           [:field map? int?]
           [:absolute-datetime {} (local-date= "2019-11-08") :default]]]]
        [[false false false]
         [false false false]
         [false false true]
         [true true true]
         [true true true]
         [true true true]
         [true true true]
         [false false false]
         [false false false]
         [false false false]]

        ;; Datetime strings should have bucketing of `:default` and not get optimized
        "2019-11-04T12:00:00" "2019-11-07T01:00:00"
        [[:between {:lib/expression-name "date_between"}
          [:field map? int?]
          [:absolute-datetime {} #t "2019-11-04" :default]
          [:absolute-datetime {} #t "2019-11-07" :default]]
         [:between {:lib/expression-name "datetime_between"}
          [:field map? int?]
          [:absolute-datetime {} temporal? :default]
          [:absolute-datetime {} temporal? :default]]
         [:between {:lib/expression-name "datetime_tz_between"}
          [:field map? int?]
          [:absolute-datetime {} temporal? :default]
          [:absolute-datetime {} temporal? :default]]]
        [[false false false]
         [false false false]
         [false false false]
         [true false false]
         [true true true]
         [true true false]
         [true false false]
         [false false false]
         [false false false]
         [false false false]]

        ;; Datetime strings without a T should have bucketing of `:default` and not get optimized
        "2019-11-04 12:00:00" "2019-11-07 01:00:00"
        [[:between {:lib/expression-name "date_between"}
          [:field map? int?]
          [:absolute-datetime {} #t "2019-11-04" :default]
          [:absolute-datetime {} #t "2019-11-07" :default]]
         [:between {:lib/expression-name "datetime_between"}
          [:field map? int?]
          [:absolute-datetime {} temporal? :default]
          [:absolute-datetime {} temporal? :default]]
         [:between {:lib/expression-name  "datetime_tz_between"}
          [:field map? int?]
          [:absolute-datetime {} temporal? :default]
          [:absolute-datetime {} temporal? :default]]]
        [[false false false]
         [false false false]
         [false false false]
         [true false false]
         [true true true]
         [true true false]
         [true false false]
         [false false false]
         [false false false]
         [false false false]]))))
