(ns ^:mb/driver-tests metabase.query-processor.breakout-test
  "Tests for the `:breakout` clause."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.breakout-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.query-processor.breakout-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.test-util :as lib.tu]
   [metabase.query-processor.middleware.add-remaps :as qp.add-remaps]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.test.data.dataset-definitions :as defs]
   [metabase.util :as u]))

(deftest ^:parallel single-column-with-breakout-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "single column"
      (testing "with breakout"
        (is (=? {:rows [[1 31] [2 70] [3 75] [4 77] [5 69] [6 70] [7 76] [8 81] [9 68] [10 78] [11 74] [12 59] [13 76] [14 62] [15 34]]
                 :cols [(qp.test-util/breakout-col :checkins :user_id)
                        (qp.test-util/aggregate-col :count)]}
                (qp.test-util/rows-and-cols
                 (mt/format-rows-by
                  [int int]
                  (mt/run-mbql-query checkins
                    {:aggregation [[:count]]
                     :breakout    [$user_id]
                     :order-by    [[:asc $user_id]]})))))))))

(deftest ^:parallel single-column-without-breakout-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "single column"
      (testing "without breakout"
        (testing "This should act as a \"distinct values\" query and return ordered results"
          (is (=? {:cols [(qp.test-util/breakout-col :checkins :user_id)]
                   :rows [[1] [2] [3] [4] [5] [6] [7] [8] [9] [10]]}
                  (qp.test-util/rows-and-cols
                   (mt/format-rows-by
                    [int]
                    (mt/run-mbql-query checkins
                      {:breakout [$user_id]
                       :limit    10}))))))))))

(deftest ^:parallel multiple-columns-without-order-by-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "multiple columns"
      (testing "without explicit order by"
        (testing "Fields should be implicitly ordered :ASC for all the fields in `breakout` that are not specified in `order-by`"
          (is (=? {:rows [[1 1 1] [1 5 1] [1 7 1] [1 10 1] [1 13 1] [1 16 1] [1 26 1] [1 31 1] [1 35 1] [1 36 1]]
                   :cols [(qp.test-util/breakout-col :checkins :user_id)
                          (qp.test-util/breakout-col :checkins :venue_id)
                          (qp.test-util/aggregate-col :count)]}
                  (qp.test-util/rows-and-cols
                   (mt/format-rows-by
                    [int int int]
                    (mt/run-mbql-query checkins
                      {:aggregation [[:count]]
                       :breakout    [$user_id $venue_id]
                       :limit       10}))))))))))

(deftest ^:parallel multiple-columns-with-order-by-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "multiple columns"
      (testing "with explicit order by"
        (testing "`breakout` should not implicitly order by any fields specified in `order-by`"
          (is (=? {:rows [[15 2 1] [15 3 1] [15 7 1] [15 14 1] [15 16 1] [15 18 1] [15 22 1] [15 23 2] [15 24 1] [15 27 1]]
                   :cols [(qp.test-util/breakout-col :checkins :user_id)
                          (qp.test-util/breakout-col :checkins :venue_id)
                          (qp.test-util/aggregate-col :count)]}
                  (qp.test-util/rows-and-cols
                   (mt/format-rows-by
                    [int int int]
                    (mt/run-mbql-query checkins
                      {:aggregation [[:count]]
                       :breakout    [$user_id $venue_id]
                       :order-by    [[:desc $user_id]]
                       :limit       10}))))))))))

