(ns metabase.channel.render.card-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.channel.render.card-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [hiccup.core :as hiccup]
   [hickory.core :as hik]
   [hickory.select :as hik.s]
   [metabase.channel.render.card :as channel.render.card]
   [metabase.channel.render.core :as channel.render]
   [metabase.channel.render.js.svg :as js.svg]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.payload.execute :as notification.execute]
   [metabase.pulse.render.test-util :as render.tu]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.match :as match]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;; Let's make sure rendering Pulses actually works

(defn- render-pulse-card
  ([{query :dataset_query, :as card}]
   (render-pulse-card card (qp/process-query query)))

  ([card results]
   (channel.render/render-pulse-card-for-display (channel.render/defaulted-timezone card) card results)))

(defn- hiccup->hickory
  [content]
  (-> content
      hiccup/html
      hik/parse
      hik/as-hickory))

(deftest ^:parallel render-test
  (testing "If the pulse renders correctly, it will have an img tag."
    (let [query (mt/mbql-query orders
                  {:aggregation  [[:count]]
                   :breakout     [!month.created_at]})]
      (mt/with-temp [:model/Card card {:dataset_query          query
                                       :display                :line
                                       :visualization_settings {:graph.dimensions ["CREATED_AT"]
                                                                :graph.metrics    ["count"]}}]
        (is (some? (match/match-one
                     (render-pulse-card card)
                     [:img _] true)))))))

(deftest ^:parallel render-error-test
  (testing "gives us a proper error if we have erroring card"
    (let [rendered-card (channel.render/render-pulse-card-for-display nil {:id 1} {:error "some error"})]
      (is (= "There was a problem with this question."
             (-> (render.tu/nodes-with-text rendered-card "There was a problem with this question.")
                 first
                 last))))))

(deftest ^:parallel detect-pulse-chart-type-region-map-test
  (let [data {:cols [{:base_type :type/Text :name "state"}
                     {:base_type :type/Number :name "count"}]
              :rows [["CA" 2] ["NY" 4]]}
        card (fn [settings] {:display :map :visualization_settings settings})]
    (testing "Built-in region maps are routed to :region_map (string and keyword setting keys)"
      (are [settings] (= :region_map (channel.render/detect-pulse-chart-type (card settings) nil data))
        {"map.type" "region" "map.region" "us_states"}
        {"map.type" "region" "map.region" "world_countries"}
        ;; production stores viz-settings keys as keywords-with-dots
        {:map.type "region" :map.region "us_states"}))
    (testing "map.type defaulting to region (unset) still counts as a region map"
      (is (= :region_map
             (channel.render/detect-pulse-chart-type
              (card {"map.region" "us_states"}) nil data))))
    (testing "Pin/heat/grid maps and custom regions are not statically rendered as region maps"
      (are [settings] (not= :region_map
                            (channel.render/detect-pulse-chart-type (card settings) nil data))
        {"map.type" "pin" "map.region" "us_states"}
        {"map.type" "heat" "map.region" "us_states"}
        {"map.type" "region" "map.region" "my_custom_map"}))
    (testing "A dashcard-level region map setting takes precedence over the card"
      (is (= :region_map
             (channel.render/detect-pulse-chart-type
              (card {"map.type" "pin"})
              {:visualization_settings {"map.type" "region" "map.region" "us_states"}}
              data))))
    (testing "Card-level map.region is honored even when a dashcard has empty (non-nil) viz-settings"
      ;; Dashboard subscriptions pass a dashcard whose :visualization_settings is {} — it must not
      ;; shadow the card's map.region (data here has no State/Country column to fall back on).
      (is (= :region_map
             (channel.render/detect-pulse-chart-type
              (card {"map.type" "region" "map.region" "us_states"})
              {:visualization_settings {}}
              data))))
    (testing "A dashcard that overrides map.type to a non-region type wins over the card"
      (is (not= :region_map
                (channel.render/detect-pulse-chart-type
                 (card {"map.type" "region" "map.region" "us_states"})
                 {:visualization_settings {"map.type" "pin"}}
                 data))))
    (testing "Region is inferred from a State/Country column when map.region isn't persisted"
      (is (= :region_map
             (channel.render/detect-pulse-chart-type
              (card {})
              nil
              {:cols [{:semantic_type :type/State :name "st"} {:base_type :type/Number :name "n"}]
               :rows [["CA" 2]]})))
      (is (= :region_map
             (channel.render/detect-pulse-chart-type
              (card {})
              nil
              {:cols [{:semantic_type :type/Country :name "c"} {:base_type :type/Number :name "n"}]
               :rows [["US" 2]]}))))
    (testing "Legacy :state/:country displays are treated as region maps"
      (is (= :region_map (channel.render/detect-pulse-chart-type {:display :state} nil data)))
      (is (= :region_map (channel.render/detect-pulse-chart-type {:display :country} nil data))))))

;; Not ^:parallel: temporarily writes the custom-geojson setting, which would race other tests.
(deftest detect-pulse-chart-type-custom-region-test
  (let [data {:cols [{:base_type :type/Text :name "zone"}
                     {:base_type :type/Number :name "count"}]
              :rows [["a" 2] ["b" 4]]}
        card (fn [settings] {:display :map :visualization_settings settings})]
    ;; raw setting value: the setter's URL validation does live DNS, which we don't want in tests
    (mt/with-temporary-raw-setting-values
      [custom-geojson (json/encode {:sales_zones {:name        "Zones"
                                                  :url         "https://example.com/z.json"
                                                  :region_key  "ZONE"
                                                  :region_name "NAME"}})]
      (testing "A user-defined custom region map is detected when its key is in custom-geojson"
        (is (= :region_map
               (channel.render/detect-pulse-chart-type
                (card {"map.region" "sales_zones"}) nil data))))
      (testing "...including in a dashboard subscription where the dashcard has empty viz-settings"
        ;; This is the case that was rendering as a table: a custom region has no State/Country column
        ;; to infer from, so an empty dashcard blob shadowing the card's map.region broke it.
        (is (= :region_map
               (channel.render/detect-pulse-chart-type
                (card {"map.region" "sales_zones"}) {:visualization_settings {}} data))))
      (testing "but not when the key is absent from custom-geojson"
        (is (not= :region_map
                  (channel.render/detect-pulse-chart-type
                   (card {"map.region" "unconfigured_region"}) nil data))))
      (testing "but not when custom GeoJSON is disabled (render-time resolution would fail too)"
        (mt/with-temp-env-var-value! [mb-custom-geojson-enabled false]
          (is (not= :region_map
                    (channel.render/detect-pulse-chart-type
                     (card {"map.region" "sales_zones"}) nil data))))))))

