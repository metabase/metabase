(ns metabase-enterprise.dependencies.calculation-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase-enterprise.dependencies.calculation :as calculation]
   [metabase.actions.core :as actions]
   [metabase.dashboards.dependencies :as dashboards.dependencies]
   [metabase.documents.dependencies :as documents.dependencies]
   [metabase.documents.prose-mirror :as prose-mirror]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.test :as mt]
   [metabase.transforms.test-util :as transforms.tu]
   [toucan2.core :as t2]))

(defn- calculate-deps
  "The dependencies of the row `entity` of `entity-type`, hydrated as the job hydrates it."
  [entity-type entity]
  (calculation/calculate-deps entity-type (first (calculation/hydrate-entities entity-type [entity]))))

(deftest ^:parallel upstream-deps-card-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)
        product-category (lib.metadata/field mp (mt/id :products :category))]
    (mt/with-temp [:model/Card {prod-card-id :id :as prod-card} {:dataset_query (lib/query mp products)}
                   :model/Card widget-card {:dataset_query (-> (lib/query mp (lib.metadata/card mp prod-card-id))
                                                               (lib/filter (lib/= product-category
                                                                                  "Widget")))}]
      (is (= {:card #{}
              :measure #{}
              :segment #{}
              :table #{products-id}}
             (calculate-deps :card prod-card)))
      (is (= {:card #{prod-card-id}
              :measure #{}
              :segment #{}
              :table #{}}
             (calculate-deps :card widget-card))))))

(deftest ^:parallel upstream-deps-card-join-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        orders-id (mt/id :orders)
        products (lib.metadata/table mp products-id)
        orders (lib.metadata/table mp orders-id)]
    (mt/with-temp [:model/Card {products-card-id :id :as products-card} {:dataset_query (lib/query mp products)}
                   :model/Card joined-card {:dataset_query (-> (lib/query mp (lib.metadata/card mp products-card-id))
                                                               (lib/join orders))}]
      (is (= {:card #{}
              :measure #{}
              :segment #{}
              :table #{products-id}}
             (calculate-deps :card products-card)))
      (is (= {:card #{products-card-id}
              :measure #{}
              :segment #{}
              :table #{orders-id}}
             (calculate-deps :card joined-card))))))

