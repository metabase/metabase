(ns metabase.query-processor.middleware.optimize-temporal-filters-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.util :as lib.schema.util]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.attempted-murders-metadata-provider :as lib.tu.attempted-murders-metadata-provider]
   [metabase.lib.test-util.macros :as lib.tu.macros]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.middleware.optimize-temporal-filters :as optimize-temporal-clauses]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.date-2 :as u.date]))

(use-fixtures :once (fixtures/initialize :db))

(driver/register! ::timezone-driver, :abstract? true)

(defmethod driver/database-supports? [::timezone-driver :set-timezone] [_driver _feature _db] true)

(driver/register! ::timezone-sql-driver, :parent :h2)

(defmethod driver/database-supports? [::timezone-sql-driver :set-timezone] [_driver _feature _db] true)

(defn- optimize-filter
  "Optimize `clause`, an MBQL 5 filter clause, in a query of the `orders` table. Returns `clause` itself when it cannot be
  optimized."
  [clause]
  (let [query (lib/query meta/metadata-provider (meta/table-metadata :orders))]
    (or (#'optimize-temporal-clauses/optimize-clause query [:stages 0] clause)
        clause)))

(defn- optimize-query
  "Run the middleware on `query`, upgrading a legacy `query` to MBQL 5 with `metadata-provider` first."
  ([query]
   (optimize-query meta/metadata-provider query))

  ([metadata-provider query]
   (optimize-temporal-clauses/optimize-temporal-clauses
    (if (:lib/type query)
      query
      (lib/query metadata-provider query)))))

(defn- filters-query
  "An MBQL 5 query with a `date` expression, filtered by the legacy `filter-clause`."
  [filter-clause]
  (lib/query meta/metadata-provider
             {:database (meta/id)
              :type     :query
              :query    {:source-table 1
                         :expressions  {"date" [:field (meta/id :orders :created-at) {:temporal-unit :day}]}
                         :filter       filter-clause}}))

(defn- optimize-filters
  "The `:filters` of [[filters-query]] for `filter-clause` after optimization."
  [filter-clause]
  (lib/filters (optimize-query (filters-query filter-clause))))

(deftest ^:parallel optimize-day-bucketed-filter-test
  (testing "Make sure we aren't doing anything wacky when optimzing filters against fields bucketed by day"
    (letfn [(optimize [filter-type]
              (optimize-filter
               (lib/->mbql5
                [filter-type
                 [:field (meta/id :orders :created-at) {:temporal-unit :day}]
                 [:absolute-datetime (t/zoned-date-time "2014-03-04T12:30Z[UTC]") :day]])))]
      (testing :<
        (is (=? [:<
                 {}
                 [:field {:temporal-unit :default} (meta/id :orders :created-at)]
                 [:absolute-datetime {} (t/zoned-date-time "2014-03-04T00:00Z[UTC]") :default]]
                (optimize :<))
            "day(field) < day('2014-03-04T12:30') => day(field) < '2014-03-04' => field < '2014-03-04T00:00'"))
      (testing :<=
        (is (=? [:<
                 {}
                 [:field {:temporal-unit :default} (meta/id :orders :created-at)]
                 [:absolute-datetime {} (t/zoned-date-time "2014-03-05T00:00Z[UTC]") :default]]
                (optimize :<=))
            "day(field) <= day('2014-03-04T12:30') => day(field) <= '2014-03-04' => field < '2014-03-05T00:00'"))
      (testing :>
        (is (=? [:>=
                 {}
                 [:field {:temporal-unit :default} (meta/id :orders :created-at)]
                 [:absolute-datetime {} (t/zoned-date-time "2014-03-05T00:00Z[UTC]") :default]]
                (optimize :>))
            "day(field) > day('2014-03-04T12:30') => day(field) > '2014-03-04' => field >= '2014-03-05T00:00'"))
      (testing :>=
        (is (=? [:>=
                 {}
                 [:field {:temporal-unit :default} (meta/id :orders :created-at)]
                 [:absolute-datetime {} (t/zoned-date-time "2014-03-04T00:00Z[UTC]") :default]]
                (optimize :>=))
            "day(field) >= day('2014-03-04T12:30') => day(field) >= '2014-03-04' => field >= '2014-03-04T00:00'")))))

(def ^:private test-units-and-values
  [{:unit         :second
    :filter-value (u.date/parse "2019-09-24T12:19:30.500Z" "UTC")
    :lower        (u.date/parse "2019-09-24T12:19:30.000Z" "UTC")
    :upper        (u.date/parse "2019-09-24T12:19:31.000Z" "UTC")}
   {:unit         :minute
    :filter-value (u.date/parse "2019-09-24T12:19:30.000Z" "UTC")
    :lower        (u.date/parse "2019-09-24T12:19:00.000Z" "UTC")
    :upper        (u.date/parse "2019-09-24T12:20:00.000Z" "UTC")}
   {:unit         :hour
    :filter-value (u.date/parse "2019-09-24T12:30:00.000Z" "UTC")
    :lower        (u.date/parse "2019-09-24T12:00:00.000Z" "UTC")
    :upper        (u.date/parse "2019-09-24T13:00:00.000Z" "UTC")}
   {:unit         :day
    :filter-value (u.date/parse "2019-09-24T12:00:00.000Z" "UTC")
    :lower        (u.date/parse "2019-09-24" "UTC")
    :upper        (u.date/parse "2019-09-25" "UTC")}
   {:unit         :week
    :filter-value (u.date/parse "2019-09-24" "UTC")
    :lower        (u.date/parse "2019-09-22" "UTC")
    :upper        (u.date/parse "2019-09-29" "UTC")}
   {:unit         :month
    :filter-value (u.date/parse "2019-09-24" "UTC")
    :lower        (u.date/parse "2019-09-01" "UTC")
    :upper        (u.date/parse "2019-10-01" "UTC")}
   {:unit         :quarter
    :filter-value (u.date/parse "2019-09-01" "UTC")
    :lower        (u.date/parse "2019-07-01" "UTC")
    :upper        (u.date/parse "2019-10-01" "UTC")}
   {:unit         :year
    :filter-value (u.date/parse "2019-09-24" "UTC")
    :lower        (u.date/parse "2019-01-01" "UTC")
    :upper        (u.date/parse "2020-01-01" "UTC")}])

;;; TODO (Cam 10/10/25) -- rework these tests to use MBQL 5 so we can use lib tools for this stuff instead of icky
;;; manual legacy MBQL manipulation
(defn- assoc-field-options [legacy-ref & kvs]
  (apply update (vec legacy-ref) 2 assoc kvs))

(deftest ^:parallel optimize-temporal-clauses-test
  (doseq [[field-or-expr expected-ref] [[[:field (meta/id :orders :created-at) {}]
                                         [:field {:temporal-unit :default} (meta/id :orders :created-at)]]
                                        [[:expression "date" {}]
                                         [:expression {:temporal-unit :default} "date"]]]
          {:keys [unit filter-value lower upper]} test-units-and-values]
    (let [lower [:absolute-datetime {} lower :default]
          upper [:absolute-datetime {} upper :default]]
      (testing (format "field-or-expr = %s\nunit = %s\n lower = %s\nupper = %s\n"
                       (pr-str field-or-expr)
                       (pr-str unit)
                       (pr-str lower)
                       (pr-str upper))
        (testing :=
          (is (=? [[:and
                    {}
                    [:>= {} expected-ref lower]
                    [:< {} expected-ref upper]]]
                  (optimize-filters
                   [:=
                    (assoc-field-options field-or-expr :temporal-unit unit)
                    [:absolute-datetime filter-value unit]]))))
        (testing :!=
          (is (=? [[:or
                    {}
                    [:< {} expected-ref lower]
                    [:>= {} expected-ref upper]]]
                  (optimize-filters
                   [:!=
                    (assoc-field-options field-or-expr :temporal-unit unit)
                    [:absolute-datetime filter-value unit]]))))
        (testing :<n
          (is (=? [[:< {} expected-ref lower]]
                  (optimize-filters
                   [:<
                    (assoc-field-options field-or-expr :temporal-unit unit)
                    [:absolute-datetime filter-value unit]]))))
        (testing :<=
          (is (=? [[:< {} expected-ref upper]]
                  (optimize-filters
                   [:<=
                    (assoc-field-options field-or-expr :temporal-unit unit)
                    [:absolute-datetime filter-value unit]]))))
        (testing :>
          (is (=? [[:>= {} expected-ref upper]]
                  (optimize-filters
                   [:>
                    (assoc-field-options field-or-expr :temporal-unit unit)
                    [:absolute-datetime filter-value unit]]))))
        (testing :>=
          (is (=? [[:>= {} expected-ref lower]]
                  (optimize-filters
                   [:>=
                    (assoc-field-options field-or-expr :temporal-unit unit)
                    [:absolute-datetime filter-value unit]]))))
        (testing :between
          (is (=? [[:and
                    {}
                    [:>= {} expected-ref lower]
                    [:< {} expected-ref upper]]]
                  (optimize-filters
                   [:between
                    (assoc-field-options field-or-expr :temporal-unit unit)
                    [:absolute-datetime filter-value unit]
                    [:absolute-datetime filter-value unit]]))))))))

(deftest ^:parallel optimize-less-than-or-equal-to-relative-datetime-test
  (testing "Optimize [:<= x <16 weeks ago>] correctly (#42291)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/with-fields [(meta/field-metadata :orders :id)])
                    (lib/filter (lib/<=
                                 (-> (meta/field-metadata :orders :created-at)
                                     (lib/with-temporal-bucket :default))
                                 (lib/relative-datetime -16 :week))))]
      (is (=? {:stages [{:filters [[:<=
                                    {}
                                    [:field
                                     {:base-type :type/DateTimeWithLocalTZ, :temporal-unit :default}
                                     (meta/id :orders :created-at)]
                                    [:relative-datetime {} -16 :week]]]}]}
              (optimize-query query))))))

