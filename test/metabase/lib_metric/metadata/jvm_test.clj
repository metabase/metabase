(ns metabase.lib-metric.metadata.jvm-test
  (:require
   [clojure.test :refer :all]
   [metabase.lib-metric.db :as lib-metric.db]
   [metabase.lib-metric.dimension.jvm :as lib-metric.dimension.jvm]
   [metabase.lib-metric.metadata.jvm :as metric-jvm]
   [metabase.lib-metric.metadata.provider :as provider]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ^:parallel database-returns-nil-test
  (testing "MetricMetadataProvider.database() should return nil"
    (let [mp (metric-jvm/metadata-provider)]
      (is (nil? (lib.metadata.protocols/database mp))))))

(deftest ^:synchronized metadatas-fetches-metrics-test
  (testing "metadatas should fetch metrics from the database"
    (mt/with-temp [:model/Card metric {:type         :metric
                                       :name         "Test Metric"
                                       :database_id  (mt/id)
                                       :table_id     (mt/id :orders)
                                       :dataset_query {:database (mt/id)
                                                       :type :query
                                                       :query {:source-table (mt/id :orders)
                                                               :aggregation [[:count]]}}}]
      (let [mp (metric-jvm/metadata-provider)
            metrics (lib.metadata.protocols/metadatas mp {:lib/type :metadata/metric :id #{(:id metric)}})]
        (is (= 1 (count metrics)))
        (is (= "Test Metric" (:name (first metrics))))
        (is (= :metadata/metric (:lib/type (first metrics))))))))

(deftest ^:synchronized metadatas-fetches-metrics-by-table-id-test
  (testing "metadatas should fetch metrics by table-id"
    (mt/with-temp [:model/Card metric {:type         :metric
                                       :name         "Table Metric"
                                       :database_id  (mt/id)
                                       :table_id     (mt/id :orders)
                                       :dataset_query {:database (mt/id)
                                                       :type :query
                                                       :query {:source-table (mt/id :orders)
                                                               :aggregation [[:count]]}}}]
      (let [mp (metric-jvm/metadata-provider)
            metrics (lib.metadata.protocols/metadatas mp {:lib/type :metadata/metric :table-ids #{(mt/id :orders)}})]
        (is (some #(= (:id metric) (:id %)) metrics))
        (is (every? #(= (mt/id :orders) (:table-id %)) metrics))))))

(deftest ^:synchronized metadatas-excludes-archived-metrics-test
  (testing "metadatas should exclude archived metrics when not filtering by ID"
    (mt/with-temp [:model/Card active-metric   {:type         :metric
                                                :name         "Active Metric"
                                                :archived     false
                                                :database_id  (mt/id)
                                                :table_id     (mt/id :orders)
                                                :dataset_query {:database (mt/id)
                                                                :type :query
                                                                :query {:source-table (mt/id :orders)
                                                                        :aggregation [[:count]]}}}
                   :model/Card archived-metric {:type         :metric
                                                :name         "Archived Metric"
                                                :archived     true
                                                :database_id  (mt/id)
                                                :table_id     (mt/id :orders)
                                                :dataset_query {:database (mt/id)
                                                                :type :query
                                                                :query {:source-table (mt/id :orders)
                                                                        :aggregation [[:count]]}}}]
      (let [mp (metric-jvm/metadata-provider)
            metrics (lib.metadata.protocols/metadatas mp {:lib/type :metadata/metric :table-ids #{(mt/id :orders)}})]
        (is (some #(= (:id active-metric) (:id %)) metrics))
        (is (not-any? #(= (:id archived-metric) (:id %)) metrics))))))

(deftest ^:synchronized metadatas-includes-archived-when-filtering-by-id-test
  (testing "metadatas should include archived metrics when filtering by ID"
    (mt/with-temp [:model/Card archived-metric {:type         :metric
                                                :name         "Archived Metric"
                                                :archived     true
                                                :database_id  (mt/id)
                                                :table_id     (mt/id :orders)
                                                :dataset_query {:database (mt/id)
                                                                :type :query
                                                                :query {:source-table (mt/id :orders)
                                                                        :aggregation [[:count]]}}}]
      (let [mp (metric-jvm/metadata-provider)
            metrics (lib.metadata.protocols/metadatas mp {:lib/type :metadata/metric :id #{(:id archived-metric)}})]
        (is (= 1 (count metrics)))
        (is (= (:id archived-metric) (:id (first metrics))))))))

(deftest ^:parallel metadatas-routes-columns-to-database-provider-test
  (testing "metadatas should route column requests to the appropriate database provider"
    (let [mp (metric-jvm/metadata-provider)
          columns (lib.metadata.protocols/metadatas mp {:lib/type :metadata/column :table-ids #{(mt/id :orders)}})]
      (is (seq columns))
      (is (every? #(= (mt/id :orders) (:table-id %)) columns)))))

(deftest ^:parallel database-provider-for-table-returns-provider-test
  (testing "database-provider-for-table should return a working database provider"
    (let [mp (metric-jvm/metadata-provider)
          db-provider (provider/database-provider-for-table mp (mt/id :orders))]
      (is (some? db-provider))
      (is (= (mt/id) (:id (lib.metadata.protocols/database db-provider)))))))

(deftest ^:parallel setting-returns-values-test
  (testing "setting should return Metabase setting values"
    (let [mp (metric-jvm/metadata-provider)]
      ;; These settings should exist in any Metabase instance
      (is (some? (lib.metadata.protocols/setting mp :site-name))))))

(deftest ^:parallel has-cache?-returns-true-test
  (testing "has-cache? should return true"
    (let [mp (metric-jvm/metadata-provider)]
      (is (lib.metadata.protocols/has-cache? mp)))))

(deftest ^:synchronized cross-database-table-routing-test
  (testing "metadatas should route table requests to correct database providers"
    (let [mp (metric-jvm/metadata-provider)
          ;; Try to fetch tables from multiple databases (if available)
          tables (lib.metadata.protocols/metadatas mp {:lib/type :metadata/table :id #{(mt/id :orders) (mt/id :products)}})]
      (is (= 2 (count tables)))
      (is (= #{(mt/id :orders) (mt/id :products)} (set (map :id tables)))))))

(defn- orders-metric-query
  "An MBQL 5 query counting ORDERS."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/aggregate (lib/count)))))

(defn- metric-metadata
  "The metadata that `mp` returns for the metric with `card-id`."
  [mp card-id]
  (first (lib.metadata.protocols/metadatas mp {:lib/type :metadata/metric, :id #{card-id}})))

(deftest ^:synchronized metadatas-fills-in-default-dimensions-test
  (mt/with-temp [:model/Card {blank-metric :id}  {:type          :metric
                                                  :database_id   (mt/id)
                                                  :table_id      (mt/id :orders)
                                                  :dataset_query (orders-metric-query)}
                 :model/Card {stored-metric :id} {:type          :metric
                                                  :database_id   (mt/id)
                                                  :table_id      (mt/id :orders)
                                                  :dataset_query (orders-metric-query)}
                 :model/Card {empty-metric :id}  {:type          :metric
                                                  :database_id   (mt/id)
                                                  :table_id      (mt/id :orders)
                                                  :dataset_query (orders-metric-query)}]
    (let [mp           (metric-jvm/metadata-provider)
          default-list (lib-metric.dimension.jvm/default-dimensions mp (metric-metadata mp blank-metric))
          one          (first (:dimensions default-list))]
      (t2/update! :model/Card :id stored-metric
                  {:dimensions         [one]
                   :dimension_mappings (filterv #(= (:id one) (:dimension-id %)) (:dimension-mappings default-list))})
      (t2/update! :model/Card :id empty-metric {:dimensions [], :dimension_mappings []})
      (testing "a metric that stores no dimensions comes with its default ones"
        (let [metric (metric-metadata (metric-jvm/metadata-provider) blank-metric)]
          (is (seq (:dimensions metric)))
          (is (= (mapv :id (:dimensions default-list)) (mapv :id (:dimensions metric))))
          (is (= (count (:dimension-mappings default-list)) (count (:dimension-mappings metric))))))
      (testing "a metric that stores dimensions comes with those, even when it stores an empty list"
        (let [fresh-mp (metric-jvm/metadata-provider)]
          (is (= [(:id one)] (mapv :id (:dimensions (metric-metadata fresh-mp stored-metric)))))
          (is (= [] (:dimensions (metric-metadata fresh-mp empty-metric))))))
      (testing "nothing is stored"
        (is (= {:dimensions nil, :dimension_mappings nil}
               (metrics.tu/stored-dimension-list blank-metric)))))))

(deftest ^:synchronized metadatas-computes-default-dimensions-once-test
  (testing "a metadata provider computes the default dimensions of a metric once, however often it reads the metric"
    (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                :database_id   (mt/id)
                                                :table_id      (mt/id :orders)
                                                :dataset_query (orders-metric-query)}]
      (let [calls    (atom 0)
            original (mt/original-fn #'lib-metric.dimension.jvm/compute-dimension-pairs)]
        (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/compute-dimension-pairs
                                    (fn [& args]
                                      (swap! calls inc)
                                      (apply original args))]
          (let [mp (metric-jvm/metadata-provider)]
            (dotimes [_ 3]
              (is (seq (:dimensions (metric-metadata mp metric-id)))))
            (is (= 1 @calls))
            (testing "and another provider computes them again"
              (is (seq (:dimensions (metric-metadata (metric-jvm/metadata-provider) metric-id))))
              (is (= 2 @calls)))))))))

(deftest ^:synchronized metadatas-reads-a-shared-source-card-once-test
  (testing "the default dimensions of several metrics on one model read the model's table and database once"
    (mt/with-temp [:model/Card {model-id :id} {:type          :model
                                               :database_id   (mt/id)
                                               :table_id      (mt/id :orders)
                                               :dataset_query (let [mp (mt/metadata-provider)]
                                                                (lib/query mp (lib.metadata/table mp
                                                                                                  (mt/id :orders))))}]
      (let [metric-query (let [mp (mt/metadata-provider)]
                           (-> (lib/query mp (lib.metadata/card mp model-id))
                               (lib/aggregate (lib/count))))]
        (mt/with-temp [:model/Card {metric-1 :id} {:type :metric, :database_id (mt/id), :dataset_query metric-query}
                       :model/Card {metric-2 :id} {:type :metric, :database_id (mt/id), :dataset_query metric-query}
                       :model/Card {metric-3 :id} {:type :metric, :database_id (mt/id), :dataset_query metric-query}]
          (let [calls    (atom 0)
                original (mt/original-fn #'lib-metric.db/card-table-and-database-id)]
            (mt/with-dynamic-fn-redefs [lib-metric.db/card-table-and-database-id
                                        (fn [& args]
                                          (swap! calls inc)
                                          (apply original args))]
              (let [metrics (lib.metadata.protocols/metadatas (metric-jvm/metadata-provider)
                                                              {:lib/type :metadata/metric
                                                               :id       #{metric-1 metric-2 metric-3}})]
                (is (= 3 (count metrics)))
                (is (every? (comp seq :dimensions) metrics))
                (is (= 1 @calls))))))))))