(deftest ^:parallel internal-remapping-test
  (mt/test-drivers (mt/normal-drivers)
    (qp.store/with-metadata-provider (lib.tu/remap-metadata-provider
                                      (mt/metadata-provider)
                                      (mt/id :venues :category_id)
                                      (qp.test-util/field-values-from-def defs/test-data :categories :name))
      (let [{:keys [rows cols]} (qp.test-util/rows-and-cols
                                 (mt/format-rows-by
                                  [int int str]
                                  (mt/run-mbql-query venues
                                    {:aggregation [[:count]]
                                     :breakout    [$category_id]
                                     :limit       5})))]
        (is (=? [(assoc (qp.test-util/breakout-col :venues :category_id) :remapped_to "Category ID [internal remap]")
                 (qp.test-util/aggregate-col :count)
                 (#'qp.add-remaps/create-remapped-col "Category ID [internal remap]" (mt/format-name "category_id") :type/Text)]
                cols))
        (is (= [[2 8 "American"]
                [3 2 "Artisan"]
                [4 2 "Asian"]
                [5 7 "BBQ"]
                [6 2 "Bakery"]]
               rows))))))

(deftest ^:parallel order-by-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (qp.store/with-metadata-provider (lib.tu/remap-metadata-provider
                                      (mt/metadata-provider)
                                      (mt/id :venues :category_id)
                                      (mt/id :categories :name))
      (doseq [[sort-order expected] {:desc ["Wine Bar" "Thai" "Thai" "Thai" "Thai" "Steakhouse" "Steakhouse"
                                            "Steakhouse" "Steakhouse" "Southern"] :asc  ["American" "American" "American" "American" "American" "American" "American"
                                                                                         "American" "Artisan" "Artisan"]}]
        (testing (format "sort order = %s" sort-order)
          (is (= expected
                 (->> (mt/run-mbql-query venues
                        {:order-by [[sort-order $category_id]]
                         :limit    10})
                      qp.test-util/rows
                      (mapv last)))))))))

(deftest ^:parallel bin-single-column-20-bins-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (testing "Bin single column"
      (testing "20 bins"
        (is (= [[10.0 1] [32.0 4] [34.0 57] [36.0 29] [40.0 9]]
               (mt/formatted-rows
                [1.0 int]
                (mt/run-mbql-query venues
                  {:aggregation [[:count]]
                   :breakout    [[:field %latitude {:binning {:strategy :num-bins, :num-bins 20}}]]}))))))))

(deftest ^:parallel bin-single-column-3-bins-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (testing "Bin single column"
      (testing "3 bins"
        (is (= [[0.0 1] [20.0 90] [40.0 9]]
               (mt/formatted-rows
                [1.0 int]
                (mt/run-mbql-query venues
                  {:aggregation [[:count]]
                   :breakout    [[:field %latitude {:binning {:strategy :num-bins, :num-bins 3}}]]}))))))))

(deftest ^:parallel bin-two-columns-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (testing "Bin two columns"
      (is (= [[10.0 -170.0 1] [32.0 -120.0 4] [34.0 -120.0 57] [36.0 -125.0 29] [40.0 -75.0 9]]
             (mt/formatted-rows
              [1.0 1.0 int]
              (mt/run-mbql-query venues
                {:aggregation [[:count]]
                 :breakout    [[:field %latitude {:binning {:strategy :num-bins, :num-bins 20}}]
                               [:field %longitude {:binning {:strategy :num-bins, :num-bins 20}}]]})))))))

(deftest ^:parallel binning-default-to-8-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (testing "should default to 8 bins when number of bins isn't specified"
      (is (= [[10.0 1] [30.0 90] [40.0 9]]
             (mt/formatted-rows
              [1.0 int]
              (mt/run-mbql-query venues
                {:aggregation [[:count]]
                 :breakout    [[:field %latitude {:binning {:strategy :default}}]]})))))))

(deftest breakout-bin-width-setting-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (testing "should default to 8 bins when number of bins isn't specified"
      (mt/with-temporary-setting-values [breakout-bin-width 5.0]
        (is (= [[10.0 1] [30.0 61] [35.0 29] [40.0 9]]
               (mt/formatted-rows
                [1.0 int]
                (mt/run-mbql-query venues
                  {:aggregation [[:count]]
                   :breakout    [[:field %latitude {:binning {:strategy :default}}]]})))))
      (mt/with-temporary-setting-values [breakout-bin-width 1.0]
        (is (= [[33.0 4] [34.0 57]]
               (mt/formatted-rows
                [1.0 int]
                (mt/run-mbql-query venues
                  {:aggregation [[:count]]
                   :filter      [:and
                                 [:< $latitude 35]
                                 [:> $latitude 20]]
                   :breakout    [[:field %latitude {:binning {:strategy :default}}]]}))))))))

(deftest ^:parallel bin-width-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (testing "bin width"
      (is (= [[10.0 1] [33.0 4] [34.0 57] [37.0 29] [40.0 9]]
             (mt/formatted-rows
              [1.0 int]
              (mt/run-mbql-query venues
                {:aggregation [[:count]]
                 :breakout    [[:field %latitude {:binning {:strategy :bin-width, :bin-width 1}}]]})))))))

