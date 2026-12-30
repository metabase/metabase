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

(deftest ^:synchronized metadatas-fills-in-dimensions-test
  (mt/with-temp [:model/Card {blank-metric :id}   {:type          :metric
                                                   :database_id   (mt/id)
                                                   :table_id      (mt/id :orders)
                                                   :dataset_query (metrics.tu/count-metric-query :orders)}
                 :model/Card {curated-metric :id} {:type          :metric
                                                   :database_id   (mt/id)
                                                   :table_id      (mt/id :orders)
                                                   :dataset_query (metrics.tu/count-metric-query :orders)}
                 :model/Card {empty-metric :id}   {:type          :metric
                                                   :database_id   (mt/id)
                                                   :table_id      (mt/id :orders)
                                                   :dataset_query (metrics.tu/count-metric-query :orders)}]
    (let [mp           (metric-jvm/metadata-provider)
          default-list (lib-metric.dimension.jvm/default-dimensions mp (metrics.tu/metric-metadata mp blank-metric))
          curated      [{:id (str (random-uuid)), :name "TOTAL", :column "TOTAL", :display-name "Order total"}
                        {:id (str (random-uuid)), :name "EMAIL", :column "EMAIL", :fk "USER_ID"}
                        {:id (str (random-uuid)), :name "GONE", :column "NO_SUCH_COLUMN"}]]
      (metrics.tu/store-curated-dimensions! curated-metric curated)
      (metrics.tu/store-curated-dimensions! empty-metric [])
      (testing "a metric with no curated dimensions comes with its default ones"
        (let [metric (metrics.tu/metric-metadata (metric-jvm/metadata-provider) blank-metric)]
          (is (seq (:dimensions metric)))
          (is (= (mapv :id (:dimensions default-list)) (mapv :id (:dimensions metric))))
          (is (= (count (:dimension-mappings default-list)) (count (:dimension-mappings metric))))
          (is (nil? (:curated-dimensions metric)))))
      (testing "a metric with curated dimensions comes with those, resolved against the columns of its query"
        (let [metric (metrics.tu/metric-metadata (metric-jvm/metadata-provider) curated-metric)]
          (is (= curated (:curated-dimensions metric)))
          (is (=? [{:id (:id (first curated)), :display-name "Order total", :effective-type :type/Float
                    :status :status/active}
                   {:id (:id (second curated)), :display-name "Email", :group {:type "connection"}
                    :status :status/active}
                   {:id (:id (last curated)), :status :status/orphaned}]
                  (:dimensions metric)))
          (is (= [[(mt/id :orders :total) nil]
                  [(mt/id :people :email) (mt/id :orders :user_id)]]
                 (mapv (fn [{[_tag opts field-id] :target}]
                         [field-id (:source-field opts)])
                       (:dimension-mappings metric))))))
      (testing "a metric with an empty curated list comes with no dimensions"
        (is (= [] (:dimensions (metrics.tu/metric-metadata (metric-jvm/metadata-provider) empty-metric)))))
      (testing "nothing is stored"
        (is (= {:curated_dimensions               nil
                :dimensions_for_downgrade         nil
                :dimension_mappings_for_downgrade nil}
               (metrics.tu/stored-dimension-list blank-metric)))))))

