(ns metabase.lib.metric-test
  (:require
   #?@(:cljs ([metabase.test-runner.assert-exprs.approximately-equal]))
   [clojure.test :refer [are deftest is testing]]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metric :as lib.metric]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.metadata-providers.mock :as providers.mock]
   [metabase.util.malli :as mu]))

#?(:cljs (comment metabase.test-runner.assert-exprs.approximately-equal/keep-me))

(def ^:private metric-id 100)
(def ^:private second-metric-id 101)

(def ^:private metric-definition
  (-> (lib.tu/venues-query)
      (lib/filter (lib/= (meta/field-metadata :venues :price) 4))
      (lib/aggregate (lib/sum (meta/field-metadata :venues :price)))))

(def ^:private metrics-db
  {:cards [{:id            metric-id
            :name          "Sum of Cans"
            :type          :metric
            :database-id   (meta/id)
            :table-id      (meta/id :venues)
            :dataset-query metric-definition
            :description   "Number of toucans plus number of pelicans"}]})

(def ^:private multiple-metrics-db
  {:cards [{:id            metric-id
            :name          "Sum of Cans"
            :type          :metric
            :database-id   (meta/id)
            :table-id      (meta/id :venues)
            :dataset-query metric-definition
            :description   "Number of toucans plus number of pelicans"}
           {:id            second-metric-id
            :name          "A Sum of Tigers"
            :type          :metric
            :database-id   (meta/id)
            :table-id      (meta/id :venues)
            :dataset-query metric-definition
            :description   "Number of toucans plus number of pelicans"}]})

(def ^:private metadata-provider
  (lib.tu/mock-metadata-provider meta/metadata-provider metrics-db))

(def ^:private metadata-provider-with-multiple-metrics
  (lib.tu/mock-metadata-provider meta/metadata-provider multiple-metrics-db))

(def ^:private metadata-provider-with-cards
  (lib.tu/mock-metadata-provider (lib.tu/metadata-provider-with-mock-cards) metrics-db))

(def ^:private metric-clause
  [:metric {:lib/uuid (str (random-uuid))} metric-id])

(def ^:private query-with-metric
  (-> (lib/query metadata-provider (meta/table-metadata :venues))
      (lib/aggregate metric-clause)))

(def ^:private metric-metadata
  (lib.metadata/metric query-with-metric metric-id))

(deftest ^:parallel uses-metric?-test
  (is (lib/uses-metric? query-with-metric metric-id))
  (is (not (lib/uses-metric? (lib.tu/venues-query) metric-id))))

(deftest ^:parallel query-suggested-name-test
  (is (= "Venues, Sum of Cans"
         (lib/suggested-name query-with-metric))))

(deftest ^:parallel display-name-test
  (doseq [metric [metric-clause
                  metric-metadata]
          style [nil
                 :default
                 :long]]
    (testing (str "metric = " (pr-str metric) "\n"
                  "style = " (pr-str style))
      (is (= "Sum of Cans"
             (if style
               (lib/display-name query-with-metric -1 metric style)
               (lib/display-name query-with-metric metric)))))))

(deftest ^:parallel unknown-display-name-test
  (let [metric [:metric {:lib/uuid (str (random-uuid))} 1]]
    (doseq [style [nil
                   :default
                   :long]]
      (testing (str "style = " (pr-str style))
        (is (= "[Unknown Metric]"
               (if style
                 (lib/display-name query-with-metric -1 metric style)
                 (lib/display-name query-with-metric metric))))))))

(deftest ^:parallel display-info-test
  (are [metric] (=? {:name              "sum_of_cans"
                     :display-name      "Sum of Cans"
                     :long-display-name "Sum of Cans"
                     :effective-type    :type/Integer
                     :description       "Number of toucans plus number of pelicans"}
                    (lib/display-info query-with-metric metric))
    metric-clause
    metric-metadata))

(deftest ^:parallel metric-expression-display-info-test
  (are [metric] (=? {:display-name      "CC"
                     :long-display-name "CC"
                     :effective-type    :type/Integer
                     :description       "Number of toucans plus number of pelicans"}
                    (lib/display-info query-with-metric metric))
    (update metric-clause 1 assoc :display-name "CC")
    (assoc metric-metadata :display-name "CC")))