(deftest ^:parallel upstream-deps-card-implicit-join-fields-test
  (let [mp (mt/metadata-provider)
        checkins-id (mt/id :checkins)
        venues-id (mt/id :venues)
        users-id (mt/id :users)
        checkins (lib.metadata/table mp checkins-id)
        base-query (lib/query mp checkins)
        visible-cols (lib/visible-columns base-query)
        venue-name (lib.tu.notebook/find-col-with-spec base-query visible-cols "Venue" "Name")
        user-name (lib.tu.notebook/find-col-with-spec base-query visible-cols "User" "Name")]
    (mt/with-temp [:model/Card card {:dataset_query (lib/with-fields base-query [venue-name user-name])}]
      (is (= {:card #{}
              :measure #{}
              :segment #{}
              :table #{checkins-id venues-id users-id}}
             (calculate-deps :card card))))))

(deftest ^:parallel upstream-deps-metric-curated-dimensions-test
  (testing "the tables that the curated dimensions of a metric map to are dependencies, even when the base query
            doesn't reference them"
    (let [mp            (mt/metadata-provider)
          venues-id     (mt/id :venues)
          categories-id (mt/id :categories)
          base-query    (-> (lib/query mp (lib.metadata/table mp venues-id))
                            (lib/aggregate (lib/count)))
          dimension     (fn [curated-dimension]
                          (assoc curated-dimension :id (str (random-uuid)), :name (:column curated-dimension)))]
      (mt/with-temp [:model/Card curated {:type               :metric
                                          :dataset_query      base-query
                                          ;; `CATEGORIES.NAME` is reached through the foreign key `VENUES.CATEGORY_ID`.
                                          :curated_dimensions [(dimension {:column "PRICE"})
                                                               (dimension {:column "NAME", :fk "CATEGORY_ID"})]}
                     :model/Card orphaned {:type               :metric
                                           :dataset_query      base-query
                                           :curated_dimensions [(dimension {:column "NO_SUCH_COLUMN"
                                                                            :fk     "CATEGORY_ID"})]}
                     :model/Card blank    {:type          :metric
                                           :dataset_query base-query}]
        (is (= {:card    #{}
                :measure #{}
                :segment #{}
                :table   #{venues-id categories-id}}
               (calculate-deps :card curated))
            "the mapped column's table (categories) is a dependency alongside the query's own table (venues)")
        (testing "a dimension whose column is gone maps to no table"
          (is (= #{venues-id}
                 (:table (calculate-deps :card orphaned)))))
        (testing "a metric with no curated dimensions depends on the tables of its query"
          (is (= #{venues-id}
                 (:table (calculate-deps :card blank)))))))))

(deftest ^:parallel upstream-deps-card-implicit-join-filter-test
  (let [mp (mt/metadata-provider)
        checkins-id (mt/id :checkins)
        venues-id (mt/id :venues)
        checkins (lib.metadata/table mp checkins-id)
        base-query (lib/query mp checkins)
        filterable-cols (lib/filterable-columns base-query)
        venue-name (lib.tu.notebook/find-col-with-spec base-query filterable-cols "Venue" "Name")]
    (mt/with-temp [:model/Card card {:dataset_query (lib/filter base-query (lib/= venue-name "Bird's Nest"))}]
      (is (= {:card #{}
              :measure #{}
              :segment #{}
              :table #{checkins-id venues-id}}
             (calculate-deps :card card))))))

(deftest ^:parallel upstream-deps-card-implicit-join-breakout-test
  (let [mp (mt/metadata-provider)
        checkins-id (mt/id :checkins)
        venues-id (mt/id :venues)
        checkins (lib.metadata/table mp checkins-id)
        base-query (lib/query mp checkins)
        breakoutable-cols (lib/breakoutable-columns base-query)
        venue-name (lib.tu.notebook/find-col-with-spec base-query breakoutable-cols "Venue" "Name")]
    (mt/with-temp [:model/Card card {:dataset_query (lib/breakout base-query venue-name)}]
      (is (= {:card #{}
              :measure #{}
              :segment #{}
              :table #{checkins-id venues-id}}
             (calculate-deps :card card))))))

(deftest ^:parallel upstream-deps-card-implicit-join-aggregation-test
  (let [mp (mt/metadata-provider)
        checkins-id (mt/id :checkins)
        venues-id (mt/id :venues)
        checkins (lib.metadata/table mp checkins-id)
        base-query (lib/query mp checkins)
        visible-cols (lib/visible-columns base-query)
        venue-price (lib.tu.notebook/find-col-with-spec base-query visible-cols "Venue" "Price")]
    (mt/with-temp [:model/Card card {:dataset_query (lib/aggregate base-query (lib/sum venue-price))}]
      (is (= {:card #{}
              :measure #{}
              :segment #{}
              :table #{checkins-id venues-id}}
             (calculate-deps :card card))))))

(deftest ^:parallel upstream-deps-card-implicit-join-order-by-test
  (let [mp (mt/metadata-provider)
        checkins-id (mt/id :checkins)
        venues-id (mt/id :venues)
        checkins (lib.metadata/table mp checkins-id)
        base-query (lib/query mp checkins)
        orderable-cols (lib/orderable-columns base-query)
        venue-name (lib.tu.notebook/find-col-with-spec base-query orderable-cols "Venue" "Name")]
    (mt/with-temp [:model/Card card {:dataset_query (lib/order-by base-query venue-name)}]
      (is (= {:card #{}
              :measure #{}
              :segment #{}
              :table #{checkins-id venues-id}}
             (calculate-deps :card card))))))

(deftest ^:parallel upstream-deps-transform-implicit-join-fields-test
  (mt/with-premium-features #{:transforms-basic}
    (let [mp (mt/metadata-provider)
          checkins-id (mt/id :checkins)
          venues-id (mt/id :venues)
          users-id (mt/id :users)
          checkins (lib.metadata/table mp checkins-id)
          base-query (lib/query mp checkins)
          visible-cols (lib/visible-columns base-query)
          venue-name (lib.tu.notebook/find-col-with-spec base-query visible-cols "Venue" "Name")
          user-name (lib.tu.notebook/find-col-with-spec base-query visible-cols "User" "Name")
          query (lib/with-fields base-query [venue-name user-name])]
      (mt/with-temp [:model/Transform transform {:name "Test Transform"
                                                 :source {:type :query
                                                          :query query}
                                                 :target {:type   "table"
                                                          :schema "PUBLIC"
                                                          :name   "test_output"}}]
        (is (= {:card #{}
                :measure #{}
                :segment #{}
                :table #{checkins-id venues-id users-id}}
               (calculate-deps :transform transform)))))))

(deftest ^:parallel upstream-deps-transform-implicit-join-breakout-test
  (mt/with-premium-features #{:transforms-basic}
    (let [mp (mt/metadata-provider)
          checkins-id (mt/id :checkins)
          venues-id (mt/id :venues)
          checkins (lib.metadata/table mp checkins-id)
          base-query (lib/query mp checkins)
          breakoutable-cols (lib/breakoutable-columns base-query)
          venue-name (lib.tu.notebook/find-col-with-spec base-query breakoutable-cols "Venue" "Name")
          query (-> base-query
                    (lib/breakout venue-name)
                    (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Transform transform {:name "Test Transform"
                                                 :source {:type :query
                                                          :query query}
                                                 :target {:type   "table"
                                                          :schema "PUBLIC"
                                                          :name   "test_output"}}]
        (is (= {:card #{}
                :measure #{}
                :segment #{}
                :table #{checkins-id venues-id}}
               (calculate-deps :transform transform)))))))

(deftest ^:parallel upstream-deps-transform-implicit-join-aggregation-test
  (mt/with-premium-features #{:transforms-basic}
    (let [mp (mt/metadata-provider)
          checkins-id (mt/id :checkins)
          venues-id (mt/id :venues)
          checkins (lib.metadata/table mp checkins-id)
          base-query (lib/query mp checkins)
          visible-cols (lib/visible-columns base-query)
          venue-price (lib.tu.notebook/find-col-with-spec base-query visible-cols "Venue" "Price")
          query (-> base-query
                    (lib/aggregate (lib/sum venue-price)))]
      (mt/with-temp [:model/Transform transform {:name "Test Transform"
                                                 :source {:type :query
                                                          :query query}
                                                 :target {:type   "table"
                                                          :schema "PUBLIC"
                                                          :name   "test_output"}}]
        (is (= {:card #{}
                :measure #{}
                :segment #{}
                :table #{checkins-id venues-id}}
               (calculate-deps :transform transform)))))))

(deftest ^:parallel upstream-deps-python-transform-test
  (mt/with-premium-features #{:transforms-basic}
    (let [products-id (mt/id :products)
          orders-id (mt/id :orders)]
      (mt/with-temp [:model/Transform transform {:name "Test Transform"
                                                 :source {:type :python
                                                          :source-tables [(transforms.tu/source-table-entry "PRODUCTS" products-id)
                                                                          (transforms.tu/source-table-entry "ORDERS" orders-id)]
                                                          :source-database (mt/id)
                                                          :body "..."}
                                                 :target {:type   "table"
                                                          :schema "PUBLIC"
                                                          :name   "test_output"}}]
        (is (= {:table #{products-id orders-id}}
               (calculate-deps :transform transform)))))))

(deftest ^:parallel upstream-deps-native-transform-with-table-tag-test
  (testing "GHY-3258: native transform with a table template tag should include the table in dependencies"
    (mt/with-premium-features #{:transforms-basic}
      (let [mp          (mt/metadata-provider)
            products-id (mt/id :products)
            query       (-> (lib/native-query mp "invalid query {{products_table}}")
                            (lib/with-template-tags {"products_table" {:type         :table
                                                                       :table-id     products-id
                                                                       :name         "products_table"
                                                                       :display-name "Products Table"}}))]
        (mt/with-temp [:model/Transform transform {:name   "Table Tag Transform"
                                                   :source {:type  :query
                                                            :query query}
                                                   :target {:type   "table"
                                                            :schema "PUBLIC"
                                                            :name   "test_output"}}]
          (is (=? {:table #(contains? % products-id)} (calculate-deps :transform transform))))))))

(deftest ^:parallel upstream-deps-card-native-with-parameter-source-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)
        category-field (lib.metadata/field mp (mt/id :products :category))]
    (mt/with-temp [:model/Card {category-values-card-id :id :as category-values-card}
                   {:dataset_query (-> (lib/query mp products)
                                       (lib/aggregate (lib/count))
                                       (lib/breakout category-field))}
                   :model/Card native-card
                   {:database_id (mt/id)
                    :dataset_query {:database (mt/id)
                                    :type :native
                                    :native {:query "SELECT * FROM PRODUCTS WHERE CATEGORY = {{category}}"
                                             :template-tags {"category" {:id "category-id"
                                                                         :name "category"
                                                                         :display-name "Category"
                                                                         :type :dimension
                                                                         :field-id  (mt/id :products :category)
                                                                         :widget-type :string/=
                                                                         :default nil}}}}
                    :parameters [{:id "category-param"
                                  :type "category"
                                  :values_source_type "card"
                                  :values_source_config {:card_id category-values-card-id}}]}]
      (is (= {:card #{}
              :measure #{}
              :segment #{}
              :table #{products-id}}
             (calculate-deps :card category-values-card)))
      (is (= {:card #{category-values-card-id}
              :table #{products-id}}
             (calculate-deps :card native-card))))))

(deftest ^:parallel upstream-deps-dashboard-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)]
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/query mp products)}
                   :model/Dashboard {dashboard-id :id :as dashboard} {}
                   :model/DashboardCard _ {:dashboard_id dashboard-id
                                           :card_id card-id}]
      (let [dashboard (-> dashboard
                          (t2/hydrate :dashcards))]
        (is (= {:card #{card-id}
                :dashboard #{}}
               (calculate-deps :dashboard dashboard)))))))

(deftest ^:parallel upstream-deps-dashboard-with-series-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        orders-id (mt/id :orders)
        products (lib.metadata/table mp products-id)
        orders (lib.metadata/table mp orders-id)]
    (mt/with-temp [:model/Card {main-card-id :id} {:dataset_query (lib/query mp products)}
                   :model/Card {series-card-id :id} {:dataset_query (lib/query mp orders)}
                   :model/Dashboard {dashboard-id :id :as dashboard} {}
                   :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                           :card_id main-card-id}
                   :model/DashboardCardSeries _ {:dashboardcard_id dashcard-id
                                                 :card_id series-card-id
                                                 :position 0}]
      (let [dashboard (t2/hydrate dashboard [:dashcards :series])]
        (is (= {:card #{main-card-id series-card-id}
                :dashboard #{}}
               (calculate-deps :dashboard dashboard)))))))

(deftest ^:parallel upstream-deps-dashboard-with-parameter-source-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)
        category-field (lib.metadata/field mp (mt/id :products :category))]
    (mt/with-temp [:model/Card {category-values-card-id :id} {:dataset_query (-> (lib/query mp products)
                                                                                 (lib/aggregate (lib/count))
                                                                                 (lib/breakout category-field))}
                   :model/Card {filtered-card-id :id} {:dataset_query (lib/query mp products)}
                   :model/Dashboard {dashboard-id :id} {:parameters [{:id "category-param"
                                                                      :type "category"
                                                                      :values_source_type "card"
                                                                      :values_source_config {:card_id category-values-card-id}}]}
                   :model/DashboardCard _ {:dashboard_id dashboard-id
                                           :card_id filtered-card-id}]
      (let [dashcards (t2/select :model/DashboardCard :dashboard_id dashboard-id)
            dashboard (-> (t2/select-one :model/Dashboard :id dashboard-id)
                          (assoc :dashcards dashcards))]
        (is (= {:card #{filtered-card-id category-values-card-id}
                :dashboard #{}}
               (calculate-deps :dashboard dashboard)))))))

(deftest ^:parallel upstream-deps-dashboard-with-click-behavior-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)]
    (mt/with-temp [:model/Card {count-card-id :id} {:dataset_query (-> (lib/query mp products)
                                                                       (lib/aggregate (lib/count)))
                                                    :display :scalar}
                   :model/Card {target-card-id :id} {:dataset_query (lib/query mp products)}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dashboard-id
                                           :card_id count-card-id
                                           :visualization_settings {:click_behavior {:type "link"
                                                                                     :linkType "question"
                                                                                     :targetId target-card-id}}}]
      (let [dashcards (t2/select :model/DashboardCard :dashboard_id dashboard-id)
            dashboard {:id dashboard-id
                       :dashcards dashcards}]
        (is (= {:card #{count-card-id target-card-id}
                :dashboard #{}}
               (calculate-deps :dashboard dashboard)))))))

(deftest ^:parallel upstream-deps-dashboard-with-column-click-behavior-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)
        category-field (lib.metadata/field mp (mt/id :products :category))]
    (mt/with-temp [:model/Card {table-card-id :id} {:dataset_query (-> (lib/query mp products)
                                                                       (lib/breakout category-field)
                                                                       (lib/aggregate (lib/count)))
                                                    :display :table}
                   :model/Card {target-card-id :id} {:dataset_query (lib/query mp products)}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dashboard-id
                                           :card_id table-card-id
                                           :visualization_settings {:column_settings {"[\"name\",\"CATEGORY\"]" {:click_behavior {:type "link"
                                                                                                                                  :linkType "question"
                                                                                                                                  :targetId target-card-id}}}}}]
      (let [dashcards (t2/select :model/DashboardCard :dashboard_id dashboard-id)
            dashboard {:id dashboard-id
                       :dashcards dashcards}]
        (is (= {:card #{table-card-id target-card-id}
                :dashboard #{}}
               (calculate-deps :dashboard dashboard)))))))

(deftest ^:parallel upstream-deps-dashboard-with-dashboard-click-behavior-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)]
    (mt/with-temp [:model/Card {count-card-id :id} {:dataset_query (-> (lib/query mp products)
                                                                       (lib/aggregate (lib/count)))
                                                    :display :scalar}
                   :model/Dashboard {target-dashboard-id :id} {}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dashboard-id
                                           :card_id count-card-id
                                           :visualization_settings {:click_behavior {:type "link"
                                                                                     :linkType "dashboard"
                                                                                     :targetId target-dashboard-id}}}]
      (let [dashcards (t2/select :model/DashboardCard :dashboard_id dashboard-id)
            dashboard {:id dashboard-id
                       :dashcards dashcards}]
        (is (= {:card #{count-card-id}
                :dashboard #{target-dashboard-id}}
               (calculate-deps :dashboard dashboard)))))))