(deftest ^:parallel optimize-between-relative-datetime-test
  (testing "Optimize [:between x <17 weeks ago> <16 weeks ago>] correctly (#42291)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/with-fields [(meta/field-metadata :orders :id)])
                    (lib/filter (lib/between
                                 (-> (meta/field-metadata :orders :created-at)
                                     (lib/with-temporal-bucket :default))
                                 (lib/relative-datetime -17 :week)
                                 (lib/relative-datetime -16 :week))))]
      (is (=? {:stages [{:filters [[:between
                                    {}
                                    [:field
                                     {:base-type :type/DateTimeWithLocalTZ, :temporal-unit :default}
                                     (meta/id :orders :created-at)]
                                    [:relative-datetime {} -17 :week]
                                    [:relative-datetime {} -16 :week]]]}]}
              (optimize-query query))))))

(deftest ^:parallel optimize-between-relative-datetime-test-2
  (testing "Don't optimize different buckets"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/with-fields [(meta/field-metadata :orders :id)])
                    (lib/filter (lib/between
                                 (-> (meta/field-metadata :orders :created-at)
                                     (lib/with-temporal-bucket :day))
                                 (lib/relative-datetime -1 :week)
                                 (lib/relative-datetime 0 :week))))]
      (is (= query
             (optimize-query query))))))

