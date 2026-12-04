(ns ^:mb/driver-tests metabase.query-processor.middleware.parameters.mbql-test
  "Tests for *MBQL* parameter substitution."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.query-processor.middleware.parameters.mbql-test]}
                                                            metabase.test.data/query          {:namespaces [metabase.query-processor.middleware.parameters.mbql-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.middleware.parameters.mbql-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.convert :as lib.convert]
   [metabase.lib.core :as lib]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util.macros :as lib.tu.macros]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.middleware.parameters.mbql :as qp.mbql]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util.malli :as mu]))

(defn- expand-parameters
  "Expand the top-level `:parameters` of `query` into each of its stages, returning an MBQL 5 query. A legacy `query` is
  upgraded to MBQL 5 first."
  [query]
  (let [query  (cond->> query
                 (not (:lib/type query)) (lib/query meta/metadata-provider))
        params (:parameters query)]
    (reduce
     (fn [query stage-number]
       (lib/update-query-stage
        query
        stage-number
        (fn [stage]
          (qp.mbql/expand query
                          [:stages stage-number]
                          (cond-> stage
                            (not-empty params) (assoc :parameters params))))))
     (dissoc query :parameters)
     (range (count (:stages query))))))

(defn- expanded-query-with-filters
  "The MBQL 5 query we expect [[query-with-parameters]] to expand to, with `filter-clauses`."
  [& filter-clauses]
  {:database (meta/id)
   :stages   [{:source-table (meta/id :venues)
               :filters      (vec filter-clauses)
               :breakout     [[:field {} (meta/id :venues :price)]]}]})

(defn- query-with-parameters [& parameters]
  {:database   (meta/id)
   :type       :query
   :query      {:source-table (meta/id :venues)
                :breakout     [[:field (meta/id :venues :price) nil]]}
   :parameters (vec parameters)})

(deftest ^:parallel basic-test
  (testing "adding a simple parameter"
    (is (=? (expanded-query-with-filters
             [:= {} [:field {} (meta/id :venues :name)] "Cam's Toucannery"])
            (expand-parameters
             (query-with-parameters
              {:id   "abc123"
               :name   "foo"
               :type   "id"
               :target [:dimension [:field (meta/id :venues :name) nil]]
               :value  "Cam's Toucannery"}))))))

(deftest ^:parallel biginteger-test
  (testing "adding an id parameter with a biginteger value"
    (is (=? (expanded-query-with-filters
             [:= {} [:field {} (meta/id :orders :id)] 9223372036854775808])
            (expand-parameters
             (query-with-parameters
              {:id   "abc123"
               :name   "foo"
               :type   "id"
               :target [:dimension [:field (meta/id :orders :id) nil]]
               :value  "9223372036854775808"}))))))

(deftest ^:parallel multiple-filters-test
  (testing "each parameter adds its own filter after the existing ones, and the filters are AND-ed"
    (is (=? (expanded-query-with-filters
             [:= {} [:field {} (meta/id :venues :id)] 12]
             [:= {} [:field {} (meta/id :venues :name)] "Cam's Toucannery"]
             [:= {} [:field {} (meta/id :venues :id)] 999])
            (expand-parameters
             (-> (query-with-parameters
                  {:id   "abc123"
                   :name   "foo"
                   :type   :id
                   :target [:dimension [:field (meta/id :venues :name) nil] nil]
                   :value  "Cam's Toucannery"}
                  {:id   "def456"
                   :name   "bar"
                   :type   :category
                   :target [:dimension [:field (meta/id :venues :id) nil] {}]
                   :value  999})
                 (assoc-in [:query :filter] [:and [:= [:field (meta/id :venues :id) nil] 12]])))))))