(deftest ^:parallel bin-width-float-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (testing "bin width"
      (testing "using a float"
        (is (= [[10.0 1] [32.5 61] [37.5 29] [40.0 9]]
               (mt/formatted-rows
                [1.0 int]
                (mt/run-mbql-query venues
                  {:aggregation [[:count]]
                   :breakout    [[:field %latitude {:binning {:strategy :bin-width, :bin-width 2.5}}]]}))))))))

(deftest ^:parallel binning-info-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (testing "Validate binning info is returned with the binning-strategy"
      (testing "binning-strategy = default"
        ;; base_type can differ slightly between drivers and it's really not important for the purposes of this test
        (is (=? (assoc (dissoc (qp.test-util/breakout-col :venues :latitude) :base_type :effective_type)
                       :binning_info {:min_value 10.0, :max_value 50.0, :num_bins 4, :bin_width 10.0, :binning_strategy :bin-width}
                       :field_ref    [:field (mt/id :venues :latitude) {:binning {:strategy  :bin-width
                                                                                  :min-value 10.0
                                                                                  :max-value 50.0
                                                                                  :num-bins  4
                                                                                  :bin-width 10.0}}]
                       :display_name "Latitude: 10°")
                (-> (mt/run-mbql-query venues
                      {:aggregation [[:count]]
                       :breakout    [[:field %latitude {:binning {:strategy :default}}]]})
                    qp.test-util/cols
                    first
                    (dissoc :base_type :effective_type))))))))

(deftest ^:parallel binning-info-test-2
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (testing "Validate binning info is returned with the binning-strategy"
      (testing "binning-strategy = num-bins: 5"
        (is (=? (assoc (dissoc (qp.test-util/breakout-col :venues :latitude) :base_type :effective_type)
                       :binning_info {:min_value 7.5, :max_value 45.0, :num_bins 5, :bin_width 7.5, :binning_strategy :num-bins}
                       :field_ref    [:field (mt/id :venues :latitude) {:binning {:strategy  :num-bins
                                                                                  :min-value 7.5
                                                                                  :max-value 45.0
                                                                                  :num-bins  5
                                                                                  :bin-width 7.5}}]
                       :display_name "Latitude: 5 bins")
                (-> (mt/run-mbql-query venues
                      {:aggregation [[:count]]
                       :breakout    [[:field %latitude {:binning {:strategy :num-bins, :num-bins 5}}]]})
                    qp.test-util/cols
                    first
                    (dissoc :base_type :effective_type))))))))

(deftest ^:parallel binning-error-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning)
    (qp.store/with-metadata-provider (lib.tu/merged-mock-metadata-provider
                                      (mt/metadata-provider)
                                      {:fields [{:id          (mt/id :venues :latitude)
                                                 :fingerprint {:type {:type/Number {:min nil, :max nil}}}}]})
      (is (=? {:status :failed
               :class  (partial = clojure.lang.ExceptionInfo)
               :error  "Unable to bin Field without a min/max value (missing or incomplete fingerprint)"}
              (qp/process-query
               (qp/userland-query
                (mt/mbql-query venues
                  {:aggregation [[:count]]
                   :breakout    [[:field %latitude {:binning {:strategy :default}}]]}))))))))

(defn- nested-venues-query [card-or-card-id]
  (mt/mbql-query nil
    {:source-table (str "card__" (u/the-id card-or-card-id))
     :aggregation  [[:count]]
     :breakout     [[:field
                     (mt/format-name :latitude)
                     {:base-type :type/Float, :binning {:strategy :num-bins, :num-bins 20}}]]}))

(deftest ^:parallel bin-nested-queries-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning :nested-queries)
    (testing "Binning should be allowed on nested queries that have result metadata"
      (qp.store/with-metadata-provider (qp.test-util/metadata-provider-with-cards-with-metadata-for-queries
                                        [(mt/mbql-query nil
                                           {:source-query {:source-table $$venues}})])
        (let [query (nested-venues-query 1)]
          (mt/with-native-query-testing-context query
            (is (= [[10.0 1] [32.0 4] [34.0 57] [36.0 29] [40.0 9]]
                   (mt/formatted-rows
                    [1.0 int]
                    (qp/process-query query))))))))))