(deftest ^:parallel upstream-deps-dashboard-with-column-dashboard-click-behavior-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)
        category-field (lib.metadata/field mp (mt/id :products :category))]
    (mt/with-temp [:model/Card {table-card-id :id} {:dataset_query (-> (lib/query mp products)
                                                                       (lib/breakout category-field)
                                                                       (lib/aggregate (lib/count)))
                                                    :display :table}
                   :model/Dashboard {target-dashboard-id :id} {}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dashboard-id
                                           :card_id table-card-id
                                           :visualization_settings {:column_settings {"[\"name\",\"CATEGORY\"]" {:click_behavior {:type "link"
                                                                                                                                  :linkType "dashboard"
                                                                                                                                  :targetId target-dashboard-id}}}}}]
      (let [dashcards (t2/select :model/DashboardCard :dashboard_id dashboard-id)
            dashboard {:id dashboard-id
                       :dashcards dashcards}]
        (is (= {:card #{table-card-id}
                :dashboard #{target-dashboard-id}}
               (calculate-deps :dashboard dashboard)))))))

(deftest ^:parallel upstream-deps-document-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)]
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/query mp products)}
                   :model/Card {embedded-card-id :id} {:dataset_query (lib/query mp products)}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/Document document {:content_type "application/json+vnd.prose-mirror"
                                             :document {:type "doc"
                                                        :content [{:type "paragraph"
                                                                   :content [{:type "smartLink"
                                                                              :attrs {:entityId card-id
                                                                                      :model "card"}}
                                                                             {:type "smartLink"
                                                                              :attrs {:entityId dashboard-id
                                                                                      :model "dashboard"}}
                                                                             {:type "smartLink"
                                                                              :attrs {:entityId products-id
                                                                                      :model "table"}}]}
                                                                  {:type "cardEmbed"
                                                                   :attrs {:id embedded-card-id}}]}}]
      (is (= {:card #{card-id embedded-card-id}
              :dashboard #{dashboard-id}
              :table #{products-id}}
             (calculate-deps :document document))))))

