(ns metabase.metrics.core-test
  "Tests for metrics.core dimension computation and editing."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib-metric.dimension.jvm :as lib-metric.dimension.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Helper Functions ------------------------------------------------

(defn- metric-query
  "Create a metric-style dataset query (a query with a single aggregation)."
  []
  (let [mp (mt/metadata-provider)
        table-metadata (lib.metadata/table mp (mt/id :venues))]
    (-> (lib/query mp table-metadata)
        (lib/aggregate (lib/count)))))

(defn- measure-definition
  "Create an MBQL5 measure definition with the given aggregation clause.
   Uses lib/aggregate to create a proper MBQL5 query."
  [aggregation-clause]
  (let [mp (mt/metadata-provider)
        table-metadata (lib.metadata/table mp (mt/id :venues))]
    (-> (lib/query mp table-metadata)
        (lib/aggregate aggregation-clause))))

(deftest without-orphaned-dimensions-test
  (let [entity {:dimensions         [{:id "active" :status :status/active}
                                     {:id "orphaned" :status :status/orphaned}]
                :dimension_mappings [{:dimension-id "active"}
                                     {:dimension-id "orphaned"}]}]
    (is (= {:dimensions         [{:id "active" :status :status/active}]
            :dimension_mappings [{:dimension-id "active"}]}
           (metrics/without-orphaned-dimensions entity)))))

;;; ------------------------------------------------ Metric Dimension Tests ------------------------------------------------

(defn- orders-metric-query
  "A metric query over the orders table, which reaches the people and products tables through foreign keys."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/aggregate (lib/count)))))

(defn- metric-dimensions
  "The `:dimensions` and `:dimension_mappings` of the metric Card with `metric-id`, hydrated."
  [metric-id]
  (-> [(t2/select-one :model/Card :id metric-id)]
      metrics/hydrate-metric-dimensions
      first
      (select-keys [:dimensions :dimension_mappings])))

(defn- stored-dimensions
  "The `:dimensions` and `:dimension_mappings` stored for the Card with `card-id`."
  [card-id]
  (select-keys (t2/select-one :model/Card :id card-id) [:dimensions :dimension_mappings]))

(deftest metric-hydrate-dimensions-seeds-own-table-test
  (testing "hydrate-metric-dimensions seeds metric with no stored dimensions from its own table, without writing anything"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (orders-metric-query)}]
      (let [{:keys [dimensions dimension_mappings]} (metric-dimensions (:id metric))]
        (is (seq dimensions))
        (is (= (count dimensions) (count dimension_mappings)))
        (is (every? #(= "main" (get-in % [:group :type])) dimensions)
            "implicitly joinable columns of people and products are left out")
        (is (empty? (filter :default dimensions))))
      (is (= {:dimensions nil :dimension_mappings nil}
             (stored-dimensions (:id metric)))))))

(deftest metric-hydrate-dimensions-defaults-to-first-breakout-test
  (testing "metric with no stored dimensions defaults to column of its first breakout, with its temporal unit"
    (let [mp         (mt/metadata-provider)
          created-at (lib.metadata/field mp (mt/id :orders :created_at))]
      (mt/with-temp [:model/Card metric {:name          "Orders by Month"
                                         :type          :metric
                                         :database_id   (mt/id)
                                         :table_id      (mt/id :orders)
                                         :dataset_query (-> (orders-metric-query)
                                                            (lib/breakout (lib/with-temporal-bucket created-at :month)))}]
        (is (=? [{:name "CREATED_AT" :default true :default-temporal-unit :month}]
                (filter :default (:dimensions (metric-dimensions (:id metric))))))))))

(deftest metric-hydrate-dimensions-model-source-has-field-values-test
  (testing "metric on model gets has-field-values of Fields behind model's columns, as metric on their table does"
    (let [mp            (mt/metadata-provider)
          category-hfv  (fn [metric-id]
                          (:has-field-values (m/find-first #(= "CATEGORY" (:name %))
                                                           (:dimensions (metric-dimensions metric-id)))))]
      (mt/with-temp [:model/Card table-metric {:name          "Products Metric"
                                               :type          :metric
                                               :database_id   (mt/id)
                                               :table_id      (mt/id :products)
                                               :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                                                  (lib/aggregate (lib/count)))}
                     :model/Card model {:name          "Products Model"
                                        :type          :model
                                        :database_id   (mt/id)
                                        :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :products)))}
                     :model/Card metric {:name          "Metric on Model"
                                         :type          :metric
                                         :database_id   (mt/id)
                                         :dataset_query (-> (lib/query mp (lib.metadata/card mp (:id model)))
                                                            (lib/aggregate (lib/count)))}]
        (is (some? (category-hfv (:id table-metric))))
        (is (= (category-hfv (:id table-metric)) (category-hfv (:id metric))))))))