(deftest bin-nested-queries-default-binning-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning :nested-queries)
    (testing "should be able to use :default binning in a nested query"
      (mt/with-temporary-setting-values [breakout-bin-width 5.0]
        (is (= [[10.0 1] [30.0 61] [35.0 29] [40.0 9]]
               (mt/formatted-rows
                [1.0 int]
                (mt/run-mbql-query venues
                  {:source-query
                   {:source-table $$venues
                    :aggregation  [[:count]]
                    :breakout     [[:field %latitude {:binning {:strategy :default}}]]}
                   :order-by [[:asc $latitude]]}))))))))

(deftest ^:parallel bin-nested-queries-no-fingerprint-test
  (mt/test-drivers (mt/normal-drivers-with-feature :binning :nested-queries)
    (testing "Binning is not supported when there is no fingerprint to determine boundaries"
      (qp.store/with-metadata-provider (-> (qp.test-util/metadata-provider-with-cards-for-queries
                                            [(mt/mbql-query venues)])
                                           (lib.tu/merged-mock-metadata-provider
                                            {:fields [{:id          (mt/id :venues :latitude)
                                                       :fingerprint nil}]}))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"\QUnable to bin Field without a min/max value (missing or incomplete fingerprint)\E"
             (qp.test-util/rows
              (qp/process-query
               (nested-venues-query 1)))))))))

(deftest ^:parallel field-in-breakout-and-fields-test
  (mt/test-drivers (mt/normal-drivers)
    (testing (str "if we include a Field in both breakout and fields, does the query still work? (Normalization should "
                  "be taking care of this) (#8760)")
      (is (= :completed
             (:status
              (mt/run-mbql-query venues
                {:breakout [$price]
                 :fields   [$price]})))))))