(deftest ^:parallel multi-stage-test
  (testing "adding parameters to different stages"
    (is (=? {:stages [{:aggregation  [[:count {}]]
                       :breakout     [[:field {:temporal-unit :year} (meta/id :venues :price)]]
                       :filters      [[:=
                                       {}
                                       [:field {} (meta/id :venues :name)]
                                       "Cam's Toucannery"]]}
                      {:filters [[:> {}
                                  [:field {:base-type :type/Integer} "count"]
                                  0]
                                 [:<= {}
                                  [:field {:base-type :type/Integer} "count"]
                                  30]]}]}
            (expand-parameters
             (lib/query
              meta/metadata-provider
              (lib.tu.macros/mbql-5-query venues
                {:stages [{:aggregation [[:count {}]]
                           :breakout    [[:field {:temporal-unit :day} %price]]
                           :parameters  [{:id   "abc123"
                                          :name   "foo"
                                          :type   "id"
                                          ;; stage-number should get ignored by this
                                          ;; namespace; [[metabase.query-processor.middleware.parameters]] should decide
                                          ;; what to do with it.
                                          :target [:dimension [:field %name nil] {:stage-number 1000}]
                                          :value  "Cam's Toucannery"}
                                         {:value  "year"
                                          :type   :temporal-unit
                                          :id     "66cf9285"
                                          :target [:dimension
                                                   [:field %price {:base-type :type/DateTime, :temporal-unit :day}]
                                                   {:stage-number 1000}]}]}
                          {:filters    [[:>
                                         {}
                                         [:field {:base-type :type/Integer} "count"]
                                         0]]
                           :parameters [{:id   "def456"
                                         :name   "bar"
                                         :type   :number/<=
                                         :target [:dimension [:field "count" {:base-type :type/Integer}] {:stage-number 1}]
                                         :value  [30]}]}]})))))))

(deftest ^:parallel date-range-parameters-test
  (testing "date range parameters"
    (doseq [[value expected-filter-clause]
            {"past30days"            [:time-interval {:include-current false} [:field {} (meta/id :users :last-login)] -30 :day]
             "past30days~"           [:time-interval {:include-current true} [:field {} (meta/id :users :last-login)] -30 :day]
             "yesterday"             [:=
                                      {}
                                      [:field {:temporal-unit :day} (meta/id :users :last-login)]
                                      [:relative-datetime {} -1 :day]]
             "2014-05-10~2014-05-16" [:between
                                      {}
                                      [:field {:temporal-unit :day} (meta/id :users :last-login)]
                                      "2014-05-10"
                                      "2014-05-16"]}]
      (testing (format "value = %s" (pr-str value))
        (is (=? (expanded-query-with-filters expected-filter-clause)
                (expand-parameters
                 (query-with-parameters
                  {:id   "abc123"
                   :name   "foo"
                   :type   :date
                   :target [:dimension [:field (meta/id :users :last-login) nil]]
                   :value  value}))))))))

(deftest ^:parallel single-date-parameters-test
  (testing "absolute date parameters"
    (doseq [[value expected-filter-clause]
            {"2014-05-10"          [:= {} [:field {:temporal-unit :day} (meta/id :users :last-login)] "2014-05-10"]
             "2014-05-10T09:30:00" [:= {} [:field {:temporal-unit :minute} (meta/id :users :last-login)]
                                    "2014-05-10T09:30:00"]}]
      (testing (format "value = %s" (pr-str value))
        (is (=? (expanded-query-with-filters expected-filter-clause)
                (expand-parameters
                 (query-with-parameters
                  {:id   "abc123"
                   :name   "foo"
                   :type   :date/single
                   :target [:dimension [:field (meta/id :users :last-login) nil]]
                   :value  value}))))))))

(deftest ^:parallel before-after-date-parameters-test
  (testing "before and after parameters keep time"
    (are [value op unit expected-value] (=? (expanded-query-with-filters
                                             [op {} [:field {:temporal-unit unit} (meta/id :users :last-login)] expected-value])
                                            (expand-parameters
                                             (query-with-parameters
                                              {:id     "abc123"
                                               :name   "foo"
                                               :type   :date/all-options
                                               :target [:dimension [:field (meta/id :users :last-login) nil]]
                                               :value  value})))
      "~2014-05-10"          :< :day    "2014-05-10"
      "2014-05-10~"          :> :day    "2014-05-10"
      "~2014-05-10T09:30:00" :< :minute "2014-05-10T09:30:00"
      "2014-05-10T09:30:00~" :> :minute "2014-05-10T09:30:00")))

(deftest ^:parallel date-parameters-on-date-column-test
  (testing "time of date parameter is ignored for date-only column, which cannot be bucketed by minute"
    (are [value op expected-value] (=? (expanded-query-with-filters
                                        [op {} [:field {:temporal-unit :day} (meta/id :checkins :date)] expected-value])
                                       (expand-parameters
                                        (query-with-parameters
                                         {:id     "abc123"
                                          :name   "foo"
                                          :type   :date/all-options
                                          :target [:dimension [:field (meta/id :checkins :date) nil]]
                                          :value  value})))
      "~2014-05-10T09:30:00" :< "2014-05-10"
      "2014-05-10T09:30:00~" :> "2014-05-10"
      "2014-05-10T09:30:00"  := "2014-05-10"
      "2014-05-10~"          :> "2014-05-10")))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                END-TO-END TESTS                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