(deftest metric-computed-dimension-ids-are-stable-test
  (testing "computed dimension ids agree across computations"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [ids #(mapv :id (:dimensions (metric-dimensions (:id metric))))]
        (is (seq (ids)))
        (is (= (ids) (ids)))))))

(deftest metric-computed-dimension-ids-are-scoped-to-their-entity-test
  (testing "two metrics with dimension on same column get different ids"
    (mt/with-temp [:model/Card metric-a {:name          "Metric A"
                                         :type          :metric
                                         :database_id   (mt/id)
                                         :table_id      (mt/id :venues)
                                         :dataset_query (metric-query)}
                   :model/Card metric-b {:name          "Metric B"
                                         :type          :metric
                                         :database_id   (mt/id)
                                         :table_id      (mt/id :venues)
                                         :dataset_query (metric-query)}]
      (let [ids #(into #{} (map :id) (:dimensions (metric-dimensions %)))
            a   (ids (:id metric-a))
            b   (ids (:id metric-b))]
        (is (seq a))
        (is (= (count a) (count b)))
        (is (empty? (set/intersection a b)))))))

(deftest metric-without-stored-dimensions-serializes-without-them-test
  (testing "metric with no stored dimensions exports none, so reading it changes nothing it serializes to"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [extract #(first (serialization/export-batch :model/Card [(t2/select-one :model/Card :id (:id metric))]))
            before  (extract)]
        (is (nil? (:dimensions before)))
        (is (nil? (:dimension_mappings before)))
        (metric-dimensions (:id metric))
        (is (= before (extract)))))))

(deftest metric-first-edit-saves-computed-dimensions-test
  (testing "first dimension edit saves computed dimensions with edit, which later computations keep"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [seeded (:dimensions (metric-dimensions (:id metric)))
              dim-id (:id (first seeded))]
          (metrics/update-dimension! :metadata/metric (:id metric) dim-id {:display_name "My Custom Metric Dimension"})
          (let [stored (:dimensions (stored-dimensions (:id metric)))]
            (is (= (mapv :id seeded) (mapv :id stored)))
            (is (= "My Custom Metric Dimension" (:display-name (m/find-first #(= dim-id (:id %)) stored)))))
          (is (= "My Custom Metric Dimension"
                 (->> (metric-dimensions (:id metric))
                      :dimensions
                      (m/find-first #(= dim-id (:id %)))
                      :display-name))))))))

(deftest metric-hydrate-dimensions-without-query-test
  (testing "hydrate-metric-dimensions computes nothing for metric with empty dataset_query"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (t2/update! :model/Card :id (:id metric) {:dataset_query {}})
      (is (= {:dimensions nil :dimension_mappings nil} (metric-dimensions (:id metric)))))))

(deftest metric-hydrate-dimensions-sql-model-test
  (testing "hydrate-metric-dimensions computes dimensions for metric built on native-SQL model (UXW-4475)"
    (mt/with-temp [:model/Card model {:name            "SQL Model"
                                      :type            :model
                                      :database_id     (mt/id)
                                      :dataset_query   (mt/native-query
                                                        {:query "SELECT ID, NAME, CATEGORY_ID FROM VENUES"})
                                      :result_metadata [{:name "ID" :display_name "ID" :base_type :type/BigInteger}
                                                        {:name "NAME" :display_name "Name" :base_type :type/Text}
                                                        {:name "CATEGORY_ID" :display_name "Category ID" :base_type :type/Integer}]}
                   :model/Card metric {:name          "Metric on SQL model"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :dataset_query (let [mp (mt/metadata-provider)]
                                                        (-> (lib/query mp (lib.metadata/card mp (:id model)))
                                                            (lib/aggregate (lib/count))))}]
      (is (nil? (:table_id (t2/select-one :model/Card :id (:id model))))
          "sanity check: native-SQL model has no table_id")
      (let [{:keys [dimensions dimension_mappings]} (metric-dimensions (:id metric))]
        (is (= #{"ID" "NAME" "CATEGORY_ID"} (into #{} (map :name) dimensions)))
        (is (= (count dimensions) (count dimension_mappings)))))))

(deftest metric-hydrate-dimensions-does-not-re-add-removed-test
  (testing "removed dimension stays removed in later computations"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [ids        #(into #{} (map :id) (:dimensions (metric-dimensions (:id metric))))
              seeded     (ids)
              removed-id (first seeded)]
          (is (>= (count seeded) 2))
          (metrics/remove-dimensions! :metadata/metric (:id metric) [removed-id])
          (is (= (disj seeded removed-id) (ids))))))))

(deftest metric-hydrate-dimensions-does-not-reseed-when-emptied-test
  (testing "metric whose dimensions were all removed computes none"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (mt/with-current-user (mt/user->id :crowberto)
        (metrics/remove-dimensions! :metadata/metric (:id metric)
                                    (mapv :id (:dimensions (metric-dimensions (:id metric)))))
        (is (= [] (:dimensions (stored-dimensions (:id metric)))))
        (is (= [] (:dimensions (metric-dimensions (:id metric)))))))))

