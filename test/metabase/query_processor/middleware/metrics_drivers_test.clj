(ns ^:mb/driver-tests metabase.query-processor.middleware.metrics-drivers-test
  "The tests from [[metabase.query-processor.middleware.metrics-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.query-processor.middleware.metrics-drivers-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.options :as lib.options]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.util :as lib.util]
   [metabase.query-processor.middleware.metrics-test :as metrics-test]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(set! *warn-on-reflection* true)

;;; TODO (Cam 7/18/25) -- update the tests in this namespace to use mock metadata providers instead of with-temp

(use-fixtures :once (fixtures/initialize :db))

(deftest ^:parallel metric-comparison-test
  (doseq [{:keys [feature operator aggregate]} metrics-test/tested-aggregations]
    (mt/test-drivers (if (some? feature)
                       (mt/normal-drivers-with-feature feature)
                       (mt/normal-drivers))
      (testing (format "Result of aggregation with filter is same as of metric with filter for %s" operator)
        (let [mp                   (mt/metadata-provider)
              base-query           (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) $
                                     (lib/filter $ (lib/between (m/find-first (comp #{"Created At"} :display-name)
                                                                              (lib/filterable-columns $))
                                                                "2017-04-01"
                                                                "2018-03-31"))
                                     (lib/breakout $ (lib/with-temporal-bucket
                                                       (m/find-first (comp #{"Created At"} :display-name)
                                                                     (lib/breakoutable-columns $))
                                                       :month)))
              metric-query         (-> base-query
                                       aggregate
                                       (lib.util/update-query-stage -1 update-in [:aggregation 0] lib.options/update-options
                                                                    merge {:name         "metric_aggregation"
                                                                           :display-name "Metric Aggregation"}))
              mp                   (lib.tu/mock-metadata-provider
                                    mp
                                    {:cards [{:id            1
                                              :type          :metric
                                              :dataset-query metric-query}]})
              query                (-> base-query
                                       aggregate)
              result               (qp/process-query query)
              metric-query         (-> (lib/query mp base-query)
                                       (lib/aggregate (lib.metadata/metric mp 1)))
              metric-result        (qp/process-query metric-query)
              breakout-val->ag-val (into {} (mt/rows metric-result))
              results-combined     (mapv (fn [[breakout-val _ag-val :as row]]
                                           (conj row (get breakout-val->ag-val breakout-val)))
                                         (mt/rows result))]
          (is (every? (fn [[_ aggregation-value metric-value]]
                        (< (abs (- aggregation-value metric-value))
                           (if (and (#{:percentile :median} operator)
                                    (driver/database-supports? driver/*driver* :test/inaccurate-approx-percentile nil))
                             3
                             0.01)))
                      results-combined)))))))

(deftest ^:parallel next-stage-reference-test
  (doseq [{:keys [feature operator aggregate]} metrics-test/tested-aggregations]
    (mt/test-drivers (if (some? feature)
                       (mt/normal-drivers-with-feature feature)
                       (mt/normal-drivers))
      (testing (format "Next stage reference works for %s" operator)
        (let [mp    (mt/metadata-provider)
              mp    (lib.tu/mock-metadata-provider
                     mp
                     {:cards [{:id            1
                               :type          :metric
                               :dataset-query (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) $
                                                (lib/filter $ (lib/between (m/find-first (comp #{"Created At"} :display-name)
                                                                                         (lib/filterable-columns $))
                                                                           "2017-04-01"
                                                                           "2018-03-31"))
                                                (aggregate $))}]})
              query (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) $
                      (lib/aggregate $ (lib.metadata/metric mp 1))
                      (lib/breakout $ (lib/with-temporal-bucket
                                        (m/find-first (comp #{"Created At"} :display-name)
                                                      (lib/breakoutable-columns $))
                                        :month))
                      (lib/append-stage $)
                      (lib/filter $ (lib/> (let [aggregation-uuids (set (map (comp :lib/uuid lib.options/options)
                                                                             (lib/aggregations $ 0)))]
                                             (m/find-first (comp aggregation-uuids :lib/source-uuid)
                                                           (lib/filterable-columns $)))
                                           0)))]
          (is (=? {:status :completed}
                  (qp/process-query query))))))))

(deftest ^:parallel metrics-with-conflicting-filters-produce-meaningful-result-test
  (let [mp       (mt/metadata-provider)
        filter   #(lib/filter %1 (%2 (m/find-first (comp #{"Created At"} :display-name)
                                                   (lib/filterable-columns %1))
                                     "2018-04-01"))
        breakout #(lib/breakout % (lib/with-temporal-bucket
                                    (m/find-first (comp #{"Created At"} :display-name)
                                                  (lib/breakoutable-columns %))
                                    :month))]
    (doseq [{:keys [_ operator aggregate]} metrics-test/tested-aggregations]
      (testing operator
        (let [mp           (lib.tu/mock-metadata-provider
                            mp
                            {:cards [{:id            1
                                      :type          :metric
                                      :dataset-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                         (filter lib/<)
                                                         aggregate)}
                                     {:id            2
                                      :type          :metric
                                      :dataset-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                         (filter lib/>=)
                                                         aggregate)}]})
              metric-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                               breakout
                               (lib/aggregate (lib.metadata/metric mp 1))
                               (lib/aggregate (lib.metadata/metric mp 2)))
              plain-query  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                               breakout
                               aggregate)
              metric-rows  (mt/formatted-rows [str 3.0 3.0] (qp/process-query metric-query))
              plain-rows   (mt/formatted-rows [str 3.0] (qp/process-query plain-query))]
          (is (every? (fn [[[_ metric-col-1 metric-col-2] [_ plain-ag-col]]]
                        (let [d (- plain-ag-col (or metric-col-1 0) (or metric-col-2 0))]
                          (< d 0.01)))
                      (map vector metric-rows plain-rows))))))))
