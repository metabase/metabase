(ns metabase.lib.field.display-name-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.field.display-name :as lib.field.display-name]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.calculation :as lib.metadata.calculation]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]))

(deftest ^:parallel remove-replaced-bucket-name-test
  (let [names (fn [col temporal-unit binning]
                ((juxt :display-name :lib/original-display-name)
                 (lib.field.display-name/remove-replaced-bucket-name col temporal-unit binning)))
        month {:display-name "Created At: Month", :lib/original-display-name "Created At: Month", :inherited-temporal-unit :month}
        bins  {:display-name "Total: 10 bins", :lib/original-display-name "Total", :lib/original-binning {:strategy :num-bins, :num-bins 10}}]
    (testing "a new unit or binning replaces the earlier one"
      (is (= ["Created At" "Created At"] (names month :year nil)))
      (is (= ["Total" "Total"] (names bins nil {:strategy :num-bins, :num-bins 50}))))
    (testing "the earlier one stays without a new one"
      (is (= ["Created At: Month" "Created At: Month"] (names month nil nil) (names month :default nil)))
      (is (= ["Total: 10 bins" "Total"] (names bins nil nil))))))

(defn- names [cols]
  (map :display-name cols))

(defn- column-with-id [field-id cols]
  (m/find-first (comp #{field-id} :id) cols))

(def ^:private orders
  (lib/query meta/metadata-provider (meta/table-metadata :orders)))

(def ^:private orders-with-products
  (lib/join orders (lib/join-clause (meta/table-metadata :products)
                                    [(lib/= (meta/field-metadata :orders :product-id)
                                            (meta/field-metadata :products :id))])))

(deftest ^:parallel replaced-unit-or-binning-of-earlier-stage-or-card-test
  (testing "a new unit or binning replaces the name of the one that an earlier stage or a card added"
    (let [grouped (-> orders
                      (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :month))
                      (lib/breakout (lib/with-binning (meta/field-metadata :orders :total)
                                                      {:strategy :num-bins, :num-bins 10})))
          mp      (lib.tu/mock-metadata-provider
                   meta/metadata-provider
                   {:cards [{:id              1
                             :name            "Grouped orders"
                             :type            :question
                             :database-id     (meta/id)
                             :dataset-query   grouped
                             :result-metadata (binding [lib.metadata.calculation/*display-name-style* :long]
                                                (lib/returned-columns grouped))}]})]
      (doseq [[label query] {"earlier stage" (lib/append-stage grouped)
                             "card"          (lib/query mp (lib.metadata/card mp 1))}
              :let          [[created total] (lib/breakoutable-columns query)
                             by-year         (lib/with-temporal-bucket created :year)
                             in-50-bins      (lib/with-binning total {:strategy :num-bins, :num-bins 50})
                             expected        ["Created At: Year" "Total: 50 bins"]]]
        (testing label
          (is (= expected
                 (map #(:display-name (lib/display-info query %)) [by-year in-50-bins])))
          (is (= expected
                 (names (lib/returned-columns (-> query (lib/breakout by-year) (lib/breakout in-50-bins)))))))))))

(deftest ^:parallel names-of-earlier-stages-have-their-joins-test
  (testing "a ref to a column of an earlier stage has the name of its join, also if the ref is an old one"
    (let [category (meta/id :products :category)]
      (doseq [[join-name query options] [["Products" orders-with-products {:join-alias "Products"}]
                                         ["Product" orders {:source-field (meta/id :orders :product-id)}]]]
        (testing options
          (let [stage-1 (lib/breakout query (m/find-first #(and (= (:id %) category)
                                                                (not= (:lib/source %) :source/previous-stage))
                                                          (lib/breakoutable-columns query)))
                old-ref [:field (assoc options :lib/uuid (str (random-uuid))) category]]
            (is (= [(str join-name " → Category")]
                   (names (lib/returned-columns
                           (assoc-in (lib/append-stage stage-1) [:stages 1 :fields] [old-ref])))))))))))

(deftest ^:parallel columns-of-joined-query-have-long-names-test
  (testing "the columns of a query that is joined have the name of its own join"
    (let [product-id  (column-with-id (meta/id :products :id) (lib/visible-columns orders-with-products))
          joined      (-> orders-with-products
                          (lib/breakout (meta/field-metadata :orders :product-id))
                          (lib/aggregate (lib/distinct product-id)))
          reviews     (lib/query meta/metadata-provider (meta/table-metadata :reviews))
          query       (lib/join reviews (-> (lib/join-clause joined [(lib/= (meta/field-metadata :reviews :product-id)
                                                                            (first (lib/returned-columns joined)))])
                                            (lib/with-join-alias "Q")))
          column      (m/find-first (comp #{"count"} :name) (lib/visible-columns query))
          column-name (comp last names lib/returned-columns)
          expected    "Distinct values of Products → ID"]
      (is (= expected (:display-name (lib/display-info query column))))
      (is (= expected (column-name query)))
      (is (= expected (column-name (lib/breakout query column)))))))

(deftest ^:parallel name-of-card-column-without-display-name-test
  (testing "a column of a card whose saved metadata has no display name uses the original one"
    (let [mp    (lib.tu/mock-metadata-provider
                 meta/metadata-provider
                 {:cards [{:id              1
                           :name            "Card"
                           :type            :question
                           :database-id     (meta/id)
                           :dataset-query   (lib/native-query meta/metadata-provider "SELECT 1")
                           :result-metadata [{:lib/type                  :metadata/column
                                              :name                      "FOO_BAR"
                                              :base-type                 :type/Text
                                              :lib/original-display-name "Nice name"}]}]})
          query (lib/query mp (lib.metadata/card mp 1))]
      (is (= ["Nice name"]
             (map #(:display-name (lib/display-info query %)) (lib/visible-columns query)))))))