;; for some reason param substitution tests fail on Redshift so just don't run those for now
(defn- params-test-drivers []
  (disj (mt/normal-drivers) :redshift))

(deftest date-ranges-e2e-test
  (mt/test-drivers (params-test-drivers)
    (testing "check that date ranges work correctly"
      ;; Prevent an issue with Snowflake were a previous connection's report-timezone setting can affect this test's
      ;; results
      ;; TODO: Verify we still need the following expression in place. PR #36858 may have addressed that.
      ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
      #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
      (when (= :snowflake driver/*driver*)
        (driver/notify-database-updated driver/*driver* (mt/id)))
      (is (=? [[29]]
              (mt/formatted-rows
               [int]
               (qp/process-query
                (mt/query checkins
                  {:query      {:aggregation [[:count]]}
                   :parameters [{:id   "abc123"
                                 :name   "foo"
                                 :type   "date"
                                 :target [:dimension $date]
                                 :value  "2015-04-01~2015-05-01"}]}))))))))

(deftest ^:parallel ids-e2e-test
  (mt/test-drivers (params-test-drivers)
    (testing "check that IDs work correctly"
      (doseq [[message value] {"passed in as numbers" 100
                               "passed in as strings" "100"}]
        (testing message
          (is (=? [[1]]
                  (mt/formatted-rows
                   [int]
                   (qp/process-query
                    (mt/query checkins
                      {:query      {:aggregation [[:count]]}
                       :parameters [{:id   "abc123"
                                     :name   "foo"
                                     :type   :number
                                     :target [:dimension $id]
                                     :value  value}]}))))))))))

(deftest ^:parallel categories-e2e-test
  (mt/test-drivers (params-test-drivers)
    (testing "check that Categories work correctly (passed in as strings, as the frontend is wont to do; should get converted)"
      (is (=? [[6]]
              (mt/formatted-rows
               [int]
               (qp/process-query
                (mt/query venues
                  {:query      {:aggregation [[:count]]}
                   :parameters [{:name   "price"
                                 :type   :category
                                 :target $price
                                 :value  "4"}]}))))))))

(deftest ^:parallel operations-e2e-test
  (mt/test-drivers (params-test-drivers)
    (testing "check that operations works correctly"
      (let [f #(mt/formatted-rows
                [int]
                (qp/process-query %))]
        (testing "binary numeric"
          (is (=? [[78]]
                  (f (mt/query venues
                       {:query      {:aggregation [[:count]]}
                        :parameters [{:name   "price"
                                      :type   :number/between
                                      :target $price
                                      :value [2 5]}]})))))))))

(defmulti operations-e2e-test-2-expected-rows
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod operations-e2e-test-2-expected-rows :default
  [_driver]
  [[11]])

;;; TODO no idea why this count is off...
(doseq [driver [:mysql :sqlite :sqlserver]]
  (defmethod operations-e2e-test-2-expected-rows driver
    [_driver]
    [[12]]))

(deftest ^:parallel operations-e2e-test-2
  (mt/test-drivers (params-test-drivers)
    (testing "check that operations works correctly"
      (let [f #(mt/formatted-rows
                [int]
                (qp/process-query %))]
        (testing "unary string"
          (is (=? (operations-e2e-test-2-expected-rows driver/*driver*)
                  (f (mt/query venues
                       {:query      {:aggregation [[:count]]}
                        :parameters [{:name   "name"
                                      :type   :string/starts-with
                                      :target $name
                                      :value ["B"]}]})))))))))

(deftest ^:parallel basic-where-test
  (mt/test-drivers (params-test-drivers)
    (testing "test that we can inject a basic `WHERE field = value` type param"
      (testing "`:id` param type"
        (is (=? [[9 "Nils Gotam"]]
                (mt/formatted-rows
                 [int str]
                 (qp/process-query
                  (mt/query users
                    {:parameters [{:name   "id"
                                   :type   "id"
                                   :target $id
                                   :value  9}]})))))))))

(deftest ^:parallel basic-where-test-2
  (mt/test-drivers (params-test-drivers)
    (testing "test that we can inject a basic `WHERE field = value` type param"
      (testing "`:category` param type"
        (is (=? [[6]]
                (mt/formatted-rows
                 [int]
                 (qp/process-query
                  (mt/query venues
                    {:query      {:aggregation [[:count]]}
                     :parameters [{:name   "price"
                                   :type   :category
                                   :target $price
                                   :value  4}]})))))))))

(deftest ^:parallel basic-where-test-3
  (mt/test-drivers (params-test-drivers)
    (testing "test that we can inject a basic `WHERE field = value` type param"
      (testing "`:number/>=` param type"
        (is (=? [[78]]
                (mt/formatted-rows
                 [int]
                 (qp/process-query
                  (mt/query venues
                    {:query      {:aggregation [[:count]]}
                     :parameters [{:name   "price"
                                   :type   :number/>=
                                   :target $price
                                   :value  [2]}]})))))))))

;; Make sure that *multiple* values work. This feature was added in 0.28.0. You are now allowed to pass in an array of
;; parameter values instead of a single value, which should stick them together in a single MBQL `:=` clause, which
;; ends up generating a SQL `*or*` clause
(deftest ^:parallel multiple-values-test
  (testing "Make sure that *multiple* values work."
    (mt/test-drivers (params-test-drivers)
      (let [query (mt/query venues
                    {:query      {:aggregation [[:count]]}
                     :parameters [{:name   "price"
                                   :type   :category
                                   :target $price
                                   :value  [3 4]}]})]
        (is (=? [[19]]
                (mt/formatted-rows
                 [int]
                 (qp/process-query query))))))))

(deftest ^:parallel multiple-values-test-2
  (testing "Make sure that *multiple* values work."
    ;; now let's make sure the correct query is actually being generated for the same thing above... (NOTE: We're
    ;; only testing this with H2 because the SQL generated is simply too different between various SQL drivers. we
    ;; know the features are still working correctly because we're actually checking that we get the right result
    ;; from running the query above these tests are more of a sanity check to make sure the SQL generated is sane.)
    (testing "Make sure correct query is generated"
      (is (=? {:query  (str "SELECT COUNT(*) AS \"count\" "
                            "FROM \"PUBLIC\".\"VENUES\" "
                            "WHERE (\"PUBLIC\".\"VENUES\".\"PRICE\" = 3) OR (\"PUBLIC\".\"VENUES\".\"PRICE\" = 4)")
               :params nil}
              (qp.compile/compile
               (mt/query venues
                 {:query      {:aggregation [[:count]]}
                  :parameters [{:name   "price"
                                :type   :category
                                :target $price
                                :value  [3 4]}]})))))))

(deftest ^:parallel multiple-values-test-3
  (testing "Make sure multiple values with operators works"
    (mt/test-drivers (params-test-drivers)
      (let [query (mt/query venues
                    {:query      {:aggregation [[:count]]}
                     :parameters [{:name   "price"
                                   :type   :number/between
                                   :target $price
                                   :value  [3 4]}]})]
        (is (=? [[19]]
                (mt/formatted-rows
                 [int]
                 (qp/process-query query))))))))

(deftest ^:parallel multiple-values-test-4
  (testing "Make sure multiple values with operators works"
    (testing "Make sure correct query is generated"
      (is (=? {:query  (str "SELECT COUNT(*) AS \"count\" "
                            "FROM \"PUBLIC\".\"VENUES\" "
                            "WHERE \"PUBLIC\".\"VENUES\".\"PRICE\" BETWEEN 3 AND 4")
               :params nil}
              (qp.compile/compile
               (mt/query venues
                 {:query      {:aggregation [[:count]]}
                  :parameters [{:name   "price"
                                :type   :number/between
                                :target $price
                                :value  [3 4]}]})))))))

;; try it with date params as well. Even though there's no way to do this in the frontend AFAIK there's no reason we
;; can't handle it on the backend
(deftest ^:parallel date-params-test
  (is (=? {:query  ["SELECT"
                    "  COUNT(*) AS \"count\""
                    "FROM"
                    "  \"PUBLIC\".\"CHECKINS\""
                    "WHERE"
                    "  \"PUBLIC\".\"CHECKINS\".\"DATE\" BETWEEN ? AND ?"
                    "  OR \"PUBLIC\".\"CHECKINS\".\"DATE\" BETWEEN ? AND ?"]
           :params [#t "2014-06-01"
                    #t "2014-06-30"
                    #t "2015-06-01"
                    #t "2015-06-30"]}
          (-> (qp.compile/compile
               (mt/query checkins
                 {:query      {:aggregation [[:count]]}
                  :parameters [{:name   "date"
                                :type   "date/month-year"
                                :target $date
                                :value  ["2014-06" "2015-06"]}]}))
              (update :query #(str/split-lines (driver/prettify-native-form :h2 %)))))))

(defn- build-filter-clause [query param]
  (let [stage-path [:stages (dec (count (:stages query)))]]
    (#'qp.mbql/build-filter-clause query stage-path param)))

(deftest ^:parallel convert-ids-to-numbers-test
  (is (=? (lib.tu.macros/$ids venues
            [:= {} [:field {} %id] 1])
          (build-filter-clause
           (lib/query meta/metadata-provider (meta/table-metadata :venues))
           (lib.tu.macros/$ids venues
             {:type   :id
              :target [:dimension $id]
              :slug   "venue_id"
              :value  "1"
              :name   "Venue ID"})))
      "make sure that :id type params get converted to numbers when appropriate"))

(deftest ^:parallel handle-fk-forms-test
  (mt/test-drivers (params-test-drivers)
    (when (driver.u/supports? driver/*driver* :left-join (mt/db))
      (testing "Make sure we properly handle paramters that have `fk->` forms in `:dimension` targets (#9017)"
        (is (=? [[31 "Bludso's BBQ" 5 33.8894 -118.207 2]
                 [32 "Boneyard Bistro" 5 34.1477 -118.428 3]
                 [33 "My Brother's Bar-B-Q" 5 34.167 -118.595 2]
                 [35 "Smoke City Market" 5 34.1661 -118.448 1]
                 [37 "bigmista's barbecue" 5 34.118 -118.26 2]
                 [38 "Zeke's Smokehouse" 5 34.2053 -118.226 2]
                 [39 "Baby Blues BBQ" 5 34.0003 -118.465 2]]
                (mt/formatted-rows
                 :venues
                 (qp/process-query
                  (mt/query venues
                    {:query      {:order-by [[:asc $id]]}
                     :parameters [{:type   :id
                                   :target [:dimension $category_id->categories.name]
                                   :value  ["BBQ"]}]})))))))))

(deftest ^:parallel handle-fk-forms-test-2
  (mt/test-drivers (params-test-drivers)
    (when (driver.u/supports? driver/*driver* :left-join (mt/db))
      (testing "Operators work on fk"
        (is (=? [[31 "Bludso's BBQ" 5 33.8894 -118.207 2]
                 [32 "Boneyard Bistro" 5 34.1477 -118.428 3]
                 [33 "My Brother's Bar-B-Q" 5 34.167 -118.595 2]
                 [35 "Smoke City Market" 5 34.1661 -118.448 1]
                 [37 "bigmista's barbecue" 5 34.118 -118.26 2]
                 [38 "Zeke's Smokehouse" 5 34.2053 -118.226 2]
                 [39 "Baby Blues BBQ" 5 34.0003 -118.465 2]]
                (mt/formatted-rows
                 :venues
                 (qp/process-query
                  (mt/query venues
                    {:query      {:order-by [[:asc $id]]}
                     :parameters [{:type   :string/starts-with
                                   :target [:dimension $category_id->categories.name]
                                   :value  ["BB"]}]})))))))))

(deftest ^:parallel test-mbql-parameters
  (testing "Should be able to pass parameters in to an MBQL query"
    (letfn [(venues-with-price [param]
              (ffirst
               (mt/rows
                (mt/process-query
                 (merge (mt/mbql-query venues
                          {:aggregation [[:count]]})
                        {:parameters [(merge
                                       {:type   :category
                                        :target [:dimension [:field (mt/id :venues :price) nil]]}
                                       param)]})))))]
      (doseq [[price expected] {1 22
                                2 59}]
        (testing (format ":value = %d" price)
          (is (=? expected
                  (venues-with-price {:value price})))))
      (testing "Should use :default if :value is not specified"
        (is (=? 22
                (venues-with-price {:default 1}))))
      (testing "Should prefer :value over :default"
        (is (=? 59
                (venues-with-price {:default 1, :value 2})))))))

(deftest ^:parallel time-granularity-parameters-test
  (testing "time granularity parameters should update the matching clause in the breakouts and order-by clauses"
    (let [by-unit  (fn [unit]
                     [:field
                      (mt/id :orders :created_at)
                      {:base-type :type/DateTimeWithLocalTZ, :temporal-unit unit}])
          query    (merge (mt/mbql-query orders
                            {:aggregation  [[:count]]
                             :breakout     [(by-unit :day)
                                            (by-unit :month)]
                             :order-by     [[:asc (by-unit :month)]]})
                          {:parameters [{:type   :temporal-unit
                                         :target [:dimension (by-unit :month)]
                                         :value  :week}]})]
      (is (=? ["2016-04-30T00:00:00Z" "2016-04-24T00:00:00Z" 1]
              (first (mt/rows (mt/process-query query))))))))

(deftest ^:parallel param-targeting-explicit-join-column-test
  (testing "a param with a :dimension target carrying {:join-alias …} compiles to a filter on the explicitly-joined column (#43799)"
    (let [mp        meta/metadata-provider
          products  (meta/table-metadata :products)
          base      (lib/query mp (meta/table-metadata :orders))
          query     (lib/join base (-> (lib/join-clause products (lib/suggested-join-conditions base products))
                                       (lib/with-join-alias "Products")
                                       (lib/with-join-fields :all)))
          title-col (m/find-first #(and (= (:id %) (meta/id :products :title))
                                        (= (:lib/join-alias %) "Products"))
                                  (lib/visible-columns query))]
      (is (=? {:stages [{:filters [[:= {} [:field {:join-alias "Products"} (meta/id :products :title)] "Google"]]}]}
              (expand-parameters
               (assoc query :parameters
                      [{:type   :string/=
                        :value  ["Google"]
                        :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/ref title-col))]}])))))))

(deftest ^:parallel boolean-mbql-parameter-test
  (testing "a boolean/= param mapped to a boolean expression column expands to an equality filter on that expression"
    (let [mp    meta/metadata-provider
          query (as-> (lib/query mp (meta/table-metadata :products)) q
                  (lib/expression q "Bool" (lib/= (meta/field-metadata :products :id) 1))
                  (lib/with-fields q [(meta/field-metadata :products :id)
                                      (m/find-first #(= (:lib/expression-name %) "Bool")
                                                    (lib/visible-columns q))]))]
      (doseq [v [true false]]
        (testing (format "value = %s" (pr-str v))
          (is (=? {:stages [{:filters [[:= {} [:expression {:base-type :type/Boolean} "Bool"] v]]}]}
                  (expand-parameters
                   (assoc query :parameters
                          [{:type   :boolean/=
                            :value  [v]
                            :target [:dimension (lib.convert/->legacy-MBQL-ref (lib/expression-ref query "Bool"))]}])))))))))

(deftest ^:parallel duplicate-temporal-unit-params-same-breakout-test
  ;; NOTE: this pins CURRENT product behavior. The documented intent for #44684 is for the LAST param to take priority
  ;; (which would yield :year here), but that is not what the product does today for two params on the *same* breakout.
  (testing (str "two temporal-unit params on the same breakout: the FIRST matching param wins (:quarter) as a mechanical"
                " consequence of sequential expansion — each param retargets by matching the breakout's current unit, so"
                " once the first changes :month to :quarter the second (still targeting :month) no longer matches and is"
                " a no-op (#44684)")
    (let [mp         meta/metadata-provider
          created-at (meta/field-metadata :orders :created-at)
          month-ref  (fn [] (lib.convert/->legacy-MBQL-ref (lib/with-temporal-bucket (lib/ref created-at) :month)))
          query      (-> (lib/query mp (meta/table-metadata :orders))
                         (lib/aggregate (lib/count))
                         (lib/breakout (lib/with-temporal-bucket created-at :month)))]
      (is (=? {:stages [{:breakout [[:field {:temporal-unit :quarter} (meta/id :orders :created-at)]]}]}
              (expand-parameters
               (assoc query :parameters
                      [{:type :temporal-unit, :target [:dimension (month-ref)], :value :quarter}
                       {:type :temporal-unit, :target [:dimension (month-ref)], :value :year}])))))))

(deftest ^:parallel temporal-unit-param-disambiguates-same-column-breakouts-test
  (testing "two temporal-unit params retarget only the breakout matching their current unit (#46536, #46776)"
    (let [mp            meta/metadata-provider
          created-at    (meta/field-metadata :orders :created-at)
          bucket        (fn [u] (lib/with-temporal-bucket created-at u))
          ;; parameter :target dimensions carry LEGACY field refs even inside an MBQL 5 stage
          legacy-bucket (fn [u] (lib.convert/->legacy-MBQL-ref (lib/ref (bucket u))))
          query         (-> (lib/query mp (meta/table-metadata :orders))
                            (lib/aggregate (lib/count))
                            (lib/breakout (bucket :year))
                            (lib/breakout (bucket :month))
                            (lib/update-query-stage
                             0 assoc :parameters
                             [{:type   :temporal-unit
                               :value  "quarter"
                               :target [:dimension (legacy-bucket :year) {}]}
                              {:type   :temporal-unit
                               :value  "week"
                               :target [:dimension (legacy-bucket :month) {}]}]))]
      (is (=? {:stages [{:breakout [[:field {:temporal-unit :quarter} (meta/id :orders :created-at)]
                                    [:field {:temporal-unit :week}    (meta/id :orders :created-at)]]}]}
              (expand-parameters query))))))

(deftest ^:parallel temporal-unit-param-does-not-rewrite-join-condition-test
  (testing "a temporal-unit param only updates breakouts and order bys, not join conditions (#80098)"
    (let [mp         meta/metadata-provider
          created-at (meta/field-metadata :orders :created-at)
          query      (-> (lib/query mp (meta/table-metadata :orders))
                         (lib/join (lib/join-clause (meta/table-metadata :products)
                                                    [(lib/= (lib/with-temporal-bucket created-at :month)
                                                            (lib/with-temporal-bucket (meta/field-metadata :products :created-at) :month))]))
                         (lib/aggregate (lib/count))
                         (lib/breakout (lib/with-temporal-bucket created-at :month))
                         (lib/update-query-stage
                          0 assoc :parameters
                          [{:type   :temporal-unit
                            :value  "year"
                            :target [:dimension
                                     (lib.convert/->legacy-MBQL-ref (lib/ref (lib/with-temporal-bucket created-at :month)))
                                     {}]}]))]
      (is (=? {:stages [{:breakout [[:field {:temporal-unit :year} (meta/id :orders :created-at)]]
                         :joins    [{:conditions [[:= {}
                                                   [:field {:temporal-unit :month} (meta/id :orders :created-at)]
                                                   [:field {:temporal-unit :month} (meta/id :products :created-at)]]]}]}]}
              (expand-parameters query))))))

(deftest ^:parallel bigint-number-operators-test
  (testing "number operator params preserve type/BigInteger values without collapsing to a double (#5816)"
    (let [mp     meta/metadata-provider
          big    (biginteger "9223372036854775808")
          id-ref (lib.convert/->legacy-MBQL-ref (lib/ref (meta/field-metadata :orders :id)))]
      (doseq [[ptype value expected]
              [[:number/!=      [big]   [:!= {} [:field {:base-type :type/BigInteger} (meta/id :orders :id)] big]]
               [:number/>=      [big]   [:>= {} [:field {:base-type :type/BigInteger} (meta/id :orders :id)] big]]
               [:number/<=      [big]   [:<= {} [:field {:base-type :type/BigInteger} (meta/id :orders :id)] big]]
               [:number/between [0 big] [:between {} [:field {:base-type :type/BigInteger} (meta/id :orders :id)] 0 big]]]]
        (testing (pr-str ptype)
          (is (=? {:stages [{:filters [expected]}]}
                  (expand-parameters
                   (assoc (lib/query mp (meta/table-metadata :orders))
                          :parameters
                          [{:type   ptype
                            :value  value
                            :target [:dimension id-ref]}])))))))))

(deftest ^:parallel two-params-same-column-conjunction-test
  (testing "two params mapped to the same column AND-combine (intersection)"
    (let [mp      meta/metadata-provider
          cat-ref (lib.convert/->legacy-MBQL-ref (lib/ref (meta/field-metadata :products :category)))]
      (is (=? {:stages [{:filters [[:= {} [:field {:base-type :type/Text} (meta/id :products :category)] "Doohickey" "Gizmo"]
                                   [:= {} [:field {:base-type :type/Text} (meta/id :products :category)] "Gadget"]]}]}
              (expand-parameters
               (-> (lib/query mp (meta/table-metadata :products))
                   (lib/aggregate (lib/count))
                   (assoc :parameters
                          [{:type   :string/=
                            :value  ["Doohickey" "Gizmo"]
                            :target [:dimension cat-ref]}
                           {:type   :string/=
                            :value  ["Gadget"]
                            :target [:dimension cat-ref]}]))))))))

(deftest ^:parallel temporal-unit-allowlist-not-enforced-at-execution-test
  (testing "a :temporal_units allow-list on the parameter is not enforced when expanding the query"
    (let [mp         meta/metadata-provider
          created-at (meta/field-metadata :orders :created-at)
          month-ref  (lib.convert/->legacy-MBQL-ref (lib/ref (lib/with-temporal-bucket created-at :month)))
          query      (-> (lib/query mp (meta/table-metadata :orders))
                         (lib/aggregate (lib/count))
                         (lib/breakout (lib/with-temporal-bucket created-at :month)))]
      (is (=? {:stages [{:breakout [[:field {:temporal-unit :year} (meta/id :orders :created-at)]]}]}
              (expand-parameters
               ;; normalize the parameter the way API input is normalized: `:temporal_units` becomes `:temporal-units`
               (lib/query mp (assoc query :parameters
                                    [{:type           :temporal-unit
                                      :target         [:dimension month-ref]
                                      :value          :year
                                      :temporal_units [:month :quarter]}]))))))))

(defn- expand-stage-with-params
  "Expand `params` on stage 0 of a plain venues query, with no normalization in between."
  [& params]
  (let [query (lib/query meta/metadata-provider (meta/table-metadata :venues))]
    (qp.mbql/expand query [:stages 0] (assoc (lib/query-stage query 0) :parameters (vec params)))))

(deftest ^:parallel must-apply-parameter-fails-closed-test
  (testing "a must-apply parameter that cannot become a filter throws instead of being skipped"
    (let [price-target [:dimension [:field (meta/id :venues :price) nil]]]
      (doseq [[description param] {"nil value"           {:type :number/=, :target price-target, :value nil}
                                   "all-nil value"       {:type :number/=, :target price-target, :value [nil]}
                                   "several nil values"  {:type :string/=, :target price-target, :value [nil nil]}
                                   "no target"           {:type :number/=, :value [1]}
                                   "template-tag target" {:type :number/=, :target [:variable [:template-tag "price"]], :value [1]}}
              enforce?           [true false]]
        (testing (str description (when-not enforce? " (schema checks off, as in production)"))
          (let [expand #(expand-stage-with-params (assoc param :id "p1", :lib/must-apply? true))]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Filter `p1` must be applied, but it could not be"
                 (if enforce? (expand) (mu/disable-enforcement (expand)))))))
        (testing (str description " without the flag is skipped, as for an optional dashboard filter")
          (is (empty? (:filters (mu/disable-enforcement (expand-stage-with-params (assoc param :id "p1")))))))))))

(deftest must-apply-parameter-without-filter-clause-fails-closed-test
  (testing "a must-apply parameter whose filter clause cannot be built throws"
    (mt/with-dynamic-fn-redefs [qp.mbql/build-filter-clause (constantly nil)]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Filter `p1` must be applied, but it could not be"
           (expand-stage-with-params {:id           "p1"
                                      :type         :number/=
                                      :target       [:dimension [:field (meta/id :venues :price) nil]]
                                      :value        [1]
                                      :lib/must-apply? true}))))))

(deftest ^:parallel must-apply-parameter-applies-filter-test
  (testing "a must-apply parameter with a good value adds its filter as usual"
    (is (=? [[:= {} [:field {} (meta/id :venues :price)] 1]]
            (:filters (expand-stage-with-params {:id           "p1"
                                                 :type         :number/=
                                                 :target       [:dimension [:field (meta/id :venues :price) nil]]
                                                 :value        [1]
                                                 :lib/must-apply? true}))))))

(deftest ^:parallel false-value-is-not-replaced-by-default-test
  (testing "a parameter whose value is `false` filters on `false`, not on its default or as if it had no value"
    (doseq [must-apply? [true false]]
      (testing (str "must-apply? " must-apply?)
        (is (=? [[:= {} [:field {} (meta/id :venues :price)] false]]
                (:filters (mu/disable-enforcement
                            (expand-stage-with-params {:id              "p1"
                                                       :type            :category
                                                       :target          [:dimension [:field (meta/id :venues :price) nil]]
                                                       :value           false
                                                       :default         true
                                                       :lib/must-apply? must-apply?})))))))))