(defn- optimize-filter-clauses-with-absolute-datetime [t]
  (let [query {:database (meta/id)
               :type     :query
               :query    {:source-table (meta/id :orders)
                          :filter       [:=
                                         [:field (meta/id :orders :created-at) {:temporal-unit :day}]
                                         [:absolute-datetime t :day]]}}]
    (lib/filters (optimize-query query))))

(deftest ^:mb/driver-tests timezones-test
  (driver/with-driver ::timezone-driver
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

(deftest ^:parallel skip-optimization-test
  (let [query (filters-query [:=
                              [:field (meta/id :orders :created-at) {:temporal-unit :day}]
                              [:absolute-datetime #t "2019-01-01" :month]])]
    (is (= query
           (optimize-query query))
        "Filters with different units in the datetime field and absolute-datetime shouldn't get optimized")))

;; Make sure the optimization logic is actually applied in the resulting native query!
(defn- filter->sql
  [metadata-provider filter-clause]
  (let [result (qp.compile/compile
                (lib/query
                 metadata-provider
                 (lib.tu.macros/mbql-query checkins
                   {:aggregation [[:count]]
                    :filter      filter-clause})))]
    (update result :query #(-> (last (re-matches #"^.*(WHERE .*$)" %))
                               (str/replace #"\"" "")
                               (str/replace #"PUBLIC\." "")))))

(deftest ^:parallel e2e-test
  (let [mp (lib.tu/merged-mock-metadata-provider
            meta/metadata-provider
            {:fields [{:id             (meta/id :checkins :date)
                       :effective-type :type/DateTimeWithZoneID}]})]
    (testing :=
      (is (= {:query  "WHERE (CHECKINS.DATE >= ?) AND (CHECKINS.DATE < ?)"
              :params [#t "2019-09-24T00:00Z[UTC]"
                       #t "2019-09-25T00:00Z[UTC]"]}
             (lib.tu.macros/$ids checkins
               (filter->sql mp [:= !day.date "2019-09-24T12:00:00.000Z"])))))
    (testing :<
      (is (= {:query  "WHERE CHECKINS.DATE < ?"
              :params [#t "2019-09-24T00:00Z[UTC]"]}
             (lib.tu.macros/$ids checkins
               (filter->sql mp [:< !day.date "2019-09-24T12:00:00.000Z"])))))
    (testing :between
      (is (= {:query  "WHERE (CHECKINS.DATE >= ?) AND (CHECKINS.DATE < ?)"
              :params [#t "2019-09-01T00:00Z[UTC]"
                       #t "2019-11-01T00:00Z[UTC]"]}
             (lib.tu.macros/$ids checkins
               (filter->sql mp [:between !month.date "2019-09-02T12:00:00.000Z" "2019-10-05T12:00:00.000Z"]))))
      (is (= {:query  "WHERE (CHECKINS.DATE >= ?) AND (CHECKINS.DATE < ?)"
              :params [#t "2019-09-01T00:00Z[UTC]"
                       #t "2019-10-02T00:00Z[UTC]"]}
             (lib.tu.macros/$ids checkins
               (filter->sql mp [:between !day.date "2019-09-01" "2019-10-01"])))))))

(deftest ^:parallel optimize-relative-datetimes-test
  (testing "Should optimize relative-datetime clauses (#11837)"
    (let [mp lib.tu.attempted-murders-metadata-provider/metadata-provider]
      ;; second/millisecond are not currently allowed in `:relative-datetime`, but if we add them we can re-enable
      ;; their tests
      (doseq [[field-or-expr expected-ref] [[[:field (lib.tu.attempted-murders-metadata-provider/id :attempts :datetime) {}]
                                             [:field
                                              {:temporal-unit :default}
                                              (lib.tu.attempted-murders-metadata-provider/id :attempts :datetime)]]
                                            [[:expression "date" {}]
                                             [:expression {:temporal-unit :default} "date"]]]
              unit                         [#_:millisecond #_:second :minute :hour :day :week :month :quarter :year]]
        (testing (format "last %s" unit)
          (is (=? {:stages [{:filters [[:and
                                        {}
                                        [:>= {} expected-ref [:relative-datetime {} -1 unit]]
                                        [:< {} expected-ref [:relative-datetime {} 0 unit]]]]}]}
                  (optimize-query
                   mp
                   {:database (lib.tu.attempted-murders-metadata-provider/id)
                    :type     :query
                    :query    {:source-table (lib.tu.attempted-murders-metadata-provider/id :attempts)
                               :aggregation  [[:count]]
                               :expressions  {"date" [:field
                                                      (lib.tu.attempted-murders-metadata-provider/id :attempts :datetime)
                                                      nil]}
                               :filter       [:=
                                              (assoc-field-options field-or-expr :temporal-unit unit)
                                              [:relative-datetime -1 unit]]}}))))
        (testing (format "this %s" unit)
          ;; test the various different ways we might refer to 'now'
          (doseq [clause [[:relative-datetime 0]
                          [:relative-datetime :current]
                          [:relative-datetime 0 unit]]]
            (testing (format "clause = %s" (pr-str clause))
              (is (=? {:stages [{:filters [[:and
                                            {}
                                            [:>= {} expected-ref [:relative-datetime {} 0 unit]]
                                            [:< {} expected-ref [:relative-datetime {} 1 unit]]]]}]}
                      (optimize-query
                       mp
                       {:database (lib.tu.attempted-murders-metadata-provider/id)
                        :type     :query
                        :query    {:source-table (lib.tu.attempted-murders-metadata-provider/id :attempts)
                                   :aggregation  [[:count]]
                                   :expressions  {"date" [:field
                                                          (lib.tu.attempted-murders-metadata-provider/id :attempts :datetime)
                                                          nil]}
                                   :filter       [:=
                                                  (assoc-field-options field-or-expr :temporal-unit unit)
                                                  clause]}}))))))
        (testing (format "next %s" unit)
          (is (=? {:stages [{:filters [[:and
                                        {}
                                        [:>= {} expected-ref [:relative-datetime {} 1 unit]]
                                        [:< {} expected-ref [:relative-datetime {} 2 unit]]]]}]}
                  (optimize-query
                   mp
                   {:database (lib.tu.attempted-murders-metadata-provider/id)
                    :type     :query
                    :query    {:source-table (lib.tu.attempted-murders-metadata-provider/id :attempts)
                               :aggregation  [[:count]]
                               :expressions  {"date" [:field
                                                      (lib.tu.attempted-murders-metadata-provider/id :attempts :datetime)
                                                      nil]}
                               :filter       [:=
                                              (assoc-field-options field-or-expr :temporal-unit unit)
                                              [:relative-datetime 1 unit]]}}))))))))

(deftest ^:parallel optimize-mixed-temporal-values-test
  (testing "We should be able to optimize mixed usages of `:absolute-datetime` and `:relative-datetime`"
    (let [mp lib.tu.attempted-murders-metadata-provider/metadata-provider]
      (testing "between month(2021-01-15) and month(now) [inclusive]"
        ;; i.e. between 2021-01-01T00:00:00 and [first-day-of-next-month]T00:00:00
        (is (=? {:stages [{:filters [[:and
                                      {}
                                      [:>=
                                       {}
                                       [:field
                                        {:temporal-unit :default}
                                        (lib.tu.attempted-murders-metadata-provider/id :attempts :datetime)]
                                       [:absolute-datetime {} #t "2021-01-01T00:00:00Z" :default]]
                                      [:<
                                       {}
                                       [:field
                                        {:temporal-unit :default}
                                        (lib.tu.attempted-murders-metadata-provider/id :attempts :datetime)]
                                       [:relative-datetime {} 1 :month]]]]}]}
                (optimize-query
                 mp
                 {:database (lib.tu.attempted-murders-metadata-provider/id)
                  :type     :query
                  :query    {:source-table (lib.tu.attempted-murders-metadata-provider/id :attempts)
                             :aggregation  [[:count]]
                             :filter       [:between
                                            [:field (lib.tu.attempted-murders-metadata-provider/id :attempts :datetime) {:temporal-unit :month}]
                                            [:absolute-datetime #t "2021-01-15T00:00:00Z" :month]
                                            [:relative-datetime 0]]}})))))))

(deftest ^:parallel optimize-relative-datetimes-e2e-test
  (testing "Should optimize relative-datetime clauses (#11837)"
    (let [mp lib.tu.attempted-murders-metadata-provider/metadata-provider]
      (is (= ["SELECT"
              "  COUNT(*) AS \"count\""
              "FROM"
              "  \"PUBLIC\".\"ATTEMPTS\""
              "WHERE"
              "  ("
              "    \"PUBLIC\".\"ATTEMPTS\".\"DATETIME\" >= DATE_TRUNC('month', DATEADD('month', -1, NOW()))"
              "  )"
              "  AND ("
              "    \"PUBLIC\".\"ATTEMPTS\".\"DATETIME\" < DATE_TRUNC('month', NOW())"
              "  )"]
             (->> (qp.compile/compile
                   (lib/query
                    mp
                    {:database (lib.tu.attempted-murders-metadata-provider/id)
                     :type     :query
                     :query    {:source-table (lib.tu.attempted-murders-metadata-provider/id :attempts)
                                :aggregation  [[:count]]
                                :filter       [:time-interval
                                               [:field (lib.tu.attempted-murders-metadata-provider/id :attempts :datetime) nil]
                                               :last
                                               :month]}}))
                  :query
                  (driver/prettify-native-form :h2)
                  str/split-lines))))))

(deftest ^:parallel flatten-filters-test
  (testing "Should flatten the `:filters` after optimizing"
    (lib.tu.macros/$ids checkins
      (is (=? [[:= {} [:field {} %venue-id] 1]
               [:>= {} [:field {:temporal-unit :default} %date] [:relative-datetime {} -1 :month]]
               [:< {} [:field {:temporal-unit :default} %date] [:relative-datetime {} 0 :month]]]
              (optimize-filters
               [:and
                [:= $venue-id 1]
                [:= [:field %date {:temporal-unit :month}] [:relative-datetime -1 :month]]]))))))

(deftest ^:parallel deduplicate-filters-test
  (testing "Should deduplicate the optimized filters with any existing ones"
    (lib.tu.macros/$ids checkins
      (is (=? [[:< {} [:field {:temporal-unit :default} %date] [:relative-datetime {} 0 :month]]
               [:>= {} [:field {:temporal-unit :default} %date] [:relative-datetime {} -1 :month]]]
              (optimize-filters
               [:and
                [:< [:field %date {:temporal-unit :default}] [:relative-datetime 0 :month]]
                [:= [:field %date {:temporal-unit :month}] [:relative-datetime -1 :month]]]))))))

(deftest ^:parallel optimize-filters-all-levels-test
  (testing "Should optimize filters at all levels of the query"
    (is (=? (lib.tu.macros/$ids checkins
              {:database (meta/id)
               :stages   [{:source-table $$checkins
                           :filters      [[:and
                                           {}
                                           [:>= {} [:field {:temporal-unit :default} %date] [:relative-datetime {} -1 :month]]
                                           [:< {} [:field {:temporal-unit :default} %date] [:relative-datetime {} 0 :month]]]]}
                          {}]})
            (optimize-query
             (lib.tu.macros/mbql-query checkins
               {:source-query
                {:source-table $$checkins
                 :filter       [:= [:field %date {:temporal-unit :month}] [:relative-datetime -1 :month]]}}))))))

(deftest ^:parallel optimize-filter-with-nested-compatible-field
  (testing "Should optimize fields when starting n :temporal-unit ago (#25378)"
    (is (=? (lib.tu.macros/$ids users
              {:database (meta/id)
               :stages   [{:source-table $$users
                           :aggregation  [[:count {}]]
                           :breakout     [[:field {:temporal-unit :month} %last-login]]}
                          {:filters [[:and
                                      {}
                                      [:>=
                                       {}
                                       [:+ {} [:field {:temporal-unit :default} %last-login] [:interval {} 3 :month]]
                                       [:relative-datetime {} -12 :month]]
                                      [:<
                                       {}
                                       [:+ {} [:field {:temporal-unit :default} %last-login] [:interval {} 3 :month]]
                                       [:relative-datetime {} 1 :month]]]]}]})
            (optimize-query
             (lib.tu.macros/mbql-5-query users
               {:stages [{:source-table $$users
                          :aggregation  [[:count {}]]
                          :breakout     [[:field {:temporal-unit :month} %last-login]]}
                         {:filters [[:between
                                     {}
                                     [:+ {} [:field {:temporal-unit :month} %last-login]
                                      [:interval {} 3 :month]]
                                     [:relative-datetime {} -12 :month]
                                     [:relative-datetime {} 0 :month]]]}]}))))))

(deftest ^:parallel optimize-filter-with-nested-compatible-field-2
  (testing "Optimize when temporal unit on field is not specified. (#42291)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/with-fields [(meta/field-metadata :orders :id)])
                    (lib/filter (lib/between
                                 (lib/+
                                  (meta/field-metadata :orders :created-at)
                                  (lib/interval 10 :minute))
                                 (lib/relative-datetime -10 :minute)
                                 (lib/relative-datetime 0 :minute))))]
      (is (=? {:stages [{:filters [[:and
                                    {}
                                    [:>=
                                     {}
                                     [:+ {} [:field {} (meta/id :orders :created-at)] [:interval {} 10 :minute]]
                                     [:relative-datetime {} -10 :minute]]
                                    [:<
                                     {}
                                     [:+ {} [:field {} (meta/id :orders :created-at)] [:interval {} 10 :minute]]
                                     [:relative-datetime {} 1 :minute]]]]}]}
              (optimize-temporal-clauses/optimize-temporal-clauses query))))))

(deftest ^:parallel optimize-filter-with-nested-compatible-field-3
  (testing "Don't optimize when temporal units are different. (#42291)"
    (let [query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                    (lib/with-fields [(meta/field-metadata :orders :id)])
                    (lib/filter (lib/between
                                 (lib/+
                                  (-> (meta/field-metadata :orders :created-at)
                                      (lib/with-temporal-bucket :day))
                                  (lib/interval 2 :day))
                                 (lib/relative-datetime -1 :week)
                                 (lib/relative-datetime 0 :week))))]
      (is (=? {:stages [{:filters [[:between {}
                                    [:+ {}
                                     [:field {} (meta/id :orders :created-at)]
                                     [:interval {} 2 :day]]
                                    [:relative-datetime {} -1 :week]
                                    [:relative-datetime {} 0 :week]]]}]}
              (optimize-temporal-clauses/optimize-temporal-clauses query))))))

(deftest ^:parallel optimize-date-equals-date-filters-test
  (doseq [unit     [:day :default]
          operator [:= :!= :< :<= :> :>= :between]]
    (testing (format "Optimize %s(DATE) %s %s(DATE) filters by setting bucketing to :default and leaving as-is"
                     (name unit) (name operator) (name unit))
      (if (= operator :between)
        (is (=? {:stages [{:filters [[:between
                                      {}
                                      [:field {:base-type :type/Date, :temporal-unit :default} (meta/id :checkins :date)]
                                      [:absolute-datetime {} #t "2014-05-08" :default]
                                      [:absolute-datetime {} #t "2014-05-09" :default]]]}]}
                (optimize-query
                 (lib.tu.macros/mbql-query checkins
                   {:filter [:between
                             [:field (meta/id :checkins :date) {:base-type :type/Date, :temporal-unit unit}]
                             [:absolute-datetime #t "2014-05-08" unit]
                             [:absolute-datetime #t "2014-05-09" unit]]}))))
        (is (=? {:stages [{:filters [[operator
                                      {}
                                      [:field {:base-type :type/Date, :temporal-unit :default} (meta/id :checkins :date)]
                                      [:absolute-datetime {} #t "2014-05-08" :default]]]}]}
                (optimize-query
                 (lib.tu.macros/mbql-query checkins
                   {:filter [operator
                             [:field (meta/id :checkins :date) {:base-type :type/Date, :temporal-unit unit}]
                             [:absolute-datetime #t "2014-05-08" unit]]}))))))))

(deftest ^:parallel optimize-date-not-equals-null-semantics-test
  (testing (str "`!=` against a DATE column bucketed by `day` is NOT interchangeable between "
                "bucket-on-the-ref and bucket-on-the-literal: only the former keeps the `!=`, and "
                "so the `IS NULL` disjunct `sql.qp` adds to every `!=`. Pass 2.95 in agent-lib "
                "repair hoists the bucket onto the ref for exactly this reason (BOT-2095).")
    (testing "bucket on the ref: stays `!=`, so NULL rows are included"
      (is (=? {:stages [{:filters [[:!=
                                    {}
                                    [:field {:base-type :type/Date, :temporal-unit :default} (meta/id :checkins :date)]
                                    [:absolute-datetime {} #t "2014-05-08" :default]]]}]}
              (optimize-query
               (lib.tu.macros/mbql-query checkins
                 {:filter [:!=
                           [:field (meta/id :checkins :date) {:base-type :type/Date, :temporal-unit :day}]
                           [:absolute-datetime #t "2014-05-08" :day]]})))))
    (testing "bucket on the literal: becomes a negated range, which excludes NULL rows"
      (is (=? {:stages [{:filters [[:or
                                    {}
                                    [:<  {}
                                     [:field {:base-type :type/Date} (meta/id :checkins :date)]
                                     [:absolute-datetime {} #t "2014-05-08" :default]]
                                    [:>= {}
                                     [:field {:base-type :type/Date} (meta/id :checkins :date)]
                                     [:absolute-datetime {} #t "2014-05-09" :default]]]]}]}
              (optimize-query
               (lib.tu.macros/mbql-query checkins
                 {:filter [:!=
                           [:field (meta/id :checkins :date) {:base-type :type/Date}]
                           [:absolute-datetime #t "2014-05-08" :day]]})))))))

(deftest ^:parallel optimize-untyped-expression-ref-not-optimized-test
  (testing (str "`temporal-ref?` reads the column type off the ref's own options, and resolve stamps "
                "none on an `expression` ref, so the literal-side form is left unoptimized on an "
                "untyped ref and rewritten on a typed one. Pass 2.95 in agent-lib repair hoists the "
                "bucket onto the ref, which is what makes the two agree again (BOT-2095).")
    (testing "untyped ref, bucket on the literal: left alone"
      (let [query (filters-query [:> [:expression "date"] [:absolute-datetime #t "2025-06-01" :month]])]
        (is (= query (optimize-query query)))))
    (testing "typed ref, same clause: rewritten into a range"
      (is (=? [[:>=
                {}
                [:expression {:base-type :type/DateTime, :temporal-unit (symbol "nil #_\"key is not present.\"")} "date"]
                [:absolute-datetime {} #t "2025-07-01" :default]]]
              (optimize-filters [:> [:expression "date" {:base-type :type/DateTime}]
                                 [:absolute-datetime #t "2025-06-01" :month]]))))
    ;; The hoisted form Pass 2.95 emits is `<ref bucketed by month> > "2025-06-01"`, and by the time
    ;; this middleware runs `wrap-value-literals` has turned that bare string into a `:day` literal
    ;; WITHOUT copying the ref's unit onto it - so the units disagree and nothing is optimized. Write
    ;; the literal as `:default` here instead and the clause *is* optimized: a different fact, pinned
    ;; under this test's name. Nor is this half about typing - the typed ref behaves identically.
    (testing "bucket on the ref: left alone whether or not the ref carries a type"
      (doseq [opts [{:temporal-unit :month}
                    {:base-type :type/DateTime, :temporal-unit :month}]]
        (let [query (filters-query [:> [:expression "date" opts] [:absolute-datetime #t "2025-06-01" :day]])]
          (is (= query (optimize-query query)) (pr-str opts)))))))

(deftest ^:parallel expression-ref-hoisted-bucket-needs-an-aligned-literal-test
  (testing (str "This middleware truncates BOTH sides of a comparison, so a literal sitting in the "
                "middle of its bucket costs a `field` ref nothing. It never fires on an `expression` "
                "ref, where only the column is truncated - so agent-lib repair's Pass 2.95 truncates "
                "the literal itself when it hoists a bucket onto a ref. Without that the hoisted "
                "clause asks a different question and answers it silently (BOT-2095).")
    (mt/dataset test-data
      (let [mp         (mt/metadata-provider)
            created-at (lib.metadata/field mp (mt/id :people :created_at))
            ;; `Ship` is `created_at` shifted by zero days, so the field-ref answer is the right one
            base       (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                           (lib/expression "Ship" (lib/datetime-add created-at 0 :day)))
            cnt        (fn [filter-clause]
                         (-> base
                             (lib/filter filter-clause)
                             (lib/aggregate (lib/count))
                             qp/process-query
                             mt/rows
                             ffirst))
            fld        (fn [unit] (lib/with-temporal-bucket (lib/ref created-at) unit))
            expr       (fn [unit] (lib/with-temporal-bucket (lib/expression-ref base "Ship") unit))]
        (doseq [[label ground-clause unaligned-clause aligned-clause]
                [["="
                  (lib/= (fld :month) "2018-06-15")
                  (lib/= (expr :month) "2018-06-15")
                  (lib/= (expr :month) "2018-06-01")]
                 ["<"
                  (lib/< (fld :month) "2018-06-15")
                  (lib/< (expr :month) "2018-06-15")
                  (lib/< (expr :month) "2018-06-01")]
                 [">="
                  (lib/>= (fld :month) "2018-06-15")
                  (lib/>= (expr :month) "2018-06-15")
                  (lib/>= (expr :month) "2018-06-01")]
                 ["between"
                  (lib/between (fld :month) "2018-06-15" "2018-09-20")
                  (lib/between (expr :month) "2018-06-15" "2018-09-20")
                  (lib/between (expr :month) "2018-06-01" "2018-09-01")]]]
          (testing label
            (let [ground (cnt ground-clause)]
              (is (pos? ground)
                  "the field-ref clause has to match some rows, or the comparison below is vacuous")
              (is (= ground (cnt aligned-clause))
                  "the aligned literal reproduces the field-ref answer")
              (is (not= ground (cnt unaligned-clause))
                  "the unaligned literal does not - this is the defect Pass 2.95 aligns away"))))
        ;; This is what licenses Pass 2.95 applying the alignment unconditionally instead of only
        ;; when the ref is an `expression` - the middleware truncates the literal for a `field` ref
        ;; anyway, so pre-truncating it cannot move the answer.
        (testing "aligning the literal is a no-op for a field ref"
          (doseq [[label aligned unaligned]
                  [["="       (lib/= (fld :month) "2018-06-01")        (lib/= (fld :month) "2018-06-15")]
                   ["!="      (lib/!= (fld :month) "2018-06-01")       (lib/!= (fld :month) "2018-06-15")]
                   ["<"       (lib/< (fld :month) "2018-06-01")        (lib/< (fld :month) "2018-06-15")]
                   ["<="      (lib/<= (fld :month) "2018-06-01")       (lib/<= (fld :month) "2018-06-15")]
                   [">"       (lib/> (fld :month) "2018-06-01")        (lib/> (fld :month) "2018-06-15")]
                   [">="      (lib/>= (fld :month) "2018-06-01")       (lib/>= (fld :month) "2018-06-15")]
                   ["quarter" (lib/= (fld :quarter) "2018-04-01")      (lib/= (fld :quarter) "2018-06-15")]
                   ["between" (lib/between (fld :month) "2018-06-01" "2018-09-01")
                    (lib/between (fld :month) "2018-06-15" "2018-09-20")]]]
            (testing label
              (is (= (cnt unaligned) (cnt aligned))))))))))

(deftest ^:parallel do-not-change-unit-of-relative-datetime-to-default-test
  (testing "Never change the unit of a relative datetime to :default. That would not make any sense."
    (is (=? {:database (meta/id)
             :stages   [{:source-table (meta/id :checkins)
                         :filters      [[:between
                                         {}
                                         [:field {:base-type :type/Date, :temporal-unit :default} (meta/id :checkins :date)]
                                         [:relative-datetime {} -30 :day]
                                         [:relative-datetime {} -1 :day]]]}]}
            (optimize-query
             {:database (meta/id)
              :type     :query
              :query    {:source-table (meta/id :checkins)
                         :filter       [:between
                                        [:field (meta/id :checkins :date) {:base-type :type/Date, :temporal-unit :day}]
                                        [:relative-datetime -30 :day]
                                        [:relative-datetime -1 :day]]}})))))

(deftest ^:parallel optimize-with-expression-ref-test
  (testing "Filtering a DATETIME expression by a DATE literal string should do something sane (#17807)"
    (are [t expected-lower expected-upper] (=? [:and
                                                {}
                                                [:>=
                                                 {}
                                                 [:expression
                                                  {:base-type     :type/DateTimeWithLocalTZ
                                                   :temporal-unit (symbol "nil #_\"key is not present.\"")}
                                                  "CC Created At"]
                                                 [:absolute-datetime {} expected-lower :default]]
                                                [:<
                                                 {}
                                                 [:expression
                                                  {:base-type     :type/DateTimeWithLocalTZ
                                                   :temporal-unit (symbol "nil #_\"key is not present.\"")}
                                                  "CC Created At"]
                                                 [:absolute-datetime {} expected-upper :default]]]
                                               (optimize-filter
                                                (lib/->mbql5
                                                 [:=
                                                  [:expression "CC Created At" {:base-type :type/DateTimeWithLocalTZ}]
                                                  [:absolute-datetime t :day]])))
      #t "2017-10-07"
      #t "2017-10-07"
      #t "2017-10-08"

      ;; this is what the values should look like AFTER we call wrap-value-literals
      (t/offset-date-time #t "2017-10-07T00:00:00-00:00")
      (t/offset-date-time #t "2017-10-07T00:00Z")
      (t/offset-date-time #t "2017-10-08T00:00Z"))))

(deftest ^:parallel optimize-with-expression-ref-test-2
  (testing ":between is inclusive"
    (is (=? [:and
             {}
             [:>=
              {}
              [:expression
               {:base-type :type/DateTimeWithLocalTZ, :temporal-unit (symbol "nil #_\"key is not present.\"")}
               "CC Created At"]
              [:absolute-datetime {} #t "2017-10-07" :default]]
             [:<
              {}
              [:expression
               {:base-type :type/DateTimeWithLocalTZ, :temporal-unit (symbol "nil #_\"key is not present.\"")}
               "CC Created At"]
              [:absolute-datetime {} #t "2017-10-09" :default]]]
            (optimize-filter
             (lib/->mbql5
              [:between
               [:expression "CC Created At" {:base-type :type/DateTimeWithLocalTZ}]
               [:absolute-datetime #t "2017-10-07" :day]
               [:absolute-datetime #t "2017-10-08" :day]]))))))

(deftest ^:parallel unoptimizable-test
  (testing "Do not barf when things are unoptimizable (#35582)"
    (doseq [operator [:= :!= :< :> :<= :>=]]
      (testing operator
        (let [clause (lib/->mbql5
                      [operator
                       [:field (meta/id :orders :created-at) {:base-type :type/DateTime, :temporal-unit :day}]
                       [:field (meta/id :people :created-at) {:base-type :type/DateTime, :temporal-unit :day}]])]
          (is (= clause
                 (optimize-filter clause))))))))

(deftest ^:parallel unoptimizable-test-2
  (testing "Do not barf when things are unoptimizable (#35582)"
    (testing :between
      (let [clause (lib/->mbql5
                    [:between
                     [:field (meta/id :orders   :created-at) {:base-type :type/DateTime, :temporal-unit :day}]
                     [:field (meta/id :people   :created-at) {:base-type :type/DateTime, :temporal-unit :day}]
                     [:field (meta/id :products :created-at) {:base-type :type/DateTime, :temporal-unit :day}]])]
        (is (= clause
               (optimize-filter clause)))))))

(defn- local-date= [expected-date]
  (fn [actual]
    (= (t/local-date expected-date) (t/local-date actual))))

(defn- temporal? [x]
  (instance? java.time.temporal.Temporal x))

(deftest ^:parallel ^:mb/driver-tests optimize-temporal-between-clauses-test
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

(deftest dst-transition-bounds-test
  (testing "Optimized temporal filter bounds use the report timezone offset at each bound across DST transitions (#90600)"
    (let [mp            (lib.tu/mock-metadata-provider
                         meta/metadata-provider
                         {:database (assoc meta/database :engine ::timezone-sql-driver)})
          created-at    (fn
                          ([] (meta/field-metadata :orders :created-at))
                          ([unit] (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) unit)))
          filter-params (fn [zone filter-clause]
                          (mt/with-report-timezone-id! zone
                            (->> (-> (lib/query mp (meta/table-metadata :orders))
                                     (lib/aggregate (lib/count))
                                     (lib/filter filter-clause)
                                     qp.compile/compile)
                                 :params
                                 (mapv str))))]
      (are [zone filter-clause expected-params] (= expected-params (filter-params zone filter-clause))
        ;; Spring forward in America/New_York (2024-03-10: -05:00 -> -04:00)
        "America/New_York" (lib/= (created-at) "2024-03-10")
        ["2024-03-10T00:00-05:00" "2024-03-11T00:00-04:00"]

        "America/New_York" (lib/= (created-at :week) "2024-03-10")
        ["2024-03-10T00:00-05:00" "2024-03-17T00:00-04:00"]

        "America/New_York" (lib/= (created-at :month) "2024-03-01")
        ["2024-03-01T00:00-05:00" "2024-04-01T00:00-04:00"]

        ;; Mid-month date after spring forward: lower bound must also use pre-DST offset
        "America/New_York" (lib/= (created-at :month) "2024-03-15")
        ["2024-03-01T00:00-05:00" "2024-04-01T00:00-04:00"]

        "America/New_York" (lib/= (created-at :quarter) "2024-01-01")
        ["2024-01-01T00:00-05:00" "2024-04-01T00:00-04:00"]

        ;; Fall back in America/New_York (2024-11-03: -04:00 -> -05:00)
        "America/New_York" (lib/= (created-at) "2024-11-03")
        ["2024-11-03T00:00-04:00" "2024-11-04T00:00-05:00"]

        "America/New_York" (lib/= (created-at :month) "2024-11-01")
        ["2024-11-01T00:00-04:00" "2024-12-01T00:00-05:00"]

        ;; Mid-month date after fall back: lower bound must use pre-DST offset
        "America/New_York" (lib/= (created-at :month) "2024-11-15")
        ["2024-11-01T00:00-04:00" "2024-12-01T00:00-05:00"]

        ;; Non-equality operators using upper/lower bounds
        "America/New_York" (lib/<= (created-at :day) "2024-03-10")
        ["2024-03-11T00:00-04:00"]

        "America/New_York" (lib/> (created-at :day) "2024-11-03")
        ["2024-11-04T00:00-05:00"]

        ;; Period without a DST transition keeps the same offset on both bounds
        "America/New_York" (lib/= (created-at :month) "2024-05-01")
        ["2024-05-01T00:00-04:00" "2024-06-01T00:00-04:00"]

        ;; Europe/Berlin spring forward (2024-03-31: +01:00 -> +02:00)
        "Europe/Berlin" (lib/= (created-at) "2024-03-31")
        ["2024-03-31T00:00+01:00" "2024-04-01T00:00+02:00"]

        ;; Explicit offset literal that does not match the report timezone is not shifted into a different offset
        "America/New_York" (lib/= (created-at :day) "2024-03-10T05:00:00Z")
        ["2024-03-10T00:00Z" "2024-03-11T00:00Z"]))))