;;; TODO (Cam 8/6/25) -- move this and other binning-related tests to `binning-test`
(deftest ^:parallel binning-with-source-card-with-explicit-joins-test
  (testing "Make sure binning works with a source card that contains explicit joins"
    (mt/test-drivers (mt/normal-drivers-with-feature :binning :nested-queries :left-join)
      (mt/dataset test-data
        (let [source-card-query (mt/mbql-query orders
                                  {:joins  [{:source-table $$people
                                             :alias        "People"
                                             :condition    [:= $user_id [:field %people.id {:join-alias "People"}]]
                                             :fields       [[:field %people.longitude {:join-alias "People"}]
                                                            [:field %people.birth_date {:temporal-unit :default, :join-alias "People"}]]}
                                            {:source-table $$products
                                             :alias        "Products"
                                             :condition    [:= $product_id &Products.products.id]
                                             :fields       [&Products.products.price]}]
                                   :fields [[:field %id {:base-type :type/BigInteger}]]})]
          (qp.store/with-metadata-provider (qp.test-util/metadata-provider-with-cards-with-metadata-for-queries
                                            [source-card-query])
            (let [query            (-> (lib/query (qp.store/metadata-provider) (lib.metadata/card (qp.store/metadata-provider) 1))
                                       (lib/aggregate (lib/count)))
                  people-longitude (m/find-first #(= (:id %) (mt/id :people :longitude))
                                                 (lib/breakoutable-columns query))
                  _                (is (some? people-longitude))
                  binning-strategy (m/find-first #(= (:display-name %) "Bin every 20 degrees")
                                                 (lib/available-binning-strategies query people-longitude))
                  _                (is (some? binning-strategy))
                  query            (-> query
                                       (lib/breakout (lib/with-binning people-longitude binning-strategy)))]
              ;; only check the query for H2; other databases might name `LONGITUDE` differently
              (when (= driver/*driver* :h2)
                (is (=? {:stages [{:source-card 1
                                   :aggregation [[:count {}]]
                                   :breakout    [[:field
                                                  {:binning {:strategy :bin-width, :bin-width 20.0}}
                                                  "People__LONGITUDE"]]}]}
                        query)))
              (is (= [[-180.0 75]
                      [-160.0 383]
                      [-140.0 879]
                      [-120.0 3803]
                      [-100.0 11345]
                      [-80.0  2275]]
                     (mt/formatted-rows [1.0 int] (qp/process-query query)))))))))))

(deftest ^:parallel binning-with-source-card-with-explicit-joins-temporal-and-numeric-test
  (testing "Temporal bucketing and numeric binning work on explicitly-joined columns off a source card (metabase#15446, metabase#16675, metabase#16693)"
    (mt/test-drivers (mt/normal-drivers-with-feature :binning :nested-queries :left-join)
      (mt/dataset test-data
        (let [mp0               (mt/metadata-provider)
              field             (fn [t c] (lib.metadata/field mp0 (mt/id t c)))
              base              (lib/query mp0 (lib.metadata/table mp0 (mt/id :orders)))
              people            (lib.metadata/table mp0 (mt/id :people))
              products          (lib.metadata/table mp0 (mt/id :products))
              people-join       (-> (lib/join-clause people (lib/suggested-join-conditions base people))
                                    (lib/with-join-alias "People")
                                    (lib/with-join-fields [(lib/with-temporal-bucket (field :people :birth_date) :default)]))
              products-join     (-> (lib/join-clause products (lib/suggested-join-conditions base products))
                                    (lib/with-join-alias "Products")
                                    (lib/with-join-fields [(field :products :price)]))
              source-card-query (-> base
                                    (lib/join people-join)
                                    (lib/join products-join)
                                    (lib/with-fields [(field :orders :id)]))]
          (qp.store/with-metadata-provider (qp.test-util/metadata-provider-with-cards-with-metadata-for-queries
                                            [source-card-query])
            (let [query      (-> (lib/query (qp.store/metadata-provider) (lib.metadata/card (qp.store/metadata-provider) 1))
                                 (lib/aggregate (lib/count)))
                  birth-date (m/find-first #(= (:id %) (mt/id :people :birth_date))
                                           (lib/breakoutable-columns query))
                  price      (m/find-first #(= (:id %) (mt/id :products :price))
                                           (lib/breakoutable-columns query))
                  _          (is (some? birth-date))
                  _          (is (some? price))
                  query      (-> query
                                 (lib/breakout (lib/with-temporal-bucket birth-date :year))
                                 (lib/breakout (lib/with-binning price {:strategy :num-bins, :num-bins 50})))
                  result     (qp/process-query query)]
              (is (seq (mt/rows result)))
              (is (= ["People → Birth Date: Year" "Products → Price: 50 bins"]
                     (map :display_name (take 2 (mt/cols result))))))))))))

(deftest ^:parallel breakout-and-fields-test
  (mt/test-drivers (mt/normal-drivers)
    (testing "adding a breakout to a query with fields works"
      (let [mp (mt/metadata-provider)]
        (is (= [[2] [3] [4]]
               (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                   (lib/with-fields [(lib/ref (lib.metadata/field mp (mt/id :venues :id)))
                                     (lib/ref (lib.metadata/field mp (mt/id :venues :name)))])
                   (lib/breakout (lib.metadata/field mp (mt/id :venues :category_id)))
                   (lib/limit 3)
                   (qp/process-query)
                   (->> (mt/formatted-rows [int])))))))))

(deftest ^:parallel breakout-and-join-fields-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join)
    (testing "adding a breakout to a query with fields from joins works"
      (let [mp (mt/metadata-provider)]
        (is (= [["Doohickey"] ["Gadget"] ["Gizmo"]]
               (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                   (lib/with-fields [(lib/ref (lib.metadata/field mp (mt/id :orders :id)))
                                     (lib/ref (lib.metadata/field mp (mt/id :orders :total)))])
                   (lib/join (lib/join-clause (lib.metadata/table mp (mt/id :products))
                                              [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                                                      (-> (lib.metadata/field mp (mt/id :products :id))
                                                          (lib/with-join-alias "Products")))]))
                   (lib/breakout (lib.metadata/field mp (mt/id :products :category)))
                   (lib/limit 3)
                   (qp/process-query)
                   (->> (mt/formatted-rows [str])))))))))

(defmethod driver/database-supports? [::driver/driver ::breakout-with-expressions-test]
  [_driver _feature _database]
  true)

;;; FIXME: SQLite compiles `:floor` as `round(x - 0.5)`, which is -1 for 0.0, so the first rating bucket is wrong.
(defmethod driver/database-supports? [:sqlite ::breakout-with-expressions-test]
  [_driver _feature _database]
  false)

(deftest ^:parallel breakout-with-expressions-test
  (mt/test-drivers (mt/normal-drivers-with-feature :left-join :expressions :nested-queries
                                                   ::breakout-with-expressions-test)
    (let [mp    (lib.tu/mock-metadata-provider
                 (mt/metadata-provider)
                 {:cards [{:id            1
                           :type          :model
                           :name          "Model A"
                           :dataset-query (mt/mbql-query products
                                            {:source-table $$products
                                             :expressions  {"Rating Bucket" [:floor $products.rating]}})}
                          {:id            2
                           :type          :model
                           :dataset-query (mt/mbql-query orders
                                            {:source-table $$orders
                                             :joins        [{:source-table "card__1"
                                                             :alias        "model A - Product"
                                                             :fields       :all
                                                             :condition    [:=
                                                                            $orders.product_id
                                                                            [:field %products.id
                                                                             {:join-alias "model A - Product"}]]}]})}]})
          query (lib/query
                 mp
                 {:database (mt/id)
                  :stages   [{:lib/type    :mbql.stage/mbql
                              :source-card 2
                              :expressions [[:abs {:lib/expression-name "pivot-grouping"} 0]]
                              :aggregation [[:sum {:lib/uuid "06f3200a-519c-45fe-ab3a-35dfb44bb623"} [:field {:base-type :type/Number} (mt/format-name "subtotal")]]]
                              :breakout    [[:field {:base-type :type/Number, :join-alias "model A - Product"}
                                             "Rating Bucket"]
                                            [:expression {:base-type :type/Integer, :effective-type :type/Integer}
                                             "pivot-grouping"]]
                              :limit       3}]
                  :lib/type :mbql/query})]
      (is (= [[0.0 0 172500.71]
              [2.0 0 36791.99]
              [3.0 0 454525.88]]
             (mt/formatted-rows [1.0 int 2.0] (qp/process-query query)))))))

(deftest ^:parallel named-breakouts-test
  (mt/test-drivers (mt/normal-drivers-with-feature :basic-aggregations)
    (testing "breakouts named with `:name` come back under those names, and a later stage reads them by name"
      (let [mp         (mt/metadata-provider)
            created-at (lib.metadata/field mp (mt/id :orders :created_at))
            named      (fn [column column-name]
                         (lib.options/update-options (lib/ref column) assoc :name column-name))
            query      (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/breakout (named (lib/with-temporal-bucket created-at :month) "created_month"))
                           (lib/breakout (named (lib/with-temporal-bucket created-at :year) "created_year"))
                           (lib/aggregate (lib/count))
                           lib/append-stage)
            by-name    (fn [column-name]
                         (first (filter #(= column-name (:name %)) (lib/visible-columns query))))
            query      (-> query
                           (lib/breakout (by-name "created_year"))
                           (lib/aggregate (lib/sum (by-name "count"))))
            unnamed    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/breakout (lib/with-temporal-bucket created-at :year))
                           (lib/aggregate (lib/count)))]
        (is (= ["created_year" "sum"]
               (map :name (mt/cols (qp/process-query query)))))
        (testing "the yearly totals equal those of the same query without names"
          (is (= (mt/formatted-rows [str int] (qp/process-query unnamed))
                 (mt/formatted-rows [str int] (qp/process-query query)))))))))

(deftest ^:parallel named-implicitly-joined-breakouts-test
  (mt/test-drivers (mt/normal-drivers-with-feature :basic-aggregations :left-join)
    (testing "breakouts on implicitly joined fields of the same name come back under their names"
      (let [mp        (mt/metadata-provider)
            joined-id (fn [table fk]
                        (assoc (lib.metadata/field mp (mt/id table :id)) :fk-field-id (mt/id :checkins fk)))
            named     (fn [column column-name]
                        (lib.options/update-options (lib/ref column) assoc :name column-name))
            query     (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                          (lib/breakout (named (joined-id :users :user_id) "user_id"))
                          (lib/breakout (named (joined-id :venues :venue_id) "venue_id"))
                          (lib/aggregate (lib/count)))]
        (is (= ["user_id" "venue_id" "count"]
               (map :name (mt/cols (qp/process-query query)))))))))

(deftest ^:parallel filter-year-breakout-in-later-stage-test
  (mt/test-drivers (mt/normal-drivers-with-feature :basic-aggregations :nested-queries)
    (testing "a later stage filters a year breakout by date, since `:year` truncates to a date"
      (let [mp         (mt/metadata-provider)
            created-at (lib.metadata/field mp (mt/id :checkins :date))
            query      (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                           (lib/breakout (lib/with-temporal-bucket created-at :year))
                           (lib/aggregate (lib/count))
                           lib/append-stage)
            year       (first (lib/filterable-columns query))
            query      (lib/filter query (lib/>= year "2015-01-01"))]
        (is (=? [[#"2015-01-01.*" 267]]
                (mt/formatted-rows [str int] (qp/process-query query))))))))