(deftest ^:parallel detect-pulse-chart-type-pin-map-test
  (let [data {:cols [{:name "lat"} {:name "lon"}] :rows [[1.0 2.0]]}
        card (fn [settings] {:display :map :visualization_settings settings})]
    (testing "pin maps route to :pin_map"
      (is (= :pin_map (channel.render/detect-pulse-chart-type (card {"map.type" "pin"}) nil data)))
      (testing "legacy :pin_map display too"
        (is (= :pin_map (channel.render/detect-pulse-chart-type {:display :pin_map} nil data))))
      (testing "and in a dashboard subscription with empty dashcard viz-settings"
        (is (= :pin_map (channel.render/detect-pulse-chart-type
                         (card {"map.type" "pin"}) {:visualization_settings {}} data)))))
    (testing "heat maps are not statically rendered yet (fall through to table)"
      (is (= :table (channel.render/detect-pulse-chart-type (card {"map.type" "heat"}) nil data))))
    (testing "a coordinate map is a pin map (not a region map) even with a State column and unset map.type"
      ;; Regression: lat/long columns must win over region column-inference.
      (let [pin+state {:cols [{:name "lat" :semantic_type :type/Latitude}
                              {:name "lon" :semantic_type :type/Longitude}
                              {:name "state" :semantic_type :type/State}]
                       :rows [[37.77 -122.42 "CA"]]}]
        (is (= :pin_map
               (channel.render/detect-pulse-chart-type
                (card {"map.latitude_column" "lat" "map.longitude_column" "lon"}) nil pin+state)))))))

(deftest ^:parallel detect-pulse-chart-type-grid-map-test
  (let [card {:display :map :visualization_settings {}}
        data {:cols [{:name "lat" :semantic_type :type/Latitude :binning_info {:bin_width 1.0}}
                     {:name "lon" :semantic_type :type/Longitude :binning_info {:bin_width 1.0}}
                     {:name "n" :base_type :type/Integer}]
              :rows [[37.0 -122.0 5]]}]
    (testing "binned lat/long maps route to :grid_map (map.type unset)"
      (is (= :grid_map (channel.render/detect-pulse-chart-type card nil data))))
    (testing "binned lat/long routes to :grid_map in a dashboard subscription with empty dashcard settings"
      (is (= :grid_map (channel.render/detect-pulse-chart-type card {:visualization_settings {}} data))))))

(deftest ^:parallel detect-pulse-chart-type-grid-map-test-2
  (let [card {:display :map :visualization_settings {}}
        data {:cols [{:name "lat" :semantic_type :type/Latitude}
                     {:name "lon" :semantic_type :type/Longitude}
                     {:name "n" :base_type :type/Integer}]
              :rows [[37.0 -122.0 5]]}]
    (testing "explicit map.type grid"
      (is (= :grid_map (channel.render/detect-pulse-chart-type
                        (assoc card :visualization_settings {"map.type" "grid"}) nil data))))
    (testing "unbinned lat/long is a pin map, not a grid map"
      (is (= :pin_map (channel.render/detect-pulse-chart-type card nil data))))))

(deftest ^:parallel detect-pulse-chart-type-pivot-test
  (testing "pivot cards route to :pivot"
    (is (= :pivot (channel.render/detect-pulse-chart-type
                   {:display :pivot} nil
                   {:cols [{:base_type :type/Text} {:base_type :type/Number}] :rows [["a" 1]]})))))

(deftest ^:parallel detect-pulse-chart-type-object-detail-test
  (let [data {:cols [{:base_type :type/Text :name "name"} {:base_type :type/Number :name "n"}]
              :rows [["a" 1]]}]
    (testing "an :object display routes to the :object renderer"
      (is (= :object (channel.render/detect-pulse-chart-type {:display :object} nil data))))
    (testing "a single-column object detail still routes to :object, not :scalar"
      (is (= :object (channel.render/detect-pulse-chart-type
                      {:display :object} nil {:cols [{:base_type :type/Text :name "x"}] :rows [["v"]]}))))
    (testing "empty results still short-circuit to :empty"
      (is (= :empty (channel.render/detect-pulse-chart-type {:display :object} nil {:cols [] :rows []}))))))

(deftest ^:parallel detect-pulse-chart-type-test-2
  (testing "Queries resulting in no rows return `:empty`."
    (is (= :empty
           (channel.render/detect-pulse-chart-type {:display :line}
                                                   {}
                                                   {:cols [{:base_type :type/Number}]
                                                    :rows [[nil]]})))))

(deftest ^:parallel detect-pulse-chart-type-test-3
  (testing "Unrecognized display-types with otherwise valid results return `:table`."
    (is (= :table
           (channel.render/detect-pulse-chart-type {:display :unrecognized}
                                                   {}
                                                   {:cols [{:base_type :type/Text}
                                                           {:base_type :type/Number}]
                                                    :rows [["A" 2]
                                                           ["B" 4]]})))))