(deftest ^:parallel upstream-deps-document-placeholder-ids-test
  (testing "nil/zero placeholder ids in smartLink and cardEmbed nodes are not collected as deps"
    (mt/with-temp [:model/Document document {:content_type "application/json+vnd.prose-mirror"
                                             :document {:type "doc"
                                                        :content [{:type "paragraph"
                                                                   :content [{:type "smartLink"
                                                                              :attrs {:entityId nil :model "card"}}
                                                                             {:type "smartLink"
                                                                              :attrs {:entityId 0 :model "dashboard"}}
                                                                             {:type "smartLink"
                                                                              :attrs {:entityId 17 :model "card"}}]}
                                                                  {:type "cardEmbed" :attrs {:id nil}}
                                                                  {:type "cardEmbed" :attrs {:id 0}}
                                                                  {:type "cardEmbed" :attrs {:id 23}}]}}]
      (is (= {:card #{17 23}}
             (calculate-deps :document document))))))

(deftest upstream-deps-sandbox-test
  (mt/with-premium-features #{:sandboxes}
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {:name "sandbox group"}
                   :model/Card {sandbox-card-id :id} {}
                   :model/Sandbox sandbox {:group_id group-id
                                           :table_id (mt/id :products)
                                           :card_id sandbox-card-id}]
      (is (= {:card #{sandbox-card-id}}
             (calculate-deps :sandbox sandbox))))))

