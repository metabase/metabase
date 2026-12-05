(ns ^:mb/driver-tests metabase.driver.redshift-smoke-test
  "The Redshift tests that run on PRs. A few dense queries over `test-data`, each touching as much of the driver as it
  can. It loads only `test-data`, in one JVM. A PR runs this instead of the full suite when it reaches Redshift only
  through QP, transforms or shared code; a PR that changes the driver, and every master and release-branch push, runs
  the full suite (`:mb/driver-tests`, which includes this namespace). See `./bin/mage -driver-decisions -h`.

  Each query builder takes a metadata provider and returns a query, so it runs on any driver; that is how the
  timezone-independent expectations were cross-checked against H2."
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

(defn- col [mp table field]
  (lib.metadata/field mp (mt/id table field)))

(defn orders-by-category-and-quarter
  "Implicit join through an FK, temporal bucketing, filtering, four kinds of aggregation, sorting and a limit."
  [mp]
  (let [created-at (col mp :orders :created_at)
        category   (-> (col mp :products :category)
                       (lib/with-join-alias nil)
                       (assoc :fk-field-id (mt/id :orders :product_id)))]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/filter (lib/between created-at "2019-01-01" "2019-12-31"))
        (lib/breakout category)
        (lib/breakout (lib/with-temporal-bucket created-at :quarter))
        (lib/aggregate (lib/count))
        (lib/aggregate (lib/sum (col mp :orders :quantity)))
        (lib/aggregate (lib/distinct (col mp :orders :user_id)))
        (lib/aggregate (lib/max (col mp :orders :discount)))
        (lib/order-by category :asc)
        (lib/limit 8))))