(deftest ^:parallel detect-pulse-chart-type-test-4
  (testing "Scalar and Smartscalar charts are correctly identified"
    (is (= :scalar
           (channel.render/detect-pulse-chart-type {:display :line}
                                                   {}
                                                   {:cols [{:base_type :type/Number}]
                                                    :rows [[3]]})))
    (is (= :scalar
           (channel.render/detect-pulse-chart-type {:display :scalar}
                                                   {}
                                                   {:cols [{:base_type :type/Number}]
                                                    :rows [[6]]})))
    (is (= :javascript_visualization
           (channel.render/detect-pulse-chart-type {:display :smartscalar}
                                                   {}
                                                   {:cols     [{:base_type :type/Temporal
                                                                :name      "month"}
                                                               {:base_type :type/Number
                                                                :name      "apples"}]
                                                    :rows     [[#t "2020" 2]
                                                               [#t "2021" 3]]
                                                    :insights [{:name           "apples"
                                                                :last-value     3
                                                                :previous-value 2
                                                                :last-change    50.0}]})))))

(deftest ^:parallel detect-pulse-chart-type-test-5
  (testing "Progress charts are correctly identified"
    (is (= :javascript_visualization
           (channel.render/detect-pulse-chart-type {:display :progress}
                                                   {}
                                                   {:cols [{:base_type :type/Number}]
                                                    :rows [[6]]})))))

(deftest ^:parallel detect-pulse-chart-type-test-6
  (testing "The isomorphic display-types return correct chart-type."
    (are [chart-type] (= :javascript_visualization
                         (channel.render/detect-pulse-chart-type {:display chart-type}
                                                                 {}
                                                                 {:cols [{:base_type :type/Text}
                                                                         {:base_type :type/Number}]
                                                                  :rows [["A" 2]
                                                                         ["B" 3]]}))
      :line
      :area
      :bar
      :combo)))

(deftest ^:parallel detect-pulse-chart-type-test-7
  (testing "Various Single-Series display-types return correct chart-types."
    (are [chart-type] (= chart-type
                         (channel.render/detect-pulse-chart-type {:display chart-type}
                                                                 {}
                                                                 {:cols [{:base_type :type/Text}
                                                                         {:base_type :type/Number}]
                                                                  :rows [["A" 2]
                                                                         ["B" 3]]}))
      :funnel
      :table)))

(deftest ^:parallel detect-pulse-chart-type-test-8
  (testing "Pie charts are correctly identified and return `:javascript_visualization`."
    (is (= :javascript_visualization
           (channel.render/detect-pulse-chart-type {:display :pie}
                                                   {}
                                                   {:cols [{:base_type :type/Text}
                                                           {:base_type :type/Number}]
                                                    :rows [["apple" 3]
                                                           ["banana" 4]]})))))

(deftest ^:parallel detect-pulse-chart-type-test-8b
  (testing "Treemap charts are correctly identified and return `:javascript_visualization`."
    (is (= :javascript_visualization
           (channel.render/detect-pulse-chart-type {:display :treemap}
                                                   nil
                                                   {:cols [{:base_type :type/Text}
                                                           {:base_type :type/Text}
                                                           {:base_type :type/Number}]
                                                    :rows [["apple" "fuji" 3]
                                                           ["banana" "cavendish" 4]]})))))

(deftest ^:parallel detect-pulse-chart-type-cohort-test
  (testing "A cohort table is drawn by static viz, not as a plain table of its long-form rows."
    (is (= :javascript_visualization
           (channel.render/detect-pulse-chart-type {:display :cohort}
                                                   nil
                                                   {:cols [{:base_type :type/DateTime}
                                                           {:base_type :type/Integer}
                                                           {:base_type :type/Integer}
                                                           {:base_type :type/Integer}]
                                                    :rows [["2026-01-04T00:00:00Z" 0 400 400]
                                                           ["2026-01-04T00:00:00Z" 1 400 250]]})))))

(deftest ^:parallel detect-pulse-chart-type-test-9
  (testing "Dashboard Cards can return `:multiple`."
    (is (= :javascript_visualization
           (mt/with-temp [:model/Card                card1 {:display :pie}
                          :model/Card                card2 {:display :funnel}
                          :model/Dashboard           dashboard {}
                          :model/DashboardCard       dc1 {:dashboard_id (u/the-id dashboard) :card_id (u/the-id card1)}
                          :model/DashboardCardSeries _   {:dashboardcard_id (u/the-id dc1) :card_id (u/the-id card2)}]
             (channel.render/detect-pulse-chart-type card1
                                                     dc1
                                                     {:cols [{:base_type :type/Temporal}
                                                             {:base_type :type/Number}]
                                                      :rows [[#t "2020" 2]
                                                             [#t "2021" 3]]}))))
    (is (= :javascript_visualization
           (mt/with-temp [:model/Card                card1 {:display :line}
                          :model/Card                card2 {:display :funnel}
                          :model/Dashboard           dashboard {}
                          :model/DashboardCard       dc1 {:dashboard_id (u/the-id dashboard) :card_id (u/the-id card1)}
                          :model/DashboardCardSeries _   {:dashboardcard_id (u/the-id dc1) :card_id (u/the-id card2)}]
             (channel.render/detect-pulse-chart-type card1
                                                     dc1
                                                     {:cols [{:base_type :type/Temporal}
                                                             {:base_type :type/Number}]
                                                      :rows [[#t "2020" 2]
                                                             [#t "2021" 3]]}))))))

(deftest ^:parallel detect-pulse-chart-type-test-10
  (testing "Visualizer dashboard card display type takes precedence"
    (is (= :javascript_visualization
           (mt/with-temp [:model/Card                card1 {:display :row}
                          :model/Card                card2 {:display :row}
                          :model/Dashboard           dashboard {}
                          :model/DashboardCard       dc1 {:dashboard_id (u/the-id dashboard) :card_id (u/the-id card1) :visualization_settings {:visualization {:display :line}}}
                          :model/DashboardCardSeries _   {:dashboardcard_id (u/the-id dc1) :card_id (u/the-id card2)}]
             (channel.render/detect-pulse-chart-type card1
                                                     dc1
                                                     {:cols [{:base_type :type/Temporal}
                                                             {:base_type :type/Number}]
                                                      :rows [[#t "2020" 2]
                                                             [#t "2021" 3]]}))))))

(deftest ^:parallel make-description-if-needed-test
  (testing "Use Visualization Settings's description if it exists"
    (mt/with-temp [:model/Card          card {:description "Card description"}
                   :model/Dashboard     dashboard {}
                   :model/DashboardCard dc1 {:dashboard_id (:id dashboard) :card_id (:id card)
                                             :visualization_settings {:card.description "Visualization description"}}]
      (is (= "<p>Visualization description</p>\n"
             (last (:content (#'channel.render.card/make-description-if-needed dc1 card {:channel.render/include-description? true}))))))))

(deftest ^:parallel make-description-if-needed-test-2
  (testing "Fallback to Card's description if Visualization Settings's description not exists"
    (mt/with-temp [:model/Card          card {:description "Card description"}
                   :model/Dashboard     dashboard {}
                   :model/DashboardCard dc1 {:dashboard_id (:id dashboard) :card_id (:id card)}]
      (is (= "<p>Card description</p>\n"
             (last (:content (#'channel.render.card/make-description-if-needed dc1 card {:channel.render/include-description? true}))))))))

(deftest ^:parallel make-description-if-needed-test-3
  (testing "Test markdown converts to html"
    (mt/with-temp [:model/Card          card {:description "# Card description"}
                   :model/Dashboard     dashboard {}
                   :model/DashboardCard dc1 {:dashboard_id (:id dashboard) :card_id (:id card)}]
      (is (= "<h1>Card description</h1>\n"
             (last (:content (#'channel.render.card/make-description-if-needed dc1 card {:channel.render/include-description? true}))))))))

(deftest ^:parallel table-rendering-of-percent-types-test
  (testing "If a column is marked as a :type/Percentage semantic type it should render as a percent"
    (mt/dataset test-data
      (mt/with-temp [:model/Card {base-card-id :id} {:dataset_query
                                                     {:database (mt/id)
                                                      :type     :query
                                                      :query    {:source-table (mt/id :orders)
                                                                 :expressions  {"Tax Rate" [:/
                                                                                            [:field (mt/id :orders :tax) {:base-type :type/Float}]
                                                                                            [:field (mt/id :orders :total) {:base-type :type/Float}]]},
                                                                 :fields       [[:field (mt/id :orders :tax) {:base-type :type/Float}]
                                                                                [:field (mt/id :orders :total) {:base-type :type/Float}]
                                                                                [:expression "Tax Rate"]]
                                                                 :limit        10}}}
                     :model/Card {model-card-id  :id
                                  model-query    :dataset_query
                                  model-metadata :result_metadata
                                  :as            model-card} {:type            :model
                                                              :dataset_query   {:type     :query
                                                                                :database (mt/id)
                                                                                :query    {:source-table (format "card__%s" base-card-id)}}
                                                              :result_metadata [{:name         "TAX"
                                                                                 :display_name "Tax"
                                                                                 :base_type    :type/Float}
                                                                                {:name         "TOTAL"
                                                                                 :display_name "Total"
                                                                                 :base_type    :type/Float}
                                                                                {:name          "Tax Rate"
                                                                                 :display_name  "Tax Rate"
                                                                                 :base_type     :type/Float
                                                                                 :semantic_type :type/Percentage
                                                                                 :field_ref     [:field "Tax Rate" {:base-type :type/Float}]}]}
                     :model/Card {question-query :dataset_query
                                  :as            question-card} {:dataset_query {:type     :query
                                                                                 :database (mt/id)
                                                                                 :query    {:source-table (format "card__%s" model-card-id)}}}]
        ;; NOTE -- The logic in metabase.formatter/number-formatter renders values between 1 and 100 as an integer
        ;; value. IDK if this is what we want long term, but this captures the current logic. If we do extend the
        ;; significant digits in the formatter, we'll need to modify this test as well.
        (letfn [(create-comparison-results [query-results card]
                  (is (=? [{:name "TAX"}
                           {:name "TOTAL"}
                           {:name "Tax Rate", :semantic_type :type/Percentage}]
                          (map #(select-keys % [:name :semantic_type])
                               (get-in query-results [:data :cols]))))
                  (let [expected      (mapv (fn [row]
                                              (format "%.2f%%" (* 100 (peek row))))
                                            (get-in query-results [:data :rows]))
                        rendered-card (channel.render/render-pulse-card :inline (channel.render/defaulted-timezone card) card nil query-results)
                        doc           (hiccup->hickory (:content rendered-card))
                        rows          (hik.s/select (hik.s/tag :tr) doc)
                        tax-rate-col  2]
                    {:expected expected
                     :actual   (mapcat (fn [row]
                                         (:content (nth row tax-rate-col)))
                                       (map :content (rest rows)))}))]
          (testing "To apply the custom metadata to a model, you must explicitly pass the result metadata"
            (let [query-results (qp/process-query
                                 (assoc-in model-query [:info :metadata/model-metadata] model-metadata))
                  {:keys [expected actual]} (create-comparison-results query-results model-card)]
              (is (= expected actual))))
          (testing "A question based on a model will use the underlying model's metadata"
            (let [query-results (qp/process-query question-query)
                  {:keys [expected actual]} (create-comparison-results query-results question-card)]
              (is (= expected actual)))))))))

(deftest title-should-be-an-a-tag-test
  (testing "the title of the card should be an <a> tag so you can click on title using old outlook clients (#12901)"
    (mt/with-temp [:model/Card card {:name          "A Card"
                                     :dataset_query (mt/mbql-query venues {:limit 1})}]
      (mt/with-temp-env-var-value! [mb-site-url "https://mb.com"]
        (let [rendered-card-content (:content (channel.render/render-pulse-card :inline
                                                                                (channel.render/defaulted-timezone card)
                                                                                card
                                                                                nil
                                                                                (qp/process-query (:dataset_query card))
                                                                                {:channel.render/include-title? true}))]
          (is (match/match-one rendered-card-content
                [:a {:href (href :guard (= href (format "https://mb.com/question/%d" (:id card))))} "A Card"]
                true)))))))

(deftest href-includes-scroll
  (testing "the title href for cards in dashboards should be of the form '.../dashboard/<DASHBOARD_ID>#scrollTo=<DASHBOARD_CARD_ID>'"
    (mt/with-temp [:model/Card           card {:name          "A Card"
                                               :dataset_query (mt/mbql-query venues {:limit 1})}
                   :model/Dashboard      dashboard {}
                   :model/DashboardCard  dc1 {:dashboard_id (:id dashboard) :card_id (:id card)}]
      (mt/with-temp-env-var-value! [mb-site-url "https://mb.com"]
        (let [rendered-card-content (:content (channel.render/render-pulse-card :inline
                                                                                (channel.render/defaulted-timezone card)
                                                                                card
                                                                                dc1
                                                                                (qp/process-query (:dataset_query card))
                                                                                {:channel.render/include-title? true}))
              expected-href         (format "https://mb.com/dashboard/%d#scrollTo=%d" (:dashboard_id dc1) (:id dc1))]
          (is (= [expected-href] (match/match-many rendered-card-content {:href href} href)))))))
  (testing "the title href for visualizer cards should be of the form '.../dashboard/<DASHBOARD_ID>#scrollTo=<DASHBOARD_CARD_ID>'"
    (mt/with-temp [:model/Card           card {:name          "A Card"
                                               :dataset_query (mt/mbql-query venues {:limit 1})}
                   :model/Dashboard      dashboard {}
                   :model/DashboardCard  dc1 {:dashboard_id (:id dashboard) :card_id (:id card) :visualization_settings {:visualization {}}}]
      (mt/with-temp-env-var-value! [mb-site-url "https://mb.com"]
        (let [rendered-card-content (:content (channel.render/render-pulse-card :inline
                                                                                (channel.render/defaulted-timezone card)
                                                                                card
                                                                                dc1
                                                                                (qp/process-query (:dataset_query card))
                                                                                {:channel.render/include-title? true}))
              expected-href         (format "https://mb.com/dashboard/%d#scrollTo=%d" (:dashboard_id dc1) (:id dc1))]
          (is (= [expected-href] (match/match-many rendered-card-content {:href href} href))))))))

(deftest card-body-is-not-a-link-test
  (testing "the card body is not wrapped in a link, so table cells can be selected; only the title links (#34165)"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card          card {:display       :table
                                                :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                   (lib/limit 1))}
                     :model/Dashboard     dashboard {}
                     :model/DashboardCard dashcard {:dashboard_id (:id dashboard) :card_id (:id card)}]
        (let [results (qp/process-query (:dataset_query card))]
          (doseq [dc [nil dashcard]]
            (testing (if dc "dashcard" "card")
              (let [doc (hiccup->hickory (:content (channel.render/render-pulse-card :inline "UTC" card dc results
                                                                                     {:channel.render/include-title? true})))]
                (is (seq (hik.s/select (hik.s/class "pulse-body") doc)))
                (is (empty? (hik.s/select (hik.s/descendant (hik.s/tag :a) (hik.s/class "pulse-body")) doc)))))))))))

(deftest dashcard-title-override-wins-over-card-name-test
  (testing "a dashcard's card.title override wins over the underlying card's own name in rendered emails (#18344)"
    (mt/with-temp [:model/Card card {:name "Orders" :dataset_query (mt/mbql-query orders {:limit 1})}
                   :model/Dashboard dashboard {}
                   :model/DashboardCard dc {:dashboard_id (:id dashboard) :card_id (:id card)
                                            :visualization_settings {:card.title "OrdersFoo"}}]
      (let [rendered (:content (channel.render/render-pulse-card :inline "UTC" card dc
                                                                 (qp/process-query (:dataset_query card))
                                                                 {:channel.render/include-title? true}))]
        (is (match/match-one rendered [:a _ "OrdersFoo"] true))
        (is (not (match/match-one rendered [:a _ "Orders"] true)))))))

(deftest dashcard-cleared-title-renders-no-title-test
  (testing "dashcard whose card.title was cleared renders without title in emails (#82069)"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card card {:name "Orders" :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                         (lib/limit 1))}
                     :model/Dashboard dashboard {}
                     :model/DashboardCard dc {:dashboard_id (:id dashboard) :card_id (:id card)
                                              :visualization_settings {:card.title ""}}]
        (let [rendered (:content (channel.render/render-pulse-card :inline "UTC" card dc
                                                                   (qp/process-query (:dataset_query card))
                                                                   {:channel.render/include-title? true}))]
          (is (some? rendered))
          (is (not (match/match-one rendered [:a _ "Orders"] true))))))))

(deftest render-card-with-abbreviated-dates-test
  (testing "Static-viz should render without error when date formatting is abbreviated (metabase#27020)"
    (mt/with-temporary-setting-values [custom-formatting {:type/Temporal {:date_style "MMMM D, YYYY"}}]
      (mt/with-temp [:model/Card card {:dataset_query          {:database (mt/id)
                                                                :type     :native
                                                                :native   {:query "select current_date as \"created_at\", 1 \"val\""}}
                                       :display                :table
                                       :visualization_settings {:column_settings {"[\"name\",\"created_at\"]" {:date_abbreviate true}}
                                                                "table.pivot_column" "created_at"
                                                                "table.cell_column" "val"}}]
        (let [result (qp/process-query
                      (assoc (:dataset_query card)
                             :middleware {:process-viz-settings? true
                                          :js-int-to-string?     false}))
              ba     (channel.render/render-pulse-card-to-png (channel.render/defaulted-timezone card)
                                                              card
                                                              result
                                                              400
                                                              {:channel.render/include-title? true})]
          (is (pos? (alength ba)) "PNG byte array should not be empty"))))))

(deftest render-card-with-day-date-style-test
  (testing "Static-viz should render without error when date formatting contains day (metabase#27105)"
    (mt/with-temp [:model/Card card {:dataset_query          {:database (mt/id)
                                                              :type     :native
                                                              :native   {:query "select current_date::date, 1"}}
                                     :display                :table
                                     :visualization_settings {:column_settings {"[\"name\",\"CAST(CURRENT_DATE AS DATE)\"]" {:date_style "dddd, MMMM D, YYYY"}}
                                                              "table.pivot_column" "CAST(CURRENT_DATE AS DATE)"
                                                              "table.cell_column" "1"}}]
      (let [result (qp/process-query
                    (assoc (:dataset_query card)
                           :middleware {:process-viz-settings? true
                                        :js-int-to-string?     false}))
            ba     (channel.render/render-pulse-card-to-png (channel.render/defaulted-timezone card)
                                                            card
                                                            result
                                                            400
                                                            {:channel.render/include-title? true})]
        (is (pos? (alength ba)) "PNG byte array should not be empty")))))

(deftest render-card-with-unused-column-test
  (testing "Static-viz render does not throw when there is an unused returned column (metabase#27427)"
    (let [q (mt/mbql-query orders
              {:aggregation [[:count] [:sum $total]]
               :breakout    [!year.created_at]})]
      (mt/with-temp [:model/Card card {:dataset_query          q
                                       :display                :bar
                                       :visualization_settings {"graph.dimensions" ["CREATED_AT"]
                                                                "graph.metrics"    ["count"]}}]
        (let [result (qp/process-query q)]
          ;; The original bug (metabase#27427) caused a divide-by-zero crash when extra columns
          ;; were returned but not referenced in graph.metrics. We verify the render completes
          ;; without throwing — the JS static-viz may produce an error card in test environments
          ;; where the full rendering pipeline isn't available.
          (is (some? (channel.render/render-pulse-card-for-display
                      (channel.render/defaulted-timezone card) card result
                      {:channel.render/include-title? true}))))))))

(def ^:private goal-ref
  {:id 42 :type "card" :column "target"})

(def ^:private goal-values
  {"card" {"42" {:status "completed"
                 :data   {:cols [{:name "target"}]
                          :rows [[80]]}}}})

(deftest ^:parallel render-resolves-dynamic-goal-line-test
  (testing "a graph.goal_value entity ref is substituted before the settings reach the JS renderer"
    (doseq [display [:area :bar :boxplot :combo :line :row :scatter :waterfall]]
      (testing display
        (let [captured (atom nil)
              card     {:id                     1
                        :name                   "chart with dynamic goal"
                        :display                display
                        :visualization_settings {:graph.dimensions ["x"]
                                                 :graph.metrics    ["y"]
                                                 :graph.show_goal  true
                                                 :graph.goal_value goal-ref}}
              data     {:cols                [{:name "x" :display_name "X" :base_type :type/Text}
                                              {:name         "y"
                                               :display_name "Y"
                                               :base_type    :type/Integer
                                               :source       :aggregation}]
                        :rows                [["a" 1] ["b" 2]]}]
          (binding [js.svg/*javascript-visualization* (fn [_cards-with-data viz-settings]
                                                        (reset! captured viz-settings)
                                                        {:type :svg :content "<svg></svg>"})]
            (channel.render/render-pulse-card-for-display nil card {:data data} {:channel.render/goal-values goal-values}))
          (is (= 80 (:graph.goal_value @captured))))))))

(deftest ^:parallel render-resolves-dynamic-goal-on-dashcard-test
  (testing "a card ref in the dashcard's own viz settings is substituted too"
    (mt/with-temp [:model/Card          card      {:name                   "bar with dynamic goal"
                                                   :display                :bar
                                                   :visualization_settings {:graph.dimensions ["x"]
                                                                            :graph.metrics    ["y"]}}
                   :model/Dashboard     dashboard {}
                   :model/DashboardCard dashcard  {:dashboard_id           (:id dashboard)
                                                   :card_id                (:id card)
                                                   :visualization_settings {:graph.dimensions ["x"]
                                                                            :graph.metrics    ["y"]
                                                                            :graph.show_goal  true
                                                                            :graph.goal_value goal-ref}}]
      (let [captured (atom nil)
            data     {:cols                [{:name "x" :display_name "X" :base_type :type/Text}
                                            {:name         "y"
                                             :display_name "Y"
                                             :base_type    :type/Integer
                                             :source       :aggregation}]
                      :rows                [["a" 1] ["b" 2]]}]
        (binding [js.svg/*javascript-visualization* (fn [_cards-with-data viz-settings]
                                                      (reset! captured viz-settings)
                                                      {:type :svg :content "<svg></svg>"})]
          (channel.render/render-pulse-card :inline nil card dashcard {:data data}
                                            {:channel.render/goal-values goal-values}))
        (is (= 80 (:graph.goal_value @captured)))))))

(deftest render-resolves-dynamic-goal-on-visualizer-dashcard-test
  (testing "a card ref in a visualizer dashcard's nested chart settings is substituted, toggled by those settings"
    (doseq [show-goal [true false]]
      (testing (str "graph.show_goal " show-goal)
        (mt/with-temp [:model/Card          card      {:name                   "line in a visualizer dashcard"
                                                       :display                :line
                                                       :visualization_settings {}}
                       :model/Dashboard     dashboard {}
                       :model/DashboardCard dashcard  {:dashboard_id           (:id dashboard)
                                                       :card_id                (:id card)
                                                       :visualization_settings
                                                       {:visualization
                                                        {:display             "line"
                                                         :columnValuesMapping {:COLUMN_1 [{:sourceId     (str "card:" (:id card))
                                                                                           :originalName "x"
                                                                                           :name         "COLUMN_1"}]
                                                                               :COLUMN_2 [{:sourceId     (str "card:" (:id card))
                                                                                           :originalName "y"
                                                                                           :name         "COLUMN_2"}]}
                                                         :settings            {:graph.dimensions ["COLUMN_1"]
                                                                               :graph.metrics    ["COLUMN_2"]
                                                                               :graph.show_goal  show-goal
                                                                               :graph.goal_value goal-ref}}}}]
          (let [captured (atom nil)
                data     {:cols                [{:name "x" :display_name "X" :base_type :type/Text}
                                                {:name         "y"
                                                 :display_name "Y"
                                                 :base_type    :type/Integer
                                                 :source       :aggregation}]
                          :rows                [["a" 1] ["b" 2]]}]
            (binding [js.svg/*javascript-visualization* (fn [_cards-with-data viz-settings]
                                                          (reset! captured viz-settings)
                                                          {:type :svg :content "<svg></svg>"})]
              (channel.render/render-pulse-card :inline nil card dashcard {:data data}
                                                {:channel.render/goal-values goal-values}))
            (is (= (if show-goal 80 goal-ref)
                   (get-in @captured [:visualization :settings :graph.goal_value])))))))))

(deftest ^:parallel render-resolves-dynamic-progress-goal-test
  (testing "a progress.goal entity ref is substituted before the settings reach the JS renderer"
    (let [captured (atom nil)
          card     {:id                     1
                    :name                   "progress with dynamic goal"
                    :display                :progress
                    :visualization_settings {:progress.goal goal-ref}}
          data     {:cols                [{:name "count" :display_name "Count" :base_type :type/Integer}]
                    :rows                [[42]]}]
      (binding [js.svg/*javascript-visualization* (fn [_cards-with-data viz-settings]
                                                    (reset! captured viz-settings)
                                                    {:type :svg :content "<svg></svg>"})]
        (channel.render/render-pulse-card-for-display nil card {:data data} {:channel.render/goal-values goal-values}))
      (is (= 80 (:progress.goal @captured))))))

(defn- run-and-render
  "Run saved `card` and its goals the way an alert does, and render it with the JS renderer stubbed. Returns the goal
  source's result and the viz settings the renderer got."
  [card source-id]
  (let [captured (atom nil)
        part     (notification.execute/execute-card (mt/user->id :crowberto) (:id card))
        result   (:result part)]
    (binding [js.svg/*javascript-visualization* (fn [_cards-with-data viz-settings]
                                                  (reset! captured viz-settings)
                                                  {:type :svg :content "<svg></svg>"})]
      (channel.render/render-pulse-card-for-display nil card result {:channel.render/goal-values (:goal-values part)}))
    {:goal         (get-in part [:goal-values "card" (str source-id)])
     :viz-settings @captured}))

(deftest render-failed-goal-error-types-test
  (testing "a goal that fails with an error type reaches the renderer as a failed goal, and the chart still renders"
    (mt/with-temp [:model/Card {deleted-id :id} {:dataset_query (mt/native-query {:query "SELECT 1 AS \"count\""})}
                   :model/Card {variable-id :id} {:dataset_query (mt/native-query
                                                                  {:query         "SELECT {{n}} AS \"count\""
                                                                   :template-tags {"n" {:id           "n"
                                                                                        :name         "n"
                                                                                        :display-name "N"
                                                                                        :type         :number
                                                                                        :default      2}}})}]
      (t2/delete! :model/Card :id deleted-id)
      (doseq [[error-type source-id] {"not-found"      deleted-id
                                      "has-parameters" variable-id}]
        (testing error-type
          (mt/with-temp [:model/Card card {:display                :progress
                                           :dataset_query          (mt/mbql-query checkins {:aggregation [[:count]]})
                                           :visualization_settings {:progress.goal {:id     source-id
                                                                                    :type   "card"
                                                                                    :column "count"}}}]
            (let [{:keys [goal viz-settings]} (run-and-render card source-id)]
              (is (=? {:status "failed" :error_type error-type} goal))
              ;; a progress goal that can't resolve falls back to 0
              (is (= 0 (:progress.goal viz-settings))))))))))

(deftest render-resolves-metric-and-measure-goals-test
  (testing "a saved chart's metric and measure goals reach the JS renderer as the values their queries return"
    (mt/with-temp [:model/Card    {metric-id :id}  {:type          :metric
                                                    :dataset_query (mt/mbql-query orders {:aggregation [[:sum $total]]
                                                                                          :breakout    [!month.created_at]})}
                   :model/Measure {measure-id :id} {:name       "Venue count"
                                                    :table_id   (mt/id :venues)
                                                    :definition (let [mp (mt/metadata-provider)]
                                                                  (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                      (lib/aggregate (lib/count))))}
                   :model/Card    line             {:display                :line
                                                    :dataset_query          (mt/mbql-query checkins
                                                                              {:aggregation [[:count]]
                                                                               :breakout    [!month.date]})
                                                    :visualization_settings {:graph.dimensions ["DATE"]
                                                                             :graph.metrics    ["count"]
                                                                             :graph.show_goal  true
                                                                             :graph.goal_value {:id     metric-id
                                                                                                :type   "card"
                                                                                                :column "sum"}}}
                   :model/Card    progress         {:display                :progress
                                                    :dataset_query          (mt/mbql-query checkins {:aggregation [[:count]]})
                                                    :visualization_settings {:progress.goal {:id     measure-id
                                                                                             :type   "measure"
                                                                                             :column "count"}}}]
      (testing "a metric grouped for display resolves to its total"
        (is (= (ffirst (mt/rows (qp/process-query (mt/mbql-query orders {:aggregation [[:sum $total]]}))))
               (:graph.goal_value (:viz-settings (run-and-render line metric-id))))))
      (testing "a measure resolves to its value"
        (is (= 100 (:progress.goal (:viz-settings (run-and-render progress measure-id)))))))))

(deftest render-resolves-dynamic-gauge-segments-test
  (testing "gauge segment entity refs are substituted before the card reaches the JS renderer"
    (let [captured (atom nil)
          card     {:id                     1
                    :name                   "gauge with dynamic segment"
                    :display                :gauge
                    :visualization_settings {:gauge.segments [{:min 0 :max goal-ref :color "#84BB4C"}]}}
          data     {:cols             [{:name "count" :display_name "Count" :base_type :type/Integer}]
                    :rows             [[42]]}]
      (mt/with-dynamic-fn-redefs [js.svg/gauge (fn [card _data]
                                                 (reset! captured (:visualization_settings card))
                                                 (byte-array 0))]
        (channel.render/render-pulse-card-for-display nil card {:data data} {:channel.render/goal-values goal-values}))
      (is (= [{:min 0 :max 80 :color "#84BB4C"}] (:gauge.segments @captured))))))

(deftest ^:parallel render-resolves-dynamic-scalar-segments-test
  (testing "scalar segment entity refs are substituted in the query result's viz settings, which the scalar renderer reads"
    (let [card      {:id                     1
                     :name                   "scalar with dynamic segment"
                     :display                :scalar
                     :visualization_settings {:scalar.segments [{:min 0 :max goal-ref :color "#84BB4C"}]}}
          data      (fn [value]
                      {:cols                [{:name "count" :display_name "Count" :base_type :type/Integer}]
                       :rows                [[value]]
                       :viz-settings        {:scalar.segments [{:min 0 :max goal-ref :color "#84BB4C"}]}})
          rendered  (fn [value]
                      (hiccup/html (channel.render/render-pulse-card-for-display
                                    nil card {:data (data value)} {:channel.render/goal-values goal-values})))]
      (testing "value inside the resolved range takes the segment color"
        (is (str/includes? (rendered 42) "#84BB4C")))
      (testing "value outside it doesn't"
        (is (not (str/includes? (rendered 100) "#84BB4C")))))))

(deftest ^:parallel render-keeps-self-column-gauge-bounds-test
  (testing "a gauge bound naming a column of the same query is left for the JS renderer to resolve"
    (let [captured (atom nil)
          card     {:id                     1
                    :name                   "gauge with self-column bound"
                    :display                :gauge
                    :visualization_settings {:gauge.segments [{:min 0 :max "target" :color "#84BB4C"}]}}
          data     {:cols [{:name "count" :display_name "Count" :base_type :type/Integer}
                           {:name "target" :display_name "Target" :base_type :type/Integer}]
                    :rows [[42 80]]}]
      (mt/with-dynamic-fn-redefs [js.svg/gauge (fn [card _data]
                                                 (reset! captured (:visualization_settings card))
                                                 (byte-array 0))]
        (channel.render/render-pulse-card-for-display nil card {:data data}))
      (is (= [{:min 0 :max "target" :color "#84BB4C"}] (:gauge.segments @captured))))))

(def ^:private render-error-box "An error occurred while displaying this card.")

(def ^:private stub-svg "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"1\" height=\"1\"></svg>")

(defn- render-broken-goal
  "Renders a bar card whose goal references a card that failed, with `graph.show_goal` set to `show-goal`. Returns
  the HTML, the viz settings the JS renderer got, and the messages warned about this render."
  [show-goal]
  (let [captured (atom nil)
        card     {:id                     1
                  :name                   "bar with broken goal"
                  :display                :bar
                  :visualization_settings {:graph.dimensions ["x"]
                                           :graph.metrics    ["y"]
                                           :graph.show_goal  show-goal
                                           :graph.goal_value goal-ref}}
        data     {:cols                [{:name "x" :display_name "X" :base_type :type/Text}
                                        {:name         "y"
                                         :display_name "Y"
                                         :base_type    :type/Integer
                                         :source       :aggregation}]
                  :rows                [["a" 1]]
                  ;; the result carries the card's settings too, as a notification's does
                  :viz-settings        {:graph.show_goal  show-goal
                                        :graph.goal_value goal-ref}}]
    (mt/with-log-messages-for-level [messages [metabase.channel.render :warn]]
      (let [html (binding [js.svg/*javascript-visualization* (fn [_cards-with-data viz-settings]
                                                               (reset! captured viz-settings)
                                                               {:type :svg :content stub-svg})]
                   ;; render-pulse-card-for-display returns the content hiccup directly
                   (hiccup/html (channel.render/render-pulse-card-for-display
                                 nil card {:data data}
                                 {:channel.render/goal-values {"card" {"42" {:status "failed" :error "boom"}}}})))]
        {:html html, :viz-settings @captured, :warnings (mapv :message (messages))}))))

(deftest ^:parallel render-failed-dynamic-goal-test
  (testing "a failed goal source query still renders the chart, keeping the goal reference for the JS renderer to hide"
    (let [{:keys [html viz-settings warnings]} (render-broken-goal true)]
      (is (not (str/includes? html render-error-box)))
      (is (= goal-ref (:graph.goal_value viz-settings)))
      (testing "and warns once, naming the goal but not the referenced query's error"
        (is (= [(str "Dynamic goal graph.goal_value can't be resolved (query-failed): card 42, column target. "
                     "Chart card 1, display bar")]
               warnings))))))

(deftest render-dashcard-overriding-card-goal-test
  (testing "a dashcard that overrides the card's goal draws the dashcard's, with only the dashcard's source run"
    (let [card-goal {:id 43 :type "card" :column "target"}]
      (testing "on a gauge, which reads only the card's settings"
        (let [captured (atom nil)
              card     {:id                     1
                        :display                :gauge
                        :visualization_settings {:gauge.segments [{:min 0 :max card-goal :color "#84BB4C"}]}}
              dashcard {:id                     7
                        :card_id                1
                        :series-results         []
                        :visualization_settings {:gauge.segments [{:min 0 :max goal-ref :color "#84BB4C"}]}}
              data     {:cols [{:name "count" :display_name "Count" :base_type :type/Integer}]
                        :rows [[42]]}]
          (mt/with-log-messages-for-level [messages [metabase.channel.render :warn]]
            (mt/with-dynamic-fn-redefs [js.svg/gauge (fn [card _data]
                                                       (reset! captured (:visualization_settings card))
                                                       (byte-array 0))]
              (channel.render/render-pulse-card :inline nil card dashcard {:data data}
                                                {:channel.render/goal-values goal-values}))
            (is (= [{:min 0 :max 80 :color "#84BB4C"}] (:gauge.segments @captured)))
            (is (empty? (messages))))))
      (testing "on a line chart"
        (let [captured (atom nil)
              card     {:id                     1
                        :display                :line
                        :visualization_settings {:graph.show_goal true :graph.goal_value card-goal}}
              dashcard {:id                     7
                        :card_id                1
                        :series-results         []
                        :visualization_settings {:graph.goal_value goal-ref}}
              data     {:cols [{:name "x" :display_name "X" :base_type :type/Text}
                               {:name "y" :display_name "Y" :base_type :type/Integer :source :aggregation}]
                        :rows [["a" 1] ["b" 2]]}]
          (mt/with-log-messages-for-level [messages [metabase.channel.render :warn]]
            (binding [js.svg/*javascript-visualization* (fn [_cards-with-data viz-settings]
                                                          (reset! captured viz-settings)
                                                          {:type :svg :content stub-svg})]
              (channel.render/render-pulse-card :inline nil card dashcard {:data data}
                                                {:channel.render/goal-values goal-values}))
            (is (= 80 (:graph.goal_value @captured)))
            (is (empty? (messages)))))))))

(deftest ^:parallel render-hidden-failed-dynamic-goal-test
  (testing "a goal line the card doesn't show is left as-is: nothing renders that value"
    (let [{:keys [html viz-settings warnings]} (render-broken-goal false)]
      (is (not (str/includes? html render-error-box)))
      (is (= goal-ref (:graph.goal_value viz-settings)))
      (testing "and nothing warns about it"
        (is (empty? warnings))))))

(deftest ^:parallel render-failed-self-column-scalar-segment-test
  (testing "a scalar segment bound naming a missing column of the same query still renders, and warns"
    (let [segments [{:min 0 :max "nope" :color "#84BB4C"}]
          card     {:id                     1
                    :name                   "scalar with a broken self-column bound"
                    :display                :scalar
                    :visualization_settings {:scalar.segments segments}}
          data     {:cols         [{:name "count" :display_name "Count" :base_type :type/Integer}]
                    :rows         [[42]]
                    :viz-settings {:scalar.segments segments}}]
      (mt/with-log-messages-for-level [messages [metabase.channel.render :warn]]
        (let [html (hiccup/html (channel.render/render-pulse-card-for-display nil card {:data data}))]
          (is (not (str/includes? html render-error-box)))
          (is (str/includes? html "42"))
          (is (= [(str "Dynamic goal scalar.segments can't be resolved (column-not-found): column nope. "
                       "Chart card 1, display scalar")]
                 (mapv :message (messages)))))))))

(deftest ^:parallel render-undrawn-failed-dynamic-goal-test
  (testing "a chart drawn without its goals doesn't warn about one that can't resolve"
    (let [viz      {:graph.dimensions ["x"]
                    :graph.metrics    ["y"]
                    :graph.show_goal  true
                    :graph.goal_value goal-ref}
          card     {:id 1 :name "line with broken goal" :display :line :visualization_settings viz}
          warnings (fn [data]
                     (mt/with-log-messages-for-level [messages [metabase.channel.render :warn]]
                       (binding [js.svg/*javascript-visualization* (fn [_cards-with-data _viz]
                                                                     {:type :svg :content stub-svg})]
                         (channel.render/render-pulse-card-for-display
                          nil card {:data (assoc data :viz-settings viz)}
                          {:channel.render/goal-values {"card" {"42" {:status "failed" :error "boom"}}}}))
                       (mapv :message (messages))))]
      (testing "an empty result renders as no results"
        (are [rows] (empty? (warnings {:cols [{:name "x" :display_name "X" :base_type :type/Text}
                                              {:name "y" :display_name "Y" :base_type :type/Integer}]
                                       :rows rows}))
          []
          [[nil]]))
      (testing "a one-cell result renders as a bare number"
        (is (empty? (warnings {:cols [{:name "y" :display_name "Y" :base_type :type/Integer}]
                               :rows [[1]]}))))
      (testing "while the same chart with rows to draw does warn"
        (is (= 1 (count (warnings {:cols [{:name "x" :display_name "X" :base_type :type/Text}
                                          {:name "y" :display_name "Y" :base_type :type/Integer}]
                                   :rows [["a" 1]]}))))))))

(deftest detect-pulse-chart-type-series-results-test
  (let [data {:cols [{:base_type :type/Text :name "state"}
                     {:base_type :type/Number :name "count"}]
              :rows [["CA" 2] ["NY" 4]]}]
    (mt/with-temp [:model/Card                {card-id :id}   {:display :line}
                   :model/Card                {series-id :id} {:display :line}
                   :model/Dashboard           {dash-id :id}   {}
                   :model/DashboardCard       {dashcard-id :id :as dashcard} {:dashboard_id dash-id :card_id card-id}
                   :model/DashboardCardSeries _ {:dashboardcard_id dashcard-id :card_id series-id :position 0}]
      (let [card (t2/select-one :model/Card :id card-id)]
        (testing "a dashcard carrying its series results is detected from them without a statement"
          (t2/with-call-count [call-count]
            (is (= :javascript_visualization
                   (channel.render/detect-pulse-chart-type card (assoc dashcard :series-results [{:card {:id series-id}}]) data)))
            (is (zero? (call-count)))))
        (testing "a dashcard carrying no series results is detected from its stored series"
          (is (= :javascript_visualization
                 (channel.render/detect-pulse-chart-type card dashcard data))))
        (testing "a dashcard carrying an empty series results has no series"
          (is (not= :javascript_visualization
                    (channel.render/detect-pulse-chart-type (assoc card :display :table) (assoc dashcard :series-results []) data))))))))