(defn- segment-definition
  "A full query on the Table with `table-id` with one filter for each of `filter-fns`, called with the metadata provider and the query."
  [table-id & filter-fns]
  (let [mp (mt/metadata-provider)]
    (reduce (fn [query filter-fn] (lib/filter query (filter-fn mp query)))
            (lib/query mp (lib.metadata/table mp table-id))
            filter-fns)))

(defn- field-filter
  "A filter function for `segment-definition` that compares the Field `field-id` with `value` using `f`."
  [f field-id value]
  (fn [mp _query] (f (lib.metadata/field mp field-id) value)))

(defn- segment-filter
  "A filter function for `segment-definition` that applies the Segment `segment-id`."
  [segment-id]
  (fn [mp _query] (lib.metadata/segment mp segment-id)))

(deftest ^:parallel upstream-deps-segment-test
  (let [products-id (mt/id :products)
        price-field-id (mt/id :products :price)
        category-field-id (mt/id :products :category)]
    (testing "segment depending only on table"
      (mt/with-temp [:model/Segment segment {:definition (segment-definition products-id (field-filter lib/> price-field-id 50))}]
        (is (= {:segment #{} :table #{products-id}}
               (calculate-deps :segment segment)))))
    (testing "segment depending on another segment"
      (mt/with-temp [:model/Segment {segment-a-id :id :as segment-a} {:definition (segment-definition products-id (field-filter lib/> price-field-id 50))}
                     :model/Segment segment-b {:definition (segment-definition products-id
                                                                               (segment-filter segment-a-id)
                                                                               (field-filter lib/= category-field-id "Widget"))}]
        (testing "base segment depends only on table"
          (is (= {:segment #{} :table #{products-id}}
                 (calculate-deps :segment segment-a))))
        (testing "dependent segment depends on both table and segment"
          (is (= {:table #{products-id}
                  :segment #{segment-a-id}}
                 (calculate-deps :segment segment-b))))))))

(deftest ^:parallel upstream-deps-card-with-multiple-segments-test
  (testing "Card using multiple segments depends on all of them"
    (let [products-id (mt/id :products)
          price-field-id (mt/id :products :price)
          category-field-id (mt/id :products :category)]
      (mt/with-temp [:model/Segment {segment-a-id :id} {:definition (segment-definition products-id (field-filter lib/> price-field-id 50))}
                     :model/Segment {segment-b-id :id} {:definition (segment-definition products-id (field-filter lib/= category-field-id "Widget"))}
                     :model/Card card {:dataset_query {:database (mt/id)
                                                       :type :query
                                                       :query {:source-table products-id
                                                               :filter [:and
                                                                        [:segment segment-a-id]
                                                                        [:segment segment-b-id]]}}}]
        (is (= {:card #{}
                :measure #{}
                :segment #{segment-a-id segment-b-id}
                :table #{products-id}}
               (calculate-deps :card card)))))))

(deftest ^:parallel upstream-deps-segment-with-multiple-segments-test
  (testing "Segment depending on multiple other segments tracks all dependencies"
    (let [products-id (mt/id :products)
          price-field-id (mt/id :products :price)
          category-field-id (mt/id :products :category)
          rating-field-id (mt/id :products :rating)]
      (mt/with-temp [:model/Segment {segment-a-id :id} {:definition (segment-definition products-id (field-filter lib/> price-field-id 50))}
                     :model/Segment {segment-b-id :id} {:definition (segment-definition products-id (field-filter lib/= category-field-id "Widget"))}
                     :model/Segment segment-c {:definition (segment-definition products-id
                                                                               (segment-filter segment-a-id)
                                                                               (segment-filter segment-b-id)
                                                                               (field-filter lib/> rating-field-id 4))}]
        (is (= {:table #{products-id}
                :segment #{segment-a-id segment-b-id}}
               (calculate-deps :segment segment-c)))))))

(deftest ^:parallel upstream-deps-segment-implicit-join-test
  (testing "Segment depending on implicitly joined field adds dep on that field's table"
    (let  [checkins-id (mt/id :checkins)
           venues-id (mt/id :venues)
           venue-fk-field-id (mt/id :checkins :venue_id)
           venue-name-field-id (mt/id :venues :name)]
      (mt/with-temp [:model/Segment segment {:definition (segment-definition
                                                          checkins-id
                                                          (fn [_mp query]
                                                            (lib/= (some #(when (and (= (:id %) venue-name-field-id)
                                                                                     (= (:fk-field-id %) venue-fk-field-id))
                                                                            %)
                                                                         (lib/filterable-columns query))
                                                                   "Bird's Nest")))}]
        (is (= {:segment #{}
                :table #{checkins-id venues-id}}
               (calculate-deps :segment segment)))))))

(deftest upstream-deps-measure-test
  (let [mp (mt/metadata-provider)
        orders-id (mt/id :orders)
        orders (lib.metadata/table mp orders-id)
        quantity (lib.metadata/field mp (mt/id :orders :quantity))]
    (testing "measure depending only on table"
      (mt/with-temp [:model/Measure measure {:name "Total Quantity"
                                             :definition (-> (lib/query mp orders)
                                                             (lib/aggregate (lib/sum quantity)))}]
        (is (= {:measure #{} :segment #{} :table #{orders-id}}
               (calculate-deps :measure measure)))))
    (testing "measure depending on another measure"
      (mt/with-temp [:model/Measure {measure-a-id :id :as measure-a} {:name "Measure A"
                                                                      :definition (-> (lib/query mp orders)
                                                                                      (lib/aggregate (lib/sum quantity)))}]
        (let [mp' (mt/metadata-provider)]
          (mt/with-temp [:model/Measure measure-b {:name "Measure B"
                                                   :definition (-> (lib/query mp' orders)
                                                                   (lib/aggregate (lib/+ (lib.metadata/measure mp' measure-a-id) 100)))}]
            (testing "base measure depends only on table"
              (is (= {:measure #{} :segment #{} :table #{orders-id}}
                     (calculate-deps :measure measure-a))))
            (testing "dependent measure depends on both table and measure"
              (is (= {:measure #{measure-a-id} :segment #{} :table #{orders-id}}
                     (calculate-deps :measure measure-b))))))))))

(deftest upstream-deps-measure-with-multiple-measures-test
  (testing "Measure depending on multiple other measures tracks all dependencies"
    (let [mp (mt/metadata-provider)
          orders-id (mt/id :orders)
          orders (lib.metadata/table mp orders-id)
          quantity (lib.metadata/field mp (mt/id :orders :quantity))
          total (lib.metadata/field mp (mt/id :orders :total))]
      (mt/with-temp [:model/Measure {measure-a-id :id} {:name "Measure A"
                                                        :definition (-> (lib/query mp orders)
                                                                        (lib/aggregate (lib/sum quantity)))}
                     :model/Measure {measure-b-id :id} {:name "Measure B"
                                                        :definition (-> (lib/query mp orders)
                                                                        (lib/aggregate (lib/sum total)))}]
        (let [mp' (mt/metadata-provider)]
          (mt/with-temp [:model/Measure measure-c {:name "Measure C"
                                                   :definition (-> (lib/query mp' orders)
                                                                   (lib/aggregate (lib/+ (lib.metadata/measure mp' measure-a-id)
                                                                                         (lib.metadata/measure mp' measure-b-id))))}]
            (is (= {:measure #{measure-a-id measure-b-id} :segment #{} :table #{orders-id}}
                   (calculate-deps :measure measure-c)))))))))

(deftest upstream-deps-measure-implicit-join-test
  (testing "Measure depending on implicitly joined field adds dep on that field's table"
    (let [mp (mt/metadata-provider)
          checkins-id (mt/id :checkins)
          venues-id (mt/id :venues)
          checkins (lib.metadata/table mp checkins-id)
          base-query (lib/query mp checkins)
          visible-cols (lib/visible-columns base-query)
          venue-price (lib.tu.notebook/find-col-with-spec base-query visible-cols "Venue" "Price")]
      (mt/with-temp [:model/Measure measure {:name "Total Venue Price"
                                             :definition (lib/aggregate base-query (lib/sum venue-price))}]
        (is (= {:measure #{} :segment #{} :table #{checkins-id venues-id}}
               (calculate-deps :measure measure)))))))

(deftest upstream-deps-card-with-measure-test
  (testing "Card using a measure depends on that measure"
    (let [mp (mt/metadata-provider)
          orders-id (mt/id :orders)
          orders (lib.metadata/table mp orders-id)
          quantity (lib.metadata/field mp (mt/id :orders :quantity))]
      (mt/with-temp [:model/Measure {measure-id :id} {:name "Total Quantity"
                                                      :definition (-> (lib/query mp orders)
                                                                      (lib/aggregate (lib/sum quantity)))}]
        (let [mp' (mt/metadata-provider)]
          (mt/with-temp [:model/Card card {:dataset_query (-> (lib/query mp' orders)
                                                              (lib/aggregate (lib.metadata/measure mp' measure-id)))}]
            (is (= {:card #{} :measure #{measure-id} :segment #{} :table #{orders-id}}
                   (calculate-deps :card card)))))))))

(deftest upstream-deps-measure-with-segment-test
  (testing "Measure with conditional aggregation using segment depends on that segment"
    (let [mp (mt/metadata-provider)
          orders-id (mt/id :orders)
          orders (lib.metadata/table mp orders-id)
          quantity (lib.metadata/field mp (mt/id :orders :quantity))
          total-field-id (mt/id :orders :total)]
      (mt/with-temp [:model/Segment {segment-id :id} {:definition (segment-definition orders-id (field-filter lib/> total-field-id 100))}]
        (let [mp' (mt/metadata-provider)
              segment-meta (lib.metadata/segment mp' segment-id)]
          (mt/with-temp [:model/Measure measure {:name "Quantity Where Total > 100"
                                                 :definition (-> (lib/query mp' orders)
                                                                 (lib/aggregate (lib/sum-where quantity (lib/ref segment-meta))))}]
            (is (= {:measure #{} :segment #{segment-id} :table #{orders-id}}
                   (calculate-deps :measure measure)))))))))

(deftest ^:parallel upstream-deps-card-with-dynamic-goal-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)]
    (mt/with-temp [:model/Card {goal-card-id :id} {:dataset_query (-> (lib/query mp products)
                                                                      (lib/aggregate (lib/count)))
                                                   :display :scalar}
                   :model/Card goal-holder {:dataset_query (lib/query mp products)
                                            :visualization_settings
                                            {:graph.goal_value {:id     goal-card-id
                                                                :type   "card"
                                                                :column "count"}}}]
      (testing "a card whose goal reads another card depends on it"
        (is (= {:card #{goal-card-id}
                :measure #{}
                :segment #{}
                :table #{products-id}}
               (calculation/calculate-deps :card goal-holder)))))))

(deftest ^:parallel upstream-deps-card-with-dynamic-goal-segments-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)]
    (mt/with-temp [:model/Card {goal-card-id :id} {:dataset_query (lib/query mp products)}
                   :model/Card goal-holder {:dataset_query (lib/query mp products)
                                            :visualization_settings
                                            {:gauge.segments [{:min 0
                                                               :max {:id goal-card-id :type "card" :column "count"}}]
                                             :scalar.segments [{:min {:id     goal-card-id
                                                                      :type   "card"
                                                                      :column "count"}
                                                                :max "self-col"}]}}]
      (testing "goals in segment bounds count, and literals and self-columns do not"
        (is (= {:card #{goal-card-id}
                :measure #{}
                :segment #{}
                :table #{products-id}}
               (calculation/calculate-deps :card goal-holder)))))))

(deftest ^:parallel upstream-deps-dashboard-with-dynamic-goal-test
  (let [mp (mt/metadata-provider)
        products-id (mt/id :products)
        products (lib.metadata/table mp products-id)]
    (mt/with-temp [:model/Card {shown-card-id :id} {:dataset_query (-> (lib/query mp products)
                                                                       (lib/aggregate (lib/count)))
                                                    :display :scalar}
                   :model/Card {goal-card-id :id} {:dataset_query (lib/query mp products)}
                   :model/Dashboard {dashboard-id :id} {}
                   :model/DashboardCard _ {:dashboard_id dashboard-id
                                           :card_id      shown-card-id
                                           :visualization_settings
                                           {:progress.goal {:id     goal-card-id
                                                            :type   "card"
                                                            :column "count"}}}]
      (let [dashboard {:id dashboard-id
                       :dashcards (t2/select :model/DashboardCard :dashboard_id dashboard-id)}]
        (testing "a dashcard's goal reference is a dashboard dependency"
          (is (= {:card #{shown-card-id goal-card-id}
                  :dashboard #{}}
                 (calculation/calculate-deps :dashboard dashboard))))))))

(deftest ^:parallel upstream-deps-hidden-dynamic-goal-test
  (testing "a goal the chart doesn't show is still a dependency, same as serdes"
    (is (= {:card #{7777}}
           (select-keys (dashboards.dependencies/dependencies
                         {:dashcards [{:visualization_settings
                                       {:graph.show_goal  false
                                        :graph.goal_value {:id 7777 :type "card" :column "count"}}}]})
                        [:card])))))

(deftest ^:parallel upstream-deps-visualizer-dynamic-goal-test
  (testing "a goal nested in a visualizer dashcard's settings is a dashboard dependency"
    (is (= {:card #{7777} :measure #{8888}}
           (select-keys (dashboards.dependencies/dependencies
                         {:dashcards [{:visualization_settings
                                       {:visualization {:display  "gauge"
                                                        :settings {:gauge.segments
                                                                   [{:min 0
                                                                     :max {:id 7777 :type "card" :column "count"}}]
                                                                   :progress.goal
                                                                   {:id 8888 :type "measure" :column "sum"}}}}}]})
                        [:card :measure])))))

(deftest upstream-deps-card-with-measure-dynamic-goal-test
  (let [mp (mt/metadata-provider)
        orders-id (mt/id :orders)
        orders (lib.metadata/table mp orders-id)
        quantity (lib.metadata/field mp (mt/id :orders :quantity))]
    (mt/with-temp [:model/Measure {measure-id :id} {:name "Total Quantity"
                                                    :table_id orders-id
                                                    :definition (-> (lib/query mp orders)
                                                                    (lib/aggregate (lib/sum quantity)))}
                   :model/Card goal-holder {:dataset_query (lib/query mp orders)
                                            :visualization_settings
                                            {:progress.goal {:id     measure-id
                                                             :type   "measure"
                                                             :column "sum"}}}]
      (testing "a goal reading a measure is a measure dependency, not a card one"
        (is (= {:card #{}
                :measure #{measure-id}
                :segment #{}
                :table #{orders-id}}
               (calculation/calculate-deps :card goal-holder)))))))

(deftest ^:parallel non-integer-ids-are-discarded-during-extraction-test
  (testing "a document smartLink whose entityId is a map is dropped rather than forwarded"
    (is (empty? (documents.dependencies/dependencies
                 {:content_type prose-mirror/prose-mirror-content-type
                  :document {:type "doc"
                             :content [{:type "smartLink"
                                        :attrs {:model "card" :entityId {:raw "x"}}}]}}))))
  (testing "a dashcard click_behavior whose targetId is a map is dropped"
    (let [deps (dashboards.dependencies/dependencies
                {:dashcards [{:visualization_settings
                              {:click_behavior {:linkType "question"
                                                :targetId {:raw "x"}}}}]})]
      (is (empty? (:card deps)))
      (is (empty? (:dashboard deps)))))
  (testing "a legitimate integer targetId is still collected"
    (let [deps (dashboards.dependencies/dependencies
                {:dashcards [{:visualization_settings
                              {:click_behavior {:linkType "question" :targetId 7777}}}]})]
      (is (= #{7777} (:card deps)))))
  (testing "a dynamic goal whose id is not a positive integer is dropped"
    (let [deps (dashboards.dependencies/dependencies
                {:dashcards [{:visualization_settings
                              {:progress.goal {:id "x" :type "card" :column "count"}}}
                             {:visualization_settings
                              {:graph.goal_value {:id 7777 :type "card" :column "count"}}}]})]
      (is (= #{7777} (:card deps))))))

(deftest upstream-deps-query-action-test
  (let [mp (mt/metadata-provider)]
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                   :model/Action {action-id :id} {:type :query, :name "Move check-ins"}
                   :model/QueryAction _ {:action_id     action-id
                                         :database_id   (mt/id)
                                         :dataset_query (-> (lib/native-query mp (str "UPDATE checkins SET user_id = {{user}} "
                                                                                      "WHERE venue_id IN (SELECT id FROM {{#" card-id "}})"))
                                                            (lib/with-template-tags
                                                              {"user"                 {:id           "user-tag"
                                                                                       :type         :number
                                                                                       :name         "user"
                                                                                       :display-name "User"
                                                                                       :required     true}
                                                               (str "#" card-id) {:id           "card-tag"
                                                                                  :type         :card
                                                                                  :name         (str "#" card-id)
                                                                                  :display-name "Venues"
                                                                                  :card-id      card-id}}))}]
      (is (= {:card  #{card-id}
              :table #{(mt/id :checkins)}}
             (calculate-deps :action (actions/select-action :id action-id)))))))

(deftest upstream-deps-implicit-action-test
  (let [mp (mt/metadata-provider)]
    (mt/with-temp [:model/Card {model-id :id} {:type          :model
                                               :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                   :model/Action {action-id :id} {:type :implicit, :name "Create venue", :model_id model-id}
                   :model/ImplicitAction _ {:action_id action-id, :kind "row/create"}]
      (is (= {:card #{model-id}}
             (calculate-deps :action (actions/select-action :id action-id)))))))

(deftest upstream-deps-implicit-action-without-model-test
  (mt/with-temp [:model/Action {action-id :id} {:type :implicit, :name "Create venue"}
                 :model/ImplicitAction _ {:action_id action-id, :kind "row/create", :table_id (mt/id :venues)}]
    (is (= {:table #{(mt/id :venues)}}
           (calculate-deps :action (actions/select-action :id action-id))))))