(defn venues-expressions
  "String, math and case expressions, a filter on an expression and an explicit join."
  [mp]
  (let [venues     (lib.metadata/table mp (mt/id :venues))
        categories (lib.metadata/table mp (mt/id :categories))
        q          (-> (lib/query mp venues)
                       (lib/join (-> (lib/join-clause categories
                                                      [(lib/= (col mp :venues :category_id)
                                                              (col mp :categories :id))])
                                     (lib/with-join-fields :none))))
        cat-name   (lib/with-join-alias (col mp :categories :name) "Categories")
        name-col   (col mp :venues :name)
        price      (col mp :venues :price)]
    (as-> q $q
      (lib/expression $q "label" (lib/concat (lib/upper (lib/substring name-col 1 4)) "-" (lib/lower cat-name)))
      (lib/expression $q "price_sq" (lib/power price 2))
      (lib/expression $q "price_band" (lib/case [[(lib/<= price 1) "cheap"]
                                                 [(lib/<= price 2) "mid"]]
                                        "pricey"))
      (lib/expression $q "lat_rounded" (lib/round (lib/* (col mp :venues :latitude) 10)))
      (lib/filter $q (lib/starts-with (lib/expression-ref $q "label") "BA"))
      (lib/with-fields $q [(col mp :venues :id)
                           (lib/expression-ref $q "label")
                           (lib/expression-ref $q "price_sq")
                           (lib/expression-ref $q "price_band")
                           (lib/expression-ref $q "lat_rounded")])
      (lib/order-by $q (col mp :venues :id)))))

(defn nested-checkins
  "A second stage over an aggregated first stage, filtering and sorting on the aggregate, with a temporal extract."
  [mp]
  (let [ts (col mp :checkins :date)
        q  (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
               (lib/breakout (lib/with-temporal-bucket ts :month-of-year))
               (lib/breakout (col mp :checkins :venue_id))
               (lib/aggregate (lib/count))
               lib/append-stage)
        [month-col _venue count-col] (lib/returned-columns q)]
    (-> q
        (lib/filter (lib/> count-col 2))
        (lib/breakout month-col)
        (lib/aggregate (lib/count))
        (lib/aggregate (lib/sum count-col))
        (lib/order-by month-col))))

(defn native-with-parameters
  "A native query with number, text and date template tags."
  [mp]
  (-> (lib/native-query mp (str "SELECT count(*) AS n, min(o.total) AS min_total"
                                " FROM {{orders}} o"
                                " WHERE o.quantity >= {{min_quantity}}"
                                " AND o.created_at >= {{since}}::date"
                                " AND {{source}} = 'smoke'"))
      (lib/with-template-tags
        {"orders"       {:type :table, :name "orders", :display-name "Orders", :table-id (mt/id :orders)}
         "min_quantity" {:type :number, :name "min_quantity", :display-name "Min quantity", :required true}
         "since"        {:type :date, :name "since", :display-name "Since", :required true}
         "source"       {:type :text, :name "source", :display-name "Source", :required true}})
      (assoc :parameters [{:type :number/=, :target [:variable [:template-tag "min_quantity"]], :value [10]}
                          {:type :date/single, :target [:variable [:template-tag "since"]], :value "2020-01-01"}
                          {:type :category, :target [:variable [:template-tag "source"]], :value "smoke"}])))

(def ^:private report-timezone "America/Los_Angeles")

(deftest ^:parallel describe-table-test
  (mt/test-driver :redshift
    (testing "sync's view of a table: names, database types and the primary key"
      (let [mp (mt/metadata-provider)]
        (is (= #{["id" "int4" true] ["name" "varchar" false] ["category_id" "int4" false]
                 ["latitude" "float8" false] ["longitude" "float8" false] ["price" "int4" false]}
               (into #{}
                     (map (juxt :name :database-type #(boolean (:pk? %))))
                     (:fields (driver/describe-table :redshift
                                                     (lib.metadata/database mp)
                                                     (lib.metadata/table mp (mt/id :venues)))))))))))

(deftest orders-by-category-and-quarter-test
  (mt/test-driver :redshift
    (mt/with-report-timezone-id! report-timezone
      (is (= [["Doohickey" "2019-01-01T00:00:00-08:00" 354 518 307 9.32]
              ["Doohickey" "2019-04-01T00:00:00-07:00" 333 1648 286 9.72]
              ["Doohickey" "2019-07-01T00:00:00-07:00" 346 1964 298 9.97]
              ["Doohickey" "2019-10-01T00:00:00-07:00" 319 1084 289 8.99]
              ["Gadget" "2019-01-01T00:00:00-08:00" 452 708 385 28.81]
              ["Gadget" "2019-04-01T00:00:00-07:00" 420 1968 351 9.03]
              ["Gadget" "2019-07-01T00:00:00-07:00" 445 2617 370 9.1]
              ["Gadget" "2019-10-01T00:00:00-07:00" 465 1709 392 8.8]]
             (mt/formatted-rows [str str int int int 2.0]
                                (qp/process-query (orders-by-category-and-quarter (mt/metadata-provider)))))))))

(deftest ^:parallel venues-expressions-test
  (mt/test-driver :redshift
    (is (= [[39 "BABY-bbq" 4.0 "mid" 340.0]
            [97 "BARN-late dining" 4.0 "mid" 341.0]]
           (mt/formatted-rows [int str 1.0 str 1.0]
                              (qp/process-query (venues-expressions (mt/metadata-provider))))))))

(deftest ^:parallel nested-checkins-test
  (mt/test-driver :redshift
    (is (= [[1 1 3] [2 1 3] [3 6 20] [4 7 22] [5 13 42] [6 7 23]
            [7 8 29] [8 5 15] [9 6 19] [10 9 32] [11 7 24] [12 1 3]]
           (mt/formatted-rows [int int int]
                              (qp/process-query (nested-checkins (mt/metadata-provider))))))))

(deftest ^:parallel native-with-parameters-test
  (mt/test-driver :redshift
    (is (= [[18 27.11]]
           (mt/formatted-rows [int 2.0]
                              (qp/process-query (native-with-parameters (mt/metadata-provider))))))))