(deftest ^:parallel unknown-display-info-test
  (is (=? {:effective-type    :type/*
           :display-name      "[Unknown Metric]"
           :long-display-name "[Unknown Metric]"}
          (lib/display-info query-with-metric [:metric {:lib/uuid (str (random-uuid))} 1]))))

(deftest ^:parallel type-of-test
  (are [metric] (= :type/Integer
                   (lib/type-of query-with-metric metric))
    metric-clause
    metric-metadata))

(deftest ^:parallel type-of-normalization-test
  (testing "Metric type-of should normalize the metric :dataset-query as needed"
    (let [metric {:description    "A metric"
                  :archived       false
                  :lib/type       :metadata/metric
                  :database-id    (meta/id)
                  :table-id       (meta/id :orders)
                  :name           "Count"
                  :type           :metric
                  :source-card-id nil
                  :id             80
                  :dataset-query  {:lib/type "mbql/query"
                                   :database (meta/id)
                                   :stages   [{:source-table (meta/id :orders)
                                               :lib/type     "mbql.stage/mbql"
                                               :aggregation  [["count" {:lib/uuid "bd23f4c1-c973-4a04-8dc2-342236fe2b0f"}]]}]}}]
      ;; disable Malli enforcement to make sure this works in the FE
      (mu/disable-enforcement
        (is (= :type/Integer
               (lib/type-of (lib/query meta/metadata-provider (meta/table-metadata :orders)) metric)))))))

(deftest ^:parallel unknown-type-of-test
  (is (= :type/*
         (lib/type-of query-with-metric [:metric {:lib/uuid (str (random-uuid))} 1]))))

(deftest ^:parallel display-info-unselected-metric-test
  (testing "Include `:selected false` in display info for Metrics not in aggregations"
    (are [metric] (not (:selected (lib/display-info (lib.tu/venues-query) metric)))
      metric-clause
      metric-metadata)))

(deftest ^:parallel aggregate-with-metric-test
  (testing "Should be able to pass a Metric metadata to `aggregate`"
    (let [query   (lib/query metadata-provider (meta/table-metadata :venues))
          metrics (lib.metric/available-metrics query)]
      (is (= 1
             (count metrics)))
      ;; test with both `:metadata/metric` and with a `:metric` ref clause
      (doseq [metric [(first metrics)
                      [:metric {:lib/uuid (str (random-uuid))} 100]]]
        (testing (pr-str (list 'lib/aggregate 'query metric))
          (let [query' (lib/aggregate query metric)]
            (is (lib/uses-metric? query' metric-id))
            (is (=? {:lib/type :mbql/query
                     :stages   [{:lib/type     :mbql.stage/mbql
                                 :source-table (meta/id :venues)
                                 :aggregation  [[:metric {:lib/uuid string?} 100]]}]}
                    query'))
            (is (=? [[:metric {:lib/uuid string?} 100]]
                    (lib/aggregations query')))
            (is (=? [{:name              "sum_of_cans"
                      :display-name      "Sum of Cans"
                      :long-display-name "Sum of Cans"
                      :effective-type    :type/Integer
                      :description       "Number of toucans plus number of pelicans"}]
                    (map (partial lib/display-info query')
                         (lib/aggregations query'))))))))))

(deftest ^:parallel metric-type-of-test
  (let [query    (-> (lib/query metadata-provider (meta/table-metadata :venues))
                     (lib/aggregate [:metric {:lib/uuid (str (random-uuid))} 100]))]
    (is (lib/uses-metric? query metric-id))
    (is (= :type/Integer
           (lib/type-of query [:metric {:lib/uuid (str (random-uuid))} 100])))))

(deftest ^:parallel metric-visible-columns-test
  (let [metric-card-query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                              (lib/filter (lib/< (meta/field-metadata :orders :tax) 4))
                              (lib/breakout (lib/with-temporal-bucket (meta/field-metadata :orders :created-at) :month))
                              (lib/aggregate (lib/avg (meta/field-metadata :orders :total))))
        meta-provider (lib.tu/mock-metadata-provider
                       meta/metadata-provider
                       {:cards [{:id 1
                                 :name "metric"
                                 :database-id (meta/id)
                                 :dataset-query metric-card-query
                                 :type :metric}]})
        metric-based-query (lib/query meta-provider (lib.metadata/card meta-provider 1))]
    (testing "Metric aggregation added and breakouts copied on query creation"
      (is (=? {:lib/type :mbql/query
               :database (meta/id)
               :stages
               [{:lib/type :mbql.stage/mbql
                 :source-table (meta/id :orders)
                 :breakout
                 [[:field
                   {:base-type :type/DateTimeWithLocalTZ, :temporal-unit :month}
                   (meta/id :orders :created-at)]]
                 :aggregation [[:metric {} 1]]}]}
              metric-based-query)))
    (testing "The columns of the query underlying the metric are visible in the metric-based query"
      (is (= (lib/visible-columns metric-card-query 0)
             (lib/visible-columns metric-based-query 0))))))

(deftest ^:parallel available-metrics-test
  (let [expected-metric-metadata {:lib/type      :metadata/metric
                                  :id            metric-id
                                  :name          "Sum of Cans"
                                  :table-id      (meta/id :venues)
                                  :dataset-query metric-definition
                                  :description   "Number of toucans plus number of pelicans"}]
    (testing "Should return Metrics with the same Table ID as query's `:source-table`"
      (is (=? [expected-metric-metadata]
              (lib.metric/available-metrics (lib/query metadata-provider (meta/table-metadata :venues))))))
    (testing "Shouldn't return archived Metrics`"
      (is (nil? (lib.metric/available-metrics
                 (lib/query (lib.tu/mock-metadata-provider
                             meta/metadata-provider
                             (assoc-in metrics-db [:cards 0 :archived] true))
                            (meta/table-metadata :venues))))))
    (testing "Should return the position in the list of aggregations"
      (let [metrics (lib.metric/available-metrics query-with-metric)]
        (is (=? [(assoc expected-metric-metadata :aggregation-position 0)]
                metrics))
        (testing "Display info should contains aggregation-position"
          (is (=? [{:name                 "sum_of_cans",
                    :display-name         "Sum of Cans",
                    :long-display-name    "Sum of Cans",
                    :effective-type       :type/Integer,
                    :description          "Number of toucans plus number of pelicans",
                    :aggregation-position 0}]
                  (map #(lib/display-info query-with-metric %)
                       metrics))))))))

(deftest ^:parallel available-metrics-test-2
  (testing "Should return the available metrics as sorted"
    (let [query   (lib/query metadata-provider-with-multiple-metrics (meta/table-metadata :venues))
          metrics (lib.metric/available-metrics query)]
      (is (=? [{:id second-metric-id} {:id metric-id}] metrics)))))

(deftest ^:parallel available-metrics-test-3
  (testing "Metrics based on cards are available"
    (let [metric {:name "Metrics"
                  :id 2
                  :type :metric
                  :database-id (meta/id)
                  :source-card-id 1
                  :dataset-query {:database (meta/id)
                                  :type :query
                                  :query {:source-table "card__1"
                                          :aggregation [[:count]]}}}
          mp (lib/composed-metadata-provider
              lib.tu/metadata-provider-with-model
              (providers.mock/mock-metadata-provider
               {:cards [metric]}))]
      (is (=? [(assoc metric :lib/type :metadata/metric)]
              (-> (lib/query mp (lib.metadata/card lib.tu/metadata-provider-with-model 1))
                  lib/available-metrics))))))

(deftest ^:parallel available-metrics-test-4
  (testing "query with different Table -- don't return Metrics"
    (is (nil? (lib.metric/available-metrics (lib/query metadata-provider (meta/table-metadata :orders))))))
  (testing "a Metric on the Table through a CTE -- don't return it, a query on the Table can't use it"
    (let [mp (lib.tu/mock-metadata-provider
              meta/metadata-provider
              {:cards [{:id            metric-id
                        :name          "Count through a CTE"
                        :type          :metric
                        :database-id   (meta/id)
                        :table-id      (meta/id :venues)
                        :dataset-query (-> (lib.tu/venues-query)
                                           (lib/wrap-as-cte "v")
                                           (lib/aggregate (lib/count)))}]})]
      (is (nil? (lib.metric/available-metrics (lib/query mp (meta/table-metadata :venues))))))))

(deftest ^:parallel available-metrics-test-5
  (testing "for subsequent stages -- don't return Metrics (#37173)"
    (let [query (lib/append-stage (lib/query metadata-provider (meta/table-metadata :venues)))]
      (is (nil? (lib.metric/available-metrics query)))
      (are [stage-number] (nil? (lib.metric/available-metrics query stage-number))
        1 -1))))

(deftest ^:parallel available-metrics-test-6
  (testing "query with different source table joining the metrics table -- don't return Metrics"
    (let [query (-> (lib/query metadata-provider (meta/table-metadata :categories))
                    (lib/join (-> (lib/join-clause (lib/query metadata-provider (meta/table-metadata :venues))
                                                   [(lib/= (meta/field-metadata :venues :price) 4)])
                                  (lib/with-join-fields :all))))]
      (is (nil? (lib.metric/available-metrics query))))))

(deftest ^:parallel available-metrics-test-7
  (testing "query based on a card -- don't return Metrics"
    (doseq [card-key [:venues :venues/native]]
      (let [query (lib/query metadata-provider-with-cards (card-key (lib.tu/mock-cards)))]
        (is (not (lib/uses-metric? query metric-id)))
        (is (nil? (lib.metric/available-metrics (lib/append-stage query))))))))

(defn- referencing-metric-card
  "A mock metric card whose definition has `aggregation` as its single aggregation."
  [id card-name aggregation]
  {:id            id
   :name          card-name
   :type          :metric
   :database-id   (meta/id)
   :table-id      (meta/id :venues)
   :dataset-query {:database (meta/id)
                   :type     :query
                   :query    {:source-table (meta/id :venues)
                              :aggregation  [aggregation]}}})

(defn- query-aggregating-metric
  "A query on `VENUES` aggregating `[:metric id]`, with `cards` served by the metadata provider."
  [cards id]
  (-> (lib/query (lib.tu/mock-metadata-provider meta/metadata-provider {:cards cards})
                 (meta/table-metadata :venues))
      (lib/aggregate [:metric {:lib/uuid (str (random-uuid))} id])))

(defn- returned-columns-error
  "The error thrown by [[lib/returned-columns]] on `query`, or nil if it computed successfully."
  [query]
  (try
    (lib/returned-columns query)
    nil
    (catch #?(:clj Exception :cljs js/Error) e
      e)))

(deftest ^:parallel metric-metadata-mutual-reference-cycle-test
  (testing "computing metadata for a metric whose references form a mutual cycle throws a cycle error (#74954)"
    (let [query (query-aggregating-metric
                 [(referencing-metric-card 1 "Metric A" [:metric 2])
                  (referencing-metric-card 2 "Metric B" [:metric 1])]
                 1)
          e     (returned-columns-error query)]
      (is (some? e))
      (is (re-find #"Metric cycle detected" (ex-message e)))
      (is (= [1 2 1]
             (:cycle-path (ex-data e)))))))

(deftest ^:parallel metric-metadata-self-reference-cycle-test
  (testing "computing metadata for a metric that references itself throws a cycle error (#74954)"
    (let [query (query-aggregating-metric
                 [(referencing-metric-card 1 "Metric A" [:metric 1])]
                 1)
          e     (returned-columns-error query)]
      (is (some? e))
      (is (re-find #"Metric cycle detected" (ex-message e)))
      (is (= [1 1]
             (:cycle-path (ex-data e)))))))

(deftest ^:parallel metric-metadata-reference-chain-test
  (testing "an acyclic metric reference chain computes metadata, named for the outermost metric"
    (let [query (query-aggregating-metric
                 [(referencing-metric-card 1 "Metric A" [:metric 2])
                  (referencing-metric-card 2 "Metric B" [:count])]
                 1)]
      (is (=? [{:name         "count"
                :display-name "Metric A"}]
              (lib/returned-columns query))))))

(deftest ^:parallel metric-metadata-reference-diamond-test
  (testing "two sibling metrics referencing the same base metric both compute metadata"
    (let [cards [(referencing-metric-card 3 "Base Metric" [:count])
                 (referencing-metric-card 1 "Left Metric" [:metric 3])
                 (referencing-metric-card 2 "Right Metric" [:metric 3])]
          query (-> (query-aggregating-metric cards 1)
                    (lib/aggregate [:metric {:lib/uuid (str (random-uuid))} 2]))]
      (is (=? [{:name         "count"
                :display-name "Left Metric"}
               {:name         "count_2"
                :display-name "Right Metric"}]
              (lib/returned-columns query))))))

#?(:clj
   (deftest ^:parallel check-card-overwrite-rejects-metric-cycle-test
     (testing "saving a metric whose :metric refs would close a cycle is rejected up front (#74954)"
       ;; the write-time counterpart to the read-time `check-metric-cycle!` guard: the card API rejects cyclic saves,
       ;; so the read-time guard only has to backstop non-API paths (serdes, remote sync, direct writes).
       (let [mp        (lib.tu/mock-metadata-provider
                        meta/metadata-provider
                        {:cards [(referencing-metric-card 1 "Metric A" [:metric 2])
                                 (referencing-metric-card 2 "Metric B" [:metric 1])]})
             new-query (lib/query mp {:database (meta/id)
                                      :type     :query
                                      :query    {:source-table (meta/id :venues)
                                                 :aggregation  [[:metric 2]]}})]
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot save card with cycles"
                               (lib/check-card-overwrite 1 new-query)))))))