(deftest ^:synchronized metadatas-without-dimension-lists-test
  (testing "with :dimension-lists? false, a metric comes with no dimension list, and none is computed"
    (mt/with-temp [:model/Card {blank-metric :id}   {:type          :metric
                                                     :database_id   (mt/id)
                                                     :table_id      (mt/id :orders)
                                                     :dataset_query (metrics.tu/count-metric-query :orders)}
                   :model/Card {curated-metric :id} {:type          :metric
                                                     :database_id   (mt/id)
                                                     :table_id      (mt/id :orders)
                                                     :dataset_query (metrics.tu/count-metric-query :orders)}
                   :model/Card {earlier-metric :id} {:type          :metric
                                                     :database_id   (mt/id)
                                                     :table_id      (mt/id :orders)
                                                     :dataset_query (metrics.tu/count-metric-query :orders)}]
      (metrics.tu/store-default-dimensions! curated-metric)
      (metrics.tu/store-every-reachable-dimension! earlier-metric)
      (let [calls    (atom 0)
            original (mt/original-fn #'lib-metric.dimension.jvm/compute-dimension-pairs)
            ids      #{blank-metric curated-metric earlier-metric}
            fetch    (fn [mp]
                       (lib.metadata.protocols/metadatas mp {:lib/type :metadata/metric, :id ids}))]
        (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/compute-dimension-pairs
                                    (fn [& args]
                                      (swap! calls inc)
                                      (apply original args))]
          (let [metrics (fetch (metric-jvm/metadata-provider {:dimension-lists? false}))]
            (is (= ids (into #{} (map :id) metrics)))
            (is (every? #(nil? (:dimensions %)) metrics))
            (is (every? #(nil? (:dimension-mappings %)) metrics))
            (is (zero? @calls)))
          (testing "while the provider computes one list for each of them by default"
            (is (every? #(seq (:dimensions %)) (fetch (metric-jvm/metadata-provider))))
            (is (= 3 @calls))))))))

(deftest ^:synchronized metadatas-computes-default-dimensions-once-test
  (testing "a metadata provider computes the default dimensions of a metric once, however often it reads the metric"
    (mt/with-temp [:model/Card {metric-id :id} {:type          :metric
                                                :database_id   (mt/id)
                                                :table_id      (mt/id :orders)
                                                :dataset_query (metrics.tu/count-metric-query :orders)}]
      (let [calls    (atom 0)
            original (mt/original-fn #'lib-metric.dimension.jvm/compute-dimension-pairs)]
        (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/compute-dimension-pairs
                                    (fn [& args]
                                      (swap! calls inc)
                                      (apply original args))]
          (let [mp (metric-jvm/metadata-provider)]
            (dotimes [_ 3]
              (is (seq (:dimensions (metrics.tu/metric-metadata mp metric-id)))))
            (is (= 1 @calls))
            (testing "and another provider computes them again"
              (is (seq (:dimensions (metrics.tu/metric-metadata (metric-jvm/metadata-provider) metric-id))))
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

(deftest ^:synchronized metadatas-ignore-earlier-format-list-of-metric-without-query-test
  (testing "a metric with no query and no curated list comes with no dimensions, even when the columns of the earlier
            format hold a list"
    (mt/with-temp [:model/Card {earlier-metric :id} {:type          :metric
                                                     :database_id   (mt/id)
                                                     :table_id      (mt/id :orders)
                                                     :dataset_query (metrics.tu/count-metric-query :orders)}
                   :model/Card {blank-metric :id}   {:type          :metric
                                                     :database_id   (mt/id)
                                                     :table_id      (mt/id :orders)
                                                     :dataset_query (metrics.tu/count-metric-query :orders)}]
      (let [{:keys [dimensions dimension-mappings]} (metrics.tu/every-reachable-dimension-list-of-card earlier-metric)]
        (metrics.tu/store-earlier-format-list! earlier-metric dimensions dimension-mappings)
        (t2/query-one {:update (t2/table-name :model/Card)
                       :set    {:dataset_query "{}"}
                       :where  [:in :id [earlier-metric blank-metric]]})
        (is (=? {:curated_dimensions nil, :dimensions_for_downgrade string?, :dimension_mappings_for_downgrade string?}
                (metrics.tu/stored-dimension-list earlier-metric)))
        (testing "a metric with no query and nothing stored"
          (is (=? {:dimensions         (symbol "nil #_\"key is not present.\"")
                   :dimension-mappings (symbol "nil #_\"key is not present.\"")}
                  (metrics.tu/metric-metadata (metric-jvm/metadata-provider) blank-metric))))
        (testing "a metric with no query and a list in the columns of the earlier format"
          (is (=? {:dimensions         (symbol "nil #_\"key is not present.\"")
                   :dimension-mappings (symbol "nil #_\"key is not present.\"")}
                  (metrics.tu/metric-metadata (metric-jvm/metadata-provider) earlier-metric))))))))