(deftest metric-hydrate-dimensions-orphans-deleted-column-test
  (testing "hydrate-metric-dimensions marks stored dimension whose column no longer exists as orphaned, without writing it"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [{:keys [dimensions dimension_mappings]} (metric-dimensions (:id metric))
            dim     (first dimensions)
            mapping (m/find-first #(= (:id dim) (:dimension-id %)) dimension_mappings)]
        (t2/update! :model/Card :id (:id metric)
                    {:dimensions         [dim]
                     :dimension_mappings [(assoc-in mapping [:target 2] (mt/id :users :name))]})
        (let [computed (first (:dimensions (metric-dimensions (:id metric))))]
          (is (= :status/orphaned (:status computed)))
          (is (some? (:status-message computed))))
        (is (= :status/active (:status (first (:dimensions (stored-dimensions (:id metric)))))))))))

;;; ------------------------------------------------ Measure Dimension Tests ------------------------------------------------

(defn- measure-dimensions
  "The `:dimensions` and `:dimension_mappings` of the Measure with `measure-id`, hydrated."
  [measure-id]
  (-> [(t2/select-one :model/Measure :id measure-id)]
      metrics/hydrate-measure-dimensions
      first
      (select-keys [:dimensions :dimension_mappings])))

(deftest measure-hydrate-dimensions-computes-every-column-test
  (testing "hydrate-measure-dimensions computes dimensions of every column measure reaches, without writing anything"
    (mt/with-temp [:model/Measure measure {:name       "Test Measure"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (measure-definition (lib/count))}]
      (let [{:keys [dimensions dimension_mappings]} (measure-dimensions (:id measure))]
        (is (seq dimensions))
        (is (= (count dimensions) (count dimension_mappings)))
        (is (some #(not= "main" (get-in % [:group :type])) dimensions)
            "implicitly joinable columns of categories are included")
        (is (= (mapv :id dimensions) (mapv :id (:dimensions (measure-dimensions (:id measure)))))
            "ids agree across computations"))
      (is (nil? (:dimensions (t2/select-one :model/Measure :id (:id measure))))))))

(deftest measure-hydrate-dimensions-reconciles-stored-test
  (testing "hydrate-measure-dimensions keeps edits and ids of stored dimensions and re-adds columns missing from them"
    (mt/with-temp [:model/Measure measure {:name       "Test Measure"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (measure-definition (lib/count))}]
      (let [{:keys [dimensions dimension_mappings]} (measure-dimensions (:id measure))
            edited (first dimensions)]
        (is (>= (count dimensions) 2))
        (t2/update! :model/Measure :id (:id measure)
                    {:dimensions         [(assoc edited :display-name "My Custom Name")]
                     :dimension_mappings (filterv #(= (:id edited) (:dimension-id %)) dimension_mappings)})
        (let [hydrated (:dimensions (measure-dimensions (:id measure)))]
          (is (= (set (map :id dimensions)) (set (map :id hydrated))))
          (is (= "My Custom Name" (:display-name (m/find-first #(= (:id edited) (:id %)) hydrated)))))
        (is (= 1 (count (:dimensions (t2/select-one :model/Measure :id (:id measure))))))))))

(defn- insert-metrics-without-dimensions!
  "Insert `n` metrics on the same Table with no stored dimensions and return their ids."
  [n]
  (t2/insert-returning-pks! :model/Card (repeatedly n #(merge (mt/with-temp-defaults :model/Card)
                                                              {:name          "Test Metric"
                                                               :type          :metric
                                                               :database_id   (mt/id)
                                                               :table_id      (mt/id :venues)
                                                               :dataset_query (metric-query)}))))

(deftest hydrate-metric-dimensions-skips-metric-whose-columns-fail-test
  (testing "hydrate-metric-dimensions computes other metrics when columns of one cannot be computed"
    (mt/with-model-cleanup [:model/Card]
      (let [[broken-id healthy-id] (insert-metrics-without-dimensions! 2)
            broken-entity-id       (t2/select-one-fn :entity_id :model/Card :id broken-id)
            original               (mt/original-fn #'lib-metric.dimension.jvm/compute-dimension-pairs)]
        (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/compute-dimension-pairs
                                    (fn [mp owner-key query]
                                      (if (= broken-entity-id owner-key)
                                        (throw (ex-info "broken" {}))
                                        (original mp owner-key query)))]
          (let [hydrated (metrics/hydrate-metric-dimensions [{:id broken-id} {:id healthy-id}])]
            (is (= [false true] (mapv (comp boolean seq :dimensions) hydrated)))))))))

