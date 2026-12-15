(ns metabase.metrics.core-test
  "Tests for metrics.core dimension sync functionality."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib-metric.dimension.jvm :as lib-metric.dimension.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [metabase.util.json :as json]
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

(deftest metric-default-dimensions-basic-test
  (testing "a metric that stores no dimensions has default ones, computed from its visible columns"
    (mt/with-temp [:model/Card metric {:name "Test Metric"
                                       :type :metric
                                       :database_id (mt/id)
                                       :table_id (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [{:keys [dimensions dimension_mappings]} (metrics/compute-dimensions :metadata/metric (:id metric))]
        ;; Venues table has ID, NAME, CATEGORY_ID, LATITUDE, LONGITUDE, PRICE columns
        (is (>= (count dimensions) 1)
            "Should have at least one dimension from the venues table")
        (is (= (count dimensions) (count dimension_mappings))
            "Should have same number of dimensions and mappings")
        (is (every? #(= :status/active (:status %)) dimensions))))))

(deftest metric-default-dimensions-are-never-stored-test
  (testing "reading the default dimensions of a metric, or syncing it, stores nothing"
    (mt/with-temp [:model/Card new-metric {:name          "New Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :venues)
                                           :dataset_query (metric-query)}
                   :model/Card old-metric {:name          "Old Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :venues)
                                           :dataset_query (metric-query)}]
      (metrics.tu/make-old-metric! (:id old-metric))
      (doseq [{:keys [id]} [new-metric old-metric]]
        (metrics/sync-dimensions! :metadata/metric [id])
        (is (seq (:dimensions (metrics/compute-dimensions :metadata/metric id))))
        (is (seq (:dimensions (metrics.tu/metric-with-dimensions id))))
        (is (= {:curated_dimensions nil, :dimensions nil, :dimension_mappings nil}
               (metrics.tu/stored-dimension-list id)))))))

(deftest metric-default-dimensions-follow-the-table-test
  (testing "a metric that stores no dimensions gets the columns of its own table, and none that a foreign key reaches,
            whether it was created before v64 or since"
    (mt/with-temp [:model/Card new-metric {:name          "New Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :orders)
                                           :dataset_query (metrics.tu/count-metric-query :orders)}
                   :model/Card old-metric {:name          "Old Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :orders)
                                           :dataset_query (metrics.tu/count-metric-query :orders)}]
      (metrics.tu/make-old-metric! (:id old-metric))
      (let [group-types (fn [card-id]
                          (into #{}
                                (map (comp :type :group))
                                (:dimensions (metrics.tu/metric-with-dimensions card-id))))
            targets     (fn [card-id]
                          (into #{}
                                (map #(nth (:target %) 2))
                                (:dimension_mappings (metrics.tu/metric-with-dimensions card-id))))]
        (doseq [{:keys [id]} [new-metric old-metric]]
          (is (= #{"main"} (group-types id)))
          (is (contains? (targets id) (mt/id :orders :total)))
          (is (not (contains? (targets id) (mt/id :products :category)))))
        (is (= (targets (:id new-metric)) (targets (:id old-metric))))))))

(deftest metric-curated-dimensions-are-not-rewritten-on-read-test
  (testing "reading a metric that has a curated dimension list, or syncing it, writes nothing"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (metrics.tu/store-default-dimensions! (:id metric))
      (let [before (metrics.tu/stored-dimension-list (:id metric))]
        (is (some? (:curated_dimensions before))
            "The metric should store curated dimensions")
        (metrics/sync-dimensions! :metadata/metric [(:id metric)])
        (is (seq (:dimensions (metrics/compute-dimensions :metadata/metric (:id metric)))))
        (is (seq (:dimensions (metrics.tu/metric-with-dimensions (:id metric)))))
        (is (= before (metrics.tu/stored-dimension-list (:id metric))))))))

(deftest metric-default-dimension-ids-are-stable-test
  (testing "The ids of default dimensions are the same on every read, though nothing is stored (UXW-4943)"
    (mt/with-temp [:model/Card new-metric {:name          "New Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :venues)
                                           :dataset_query (metric-query)}
                   :model/Card old-metric {:name          "Old Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :venues)
                                           :dataset_query (metric-query)}]
      (metrics.tu/make-old-metric! (:id old-metric))
      (doseq [{:keys [id]} [new-metric old-metric]]
        (let [ids #(mapv :id (:dimensions (metrics.tu/metric-with-dimensions id)))]
          (is (seq (ids))
              "the metric has default dimensions")
          (is (= (ids) (ids))
              "two reads agree")
          (is (= (ids) (mapv :id (:dimensions (metrics/compute-dimensions :metadata/metric id))))
              "and so do the two ways to read them"))))))

(deftest metric-dimension-ids-are-scoped-to-their-entity-test
  (testing "Two metrics with a dimension on the same column get different stable IDs (UXW-4943)"
    (mt/with-temp [:model/Card metric-a {:name          "Legacy Metric A"
                                         :type          :metric
                                         :database_id   (mt/id)
                                         :table_id      (mt/id :venues)
                                         :dataset_query (metric-query)}
                   :model/Card metric-b {:name          "Legacy Metric B"
                                         :type          :metric
                                         :database_id   (mt/id)
                                         :table_id      (mt/id :venues)
                                         :dataset_query (metric-query)}]
      (metrics.tu/make-old-metric! (:id metric-a))
      (metrics.tu/make-old-metric! (:id metric-b))
      (let [ids #(into #{} (map :id) (:dimensions (metrics.tu/metric-with-dimensions %)))
            a   (ids (:id metric-a))
            b   (ids (:id metric-b))]
        (is (seq a))
        (is (= (count a) (count b))
            "the same query produces the same number of dimensions")
        (is (empty? (set/intersection a b))
            "but no id is shared between the two metrics")))))

(deftest metric-default-dimensions-are-not-exported-test
  (testing "A metric that stores no dimensions exports none, however often it is read; no remote sync churn (UXW-4943)"
    (mt/with-temp [:model/Card new-metric {:name          "New Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :venues)
                                           :dataset_query (metric-query)}
                   :model/Card old-metric {:name          "Old Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :venues)
                                           :dataset_query (metric-query)}]
      (metrics.tu/make-old-metric! (:id old-metric))
      (doseq [{:keys [id]} [new-metric old-metric]]
        (let [extract #(first (serialization/export-batch :model/Card [(t2/select-one :model/Card :id id)]))
              before  (extract)]
          (is (=? {:curated_dimensions (symbol "nil #_\"key is not present.\"")
                   :dimensions         (symbol "nil #_\"key is not present.\"")
                   :dimension_mappings (symbol "nil #_\"key is not present.\"")}
                  before))
          (metrics/sync-dimensions! :metadata/metric [id])
          (metrics/compute-dimensions :metadata/metric id)
          (is (= before (extract))
              "reading the metric leaves what it exports untouched"))))))

(deftest metric-default-dimensions-pick-no-default-test
  (testing "the default dimensions of a metric have no default dimension, even when its query has a breakout, whether
            the metric was created before v64 or since"
    (let [mp    (mt/metadata-provider)
          query (lib/breakout (metrics.tu/count-metric-query :orders)
                              (lib/with-temporal-bucket (lib.metadata/field mp (mt/id :orders :created_at)) :month))]
      (mt/with-temp [:model/Card new-metric {:name          "New Metric"
                                             :type          :metric
                                             :database_id   (mt/id)
                                             :table_id      (mt/id :orders)
                                             :dataset_query query}
                     :model/Card old-metric {:name          "Old Metric"
                                             :type          :metric
                                             :database_id   (mt/id)
                                             :table_id      (mt/id :orders)
                                             :dataset_query query}]
        (metrics.tu/make-old-metric! (:id old-metric))
        (doseq [{:keys [id]} [new-metric old-metric]]
          (let [dimensions (:dimensions (metrics/compute-dimensions :metadata/metric id))]
            (is (seq dimensions))
            (is (empty? (filter :default dimensions)))))))))

(deftest metric-curated-dimensions-hold-what-a-user-chose-test
  (testing "a curated dimension shows the display name a user gave it, and the display name of its column otherwise"
    (mt/with-temp [:model/Card metric {:name "Test Metric"
                                       :type :metric
                                       :database_id (mt/id)
                                       :table_id (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [default-list (:dimensions (metrics.tu/store-default-dimensions! (:id metric)))
            [renamed & others] (metrics.tu/curated-dimensions (:id metric))]
        (is (seq others))
        (metrics.tu/store-curated-dimensions!
         (:id metric)
         (into [(assoc renamed :display-name "My Custom Metric Dimension")] others))
        (let [dimensions (:dimensions (metrics.tu/metric-with-dimensions (:id metric)))]
          (is (= (into ["My Custom Metric Dimension"] (map :display-name) (rest default-list))
                 (mapv :display-name dimensions)))
          (testing "everything else about the dimension is that of its column"
            (is (= (mapv #(dissoc % :display-name) default-list)
                   (mapv #(dissoc % :display-name) dimensions)))))))))

(deftest metric-dimensions-no-op-without-query-test
  (testing "a metric with an empty dataset_query has no dimensions, and a sync stores none"
    (mt/with-temp [:model/Card metric {:name "Test Metric"
                                       :type :metric
                                       :database_id (mt/id)
                                       :table_id (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (t2/update! :model/Card :id (:id metric) {:dataset_query {}})
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (is (nil? (metrics/compute-dimensions :metadata/metric (:id metric))))
      (let [reloaded (metrics.tu/metric-with-dimensions (:id metric))]
        (is (nil? (:dimensions reloaded))
            "Dimensions should remain nil when query is empty")
        (is (nil? (:dimension_mappings reloaded))
            "Dimension mappings should remain nil when query is empty")))))

(deftest metric-default-dimensions-sql-model-test
  (testing "a metric built on a native-SQL model gets default dimensions (UXW-4475)"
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
      (let [{:keys [dimensions dimension_mappings]} (metrics.tu/metric-with-dimensions (:id metric))]
        (is (= #{"ID" "NAME" "CATEGORY_ID"}
               (into #{} (map :name) dimensions))
            "dimensions come from the model's result_metadata")
        (is (= (count dimensions) (count dimension_mappings)))))))

(deftest metric-curated-dimensions-gain-no-columns-test
  (testing "a curated dimension list is the whole dimension set: a column that it leaves out is not added on read"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [{:keys [dimensions]} (metrics.tu/store-default-dimensions! (:id metric))
            removed-id (:id (first dimensions))
            kept-ids   (mapv :id (rest dimensions))]
        (is (>= (count dimensions) 2)
            "Venues should yield multiple dimensions to curate")
        ;; Simulate the user removing the first dimension.
        (metrics.tu/store-curated-dimensions! (:id metric) (vec (rest (metrics.tu/curated-dimensions (:id metric)))))
        (metrics/sync-dimensions! :metadata/metric [(:id metric)])
        (doseq [[reader dimension-list] {"with-dimensions"
                                         (metrics.tu/metric-with-dimensions (:id metric))

                                         "compute-dimensions"
                                         (metrics/compute-dimensions :metadata/metric (:id metric))}]
          (testing reader
            (is (= kept-ids (mapv :id (:dimensions dimension-list)))
                "A reader sees the curated dimensions, in order, and not the default ones")
            (is (= (set kept-ids) (into #{} (map :dimension-id) (:dimension_mappings dimension-list))))
            (is (not (contains? (set (map :id (:dimensions dimension-list))) removed-id))
                "Removed dimension must not reappear")))))))

(deftest metric-emptied-dimensions-stay-empty-test
  (testing "a metric whose user removed every dimension keeps none: no sync and no read brings the default ones back"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      ;; User removes every dimension; the empty list is a curated list, not "no curated list".
      (metrics.tu/store-curated-dimensions! (:id metric) [])
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (is (= [] (metrics.tu/curated-dimensions (:id metric))))
      (is (= [] (:dimensions (metrics.tu/metric-with-dimensions (:id metric)))))
      (is (= [] (:dimensions (metrics/compute-dimensions :metadata/metric (:id metric))))))))

(deftest metric-curated-dimension-of-a-missing-column-is-orphaned-test
  (testing "a curated dimension whose column the query of the metric cannot reach is orphaned on read, and nothing is
            stored about it"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [{:keys [dimensions]} (metrics.tu/store-default-dimensions! (:id metric))
            [gone kept] (metrics.tu/curated-dimensions (:id metric))]
        ;; Name a column that Venues does not have, as after the column was dropped or renamed.
        (metrics.tu/store-curated-dimensions! (:id metric) [(assoc gone :column "NO_SUCH_COLUMN") kept])
        (let [before (metrics.tu/stored-dimension-list (:id metric))]
          (doseq [[reader dimension-list] {"with-dimensions"
                                           (metrics.tu/metric-with-dimensions (:id metric))

                                           "compute-dimensions"
                                           (metrics/compute-dimensions :metadata/metric (:id metric))}]
            (testing reader
              (is (=? [{:id             (:id gone)
                        :name           (:name gone)
                        :status         :status/orphaned
                        :status-message string?}
                       (second dimensions)]
                      (:dimensions dimension-list)))
              (testing "an orphaned dimension has no mapping"
                (is (= [(:id kept)]
                       (mapv :dimension-id (:dimension_mappings dimension-list)))))))
          (is (= before (metrics.tu/stored-dimension-list (:id metric)))))
        (testing "it is active again when its column is back"
          (metrics.tu/store-curated-dimensions! (:id metric) [gone kept])
          (is (= (vec (take 2 dimensions))
                 (:dimensions (metrics.tu/metric-with-dimensions (:id metric))))))))))

(deftest with-dimensions-test
  (mt/with-temp [:model/Card curated {:name          "Curated"
                                      :type          :metric
                                      :database_id   (mt/id)
                                      :table_id      (mt/id :venues)
                                      :dataset_query (metric-query)}
                 :model/Card blank  {:name          "Blank"
                                     :type          :metric
                                     :database_id   (mt/id)
                                     :table_id      (mt/id :venues)
                                     :dataset_query (metric-query)}
                 :model/Card question {:name          "Question"
                                       :type          :question
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
    (let [dimension-list (metrics.tu/store-default-dimensions! (:id curated))]
      (metrics.tu/store-curated-dimensions! (:id curated) (vec (take 1 (metrics.tu/curated-dimensions (:id curated)))))
      (let [cards (t2/select :model/Card :id [:in (map :id [curated blank question])] {:order-by [[:id :asc]]})
            [curated' blank' question'] (metrics/with-dimensions cards)]
        (testing "a card with curated dimensions gets them, with a mapping for each"
          (is (= (take 1 (:dimensions dimension-list)) (:dimensions curated')))
          (is (= (take 1 (map :dimension-id (:dimension_mappings dimension-list)))
                 (map :dimension-id (:dimension_mappings curated')))))
        (testing "a card with none gets its default ones"
          (is (= (count (:dimensions dimension-list)) (count (:dimensions blank'))))
          (is (= (count (:dimension_mappings dimension-list)) (count (:dimension_mappings blank')))))
        (testing "a card that is not a metric gets no dimensions"
          (is (nil? (:dimensions question'))))
        (testing "nothing is stored"
          (is (= {:curated_dimensions nil, :dimensions nil, :dimension_mappings nil}
                 (metrics.tu/stored-dimension-list (:id blank)))))))))

(deftest with-dimensions-skip-failures-test
  (testing "with :skip-failures?, a card whose default dimensions cannot be computed is returned without any"
    (mt/with-temp [:model/Card broken  {:name          "Broken"
                                        :type          :metric
                                        :database_id   (mt/id)
                                        :table_id      (mt/id :venues)
                                        :dataset_query (metric-query)}
                   :model/Card healthy {:name          "Healthy"
                                        :type          :metric
                                        :database_id   (mt/id)
                                        :table_id      (mt/id :venues)
                                        :dataset_query (metric-query)}]
      (let [original       (mt/original-fn #'lib-metric.dimension.jvm/default-dimensions)
            cards          (t2/select :model/Card :id [:in [(:id broken) (:id healthy)]] {:order-by [[:id :asc]]})
            break-one-list (fn [mp metric]
                             (if (= (:id broken) (:id metric))
                               (throw (ex-info "broken" {}))
                               (original mp metric)))]
        (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/default-dimensions break-one-list]
          (testing "without it, the failure is thrown"
            (is (thrown? Exception (metrics/with-dimensions cards))))
          (let [[broken' healthy'] (metrics/with-dimensions cards {:skip-failures? true})]
            (is (nil? (:dimensions broken')))
            (is (seq (:dimensions healthy')))))))))

;;; ------------------------------------------------ Measure Dimension Sync Tests ------------------------------------------------

(deftest measure-sync-dimensions-basic-test
  (testing "sync-dimensions! computes and persists dimensions from visible columns"
    (mt/with-temp [:model/Measure measure {:name "Test Measure"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (measure-definition (lib/count))}]
      (metrics/sync-dimensions! :metadata/measure [(:id measure)])
      (let [reloaded (t2/select-one :model/Measure :id (:id measure))]
        (is (some? (:dimensions reloaded))
            "Should have dimensions populated")
        (is (some? (:dimension_mappings reloaded))
            "Should have dimension-mappings populated")
        ;; Venues table has ID, NAME, CATEGORY_ID, LATITUDE, LONGITUDE, PRICE columns
        (is (>= (count (:dimensions reloaded)) 1)
            "Should have at least one dimension from the venues table")
        (is (= (count (:dimensions reloaded)) (count (:dimension_mappings reloaded)))
            "Should have same number of dimensions and mappings")))))

(deftest measure-sync-dimensions-persists-on-first-read-test
  (testing "sync-dimensions! persists dimensions and mappings to database on first call"
    (mt/with-temp [:model/Measure measure {:name "Test Measure"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (measure-definition (lib/count))}]
      ;; Initially, dimensions should be nil in the database
      (is (nil? (:dimensions (t2/select-one :model/Measure :id (:id measure))))
          "Dimensions should be nil before sync")
      ;; Sync dimensions
      (metrics/sync-dimensions! :metadata/measure [(:id measure)])
      ;; Now check that dimensions were persisted
      (let [reloaded (t2/select-one :model/Measure :id (:id measure))]
        (is (some? (:dimensions reloaded))
            "Dimensions should be persisted to database")
        (is (some? (:dimension_mappings reloaded))
            "Dimension mappings should be persisted to database")))))

(deftest measure-sync-dimensions-preserves-user-modifications-test
  (testing "sync-dimensions! preserves user modifications like display-name"
    (mt/with-temp [:model/Measure measure {:name "Test Measure"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (measure-definition (lib/count))}]
      ;; First sync to get dimensions
      (metrics/sync-dimensions! :metadata/measure [(:id measure)])
      (let [first-dim (first (:dimensions (t2/select-one :model/Measure :id (:id measure))))
            dim-id (:id first-dim)]
        ;; Manually update the dimension to have a custom display name
        (t2/update! :model/Measure :id (:id measure)
                    {:dimensions [{:id dim-id
                                   :name (:name first-dim)
                                   :display-name "My Custom Name"
                                   :status :status/active}]})
        ;; Sync again
        (metrics/sync-dimensions! :metadata/measure [(:id measure)])
        (let [reloaded (t2/select-one :model/Measure :id (:id measure))
              matching-dim (first (filter #(= dim-id (:id %)) (:dimensions reloaded)))]
          (is (= "My Custom Name" (:display-name matching-dim))
              "User's custom display-name should be preserved"))))))

(deftest measure-sync-dimensions-fully-resyncs-test
  (testing "measures fully re-sync on every load: columns missing from storage are re-added, and the
            UUIDs of dimensions that still existed are preserved (measures have no curation)"
    (mt/with-temp [:model/Measure measure {:name       "Test Measure"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (measure-definition (lib/count))}]
      (metrics/sync-dimensions! :metadata/measure [(:id measure)])
      (let [{:keys [dimensions dimension_mappings]} (t2/select-one :model/Measure :id (:id measure))
            kept          (rest dimensions)
            kept-ids      (into #{} (map :id) kept)
            kept-mappings (filter (comp kept-ids :dimension-id)
                                  dimension_mappings)]
        (is (>= (count dimensions) 2)
            "Venues should yield multiple dimensions")
        ;; Drop one dimension from storage; a full re-sync should bring it back.
        (t2/update! :model/Measure :id (:id measure)
                    {:dimensions         kept
                     :dimension_mappings kept-mappings})
        (metrics/sync-dimensions! :metadata/measure [(:id measure)])
        (let [reloaded-ids (into #{} (map :id) (t2/select-one-fn :dimensions :model/Measure :id (:id measure)))]
          (is (= (count dimensions) (count reloaded-ids))
              "the column dropped from storage is re-added by the full sync")
          (is (every? reloaded-ids kept-ids)
              "UUIDs of dimensions that still existed are preserved"))))))

;; Note: There's no test for "no-op without definition" for measures
;; because measures have a NOT NULL constraint on the definition column - they must always have a definition.

(def ^:private uuid-1 "550e8400-e29b-41d4-a716-446655440001")
(def ^:private uuid-2 "550e8400-e29b-41d4-a716-446655440002")

(deftest ^:parallel recover-pre-curation-default-test
  (let [mp             (mt/metadata-provider)
        products       (lib.metadata/table mp (mt/id :products))
        base-query     (-> (lib/query mp products)
                           (lib/aggregate (lib/count)))
        get-column     (m/index-by :display-name (lib/breakoutable-columns base-query))
        category       (get-column "Category")
        created-at     (get-column "Created At")
        rating         (get-column "Rating")
        created-at-day (lib/with-temporal-bucket created-at :day)
        mappings       [{:type         :table
                         :table-id     (mt/id :products)
                         :dimension-id uuid-1
                         :target       (lib/ref category)}
                        {:type         :table
                         :table-id     (mt/id :products)
                         :dimension-id uuid-2
                         :target       (lib/ref created-at)}]
        dimensions     [{:id uuid-1, :name "col1"}
                        {:id uuid-2, :name "col2"}]]
    (testing "marks the dimension mapped to an unbucketed breakout as the sole default"
      (is (= [{:id uuid-1, :name "col1", :default true}
              {:id uuid-2, :name "col2"}]
             (->> (lib/breakout base-query category)
                  (metrics/recover-pre-curation-default-dimension dimensions mappings)))))
    (testing "marks the dimension mapped to a bucketed breakout as the sole default"
      (is (= [{:id uuid-1, :name "col1"}
              {:id uuid-2, :name "col2", :default true}]
             (->> (lib/breakout base-query created-at-day)
                  (metrics/recover-pre-curation-default-dimension dimensions mappings)))))
    (testing "the first mapped breakout wins when the query has several"
      (is (= [{:id uuid-1, :name "col1"}
              {:id uuid-2, :name "col2", :default true}]
             (-> base-query
                 (lib/breakout created-at-day)
                 (lib/breakout category)
                 (->> (metrics/recover-pre-curation-default-dimension dimensions mappings)))))
      (is (= [{:id uuid-1, :name "col1", :default true}
              {:id uuid-2, :name "col2"}]
             (-> base-query
                 (lib/breakout category)
                 (lib/breakout created-at-day)
                 (->> (metrics/recover-pre-curation-default-dimension dimensions mappings))))))
    (testing "no change to the dimensions"
      (testing "when there are no breakouts"
        (is (= dimensions
               (metrics/recover-pre-curation-default-dimension dimensions mappings base-query))))
      (testing "when no breakouts match the dimensions"
        (is (= dimensions
               (->> (lib/breakout base-query rating)
                    (metrics/recover-pre-curation-default-dimension dimensions mappings)))))
      (testing "when there are no mappings"
        (is (= dimensions
               (->> (lib/breakout base-query created-at-day)
                    (metrics/recover-pre-curation-default-dimension dimensions []))))))
    (testing "idempotent -- re-running over already-repaired :dimensions is a no-op"
      (let [query (-> base-query
                      (lib/breakout category)
                      (lib/breakout created-at-day))
            once  (metrics/recover-pre-curation-default-dimension dimensions mappings query)
            twice (metrics/recover-pre-curation-default-dimension once mappings query)]
        (is (not= dimensions once))
        (is (not= dimensions twice))
        (is (= once twice))))))

(deftest ^:parallel recover-pre-curation-default-dimension-preserves-temporal-unit-test
  (let [mp           (mt/metadata-provider)
        products     (lib.metadata/table mp (mt/id :products))
        base-query   (-> (lib/query mp products)
                         (lib/aggregate (lib/count)))
        get-column   (m/index-by :display-name (lib/breakoutable-columns base-query))
        created-at   (get-column "Created At")
        mappings     [{:type         :table
                       :table-id     (mt/id :products)
                       :dimension-id uuid-1
                       :target       (lib/ref created-at)}]
        dim-plain    {:id uuid-1, :name "col1"}
        dim-datetime {:id uuid-1, :name "col1", :effective-type :type/DateTime}
        dim-date     {:id uuid-1, :name "col1", :effective-type :type/Date}
        bucket-by    (fn [dim unit]
                       (let [column (cond-> created-at
                                      unit (lib/with-temporal-bucket unit))
                             query  (lib/breakout base-query column)]
                         (metrics/recover-pre-curation-default-dimension [dim] mappings query)))]
    (testing "the breakout's bucket is carried over, so the metric keeps the grain it was authored at"
      (doseq [unit [:year :quarter :month :week :day :hour :minute]]
        (is (=? [(assoc dim-datetime
                        :default               true
                        :default-temporal-unit unit)]
                (bucket-by dim-datetime unit))))
      (doseq [unit [:year :quarter :month :week :day]]
        (is (=? [(assoc dim-date
                        :default               true
                        :default-temporal-unit unit)]
                (bucket-by dim-date unit)))))
    (testing "an unbucketed breakout recovers the dimension but sets no unit"
      (is (=? [(assoc dim-datetime :default true)]
              (bucket-by dim-datetime nil))))
    (testing "a unit the dimension's own picker would not offer is dropped rather than persisted"
      (testing "hidden from the picker"
        (is (= [(assoc dim-datetime :default true)]
               (bucket-by dim-datetime :millisecond))))
      (testing "belongs to another temporal type"
        (let [dim-date (assoc dim-plain :effective-type :type/Date)]
          (is (= [(assoc dim-date :default true)]
                 (bucket-by dim-date :hour)))))
      (testing "column is not temporal at all"
        (is (= [(assoc dim-plain :default true)]
               (bucket-by dim-plain :year)))))
    (testing "idempotent -- the recovered unit survives a re-run"
      (let [once (bucket-by dim-datetime :year)]
        (is (= [(assoc dim-datetime
                       :default               true
                       :default-temporal-unit :year)]
               once))
        (testing "even if the breakout's unit changes"
          (is (= [(assoc dim-datetime
                         :default               true
                         :default-temporal-unit :year)]
                 (bucket-by (first once) :month))))))))

(deftest ^:parallel recover-pre-curation-default-dimension-legacy-mbql-breakout-test
  ;; Pre-curation metrics were mostly authored in legacy MBQL. Converting it tags every field ref with
  ;; `:lib/transformation-added-base-type`, which the dimension mapping targets never carry.
  (let [mp         (mt/metadata-provider)
        orders     (lib.metadata/table mp (mt/id :orders))
        columns    (lib/breakoutable-columns (lib/query mp orders))
        created-at (m/find-first #(= (mt/id :orders :created_at) (:id %)) columns)
        category   (m/find-first #(and (= (mt/id :products :category) (:id %))
                                       (= (mt/id :orders :product_id) (:fk-field-id %)))
                                 columns)
        mappings   [{:type :table, :table-id (mt/id :orders),   :dimension-id uuid-1, :target (lib/ref created-at)}
                    {:type :table, :table-id (mt/id :products), :dimension-id uuid-2, :target (lib/ref category)}]
        dimensions [{:id uuid-1, :name "col1", :effective-type :type/DateTime}
                    {:id uuid-2, :name "col2", :effective-type :type/Text}]
        legacy     (fn [breakout]
                     (lib/query mp {:database (mt/id)
                                    :type     :query
                                    :query    {:source-table (mt/id :orders)
                                               :aggregation  [[:count]]
                                               :breakout     [breakout]}}))]
    (testing "a bucketed own-table breakout recovers the default and its unit"
      (is (= [(assoc (first dimensions) :default true, :default-temporal-unit :month)
              (second dimensions)]
             (metrics/recover-pre-curation-default-dimension
              dimensions mappings
              (legacy [:field (mt/id :orders :created_at) {:temporal-unit :month}])))))
    (testing "an implicitly-joined breakout recovers the default"
      (is (= [(first dimensions)
              (assoc (second dimensions) :default true)]
             (metrics/recover-pre-curation-default-dimension
              dimensions mappings
              (legacy [:field (mt/id :products :category) {:source-field (mt/id :orders :product_id)}])))))))

(deftest ^:parallel modernize-pre-curation-dimensions-test
  (is (= [{:id "1", :display-name "Total", :group {:id "a", :type "main", :display-name "Orders"}}
          {:id "2", :display-name "Product - Category", :group {:id "b", :type "connection", :display-name "Product"}}
          {:id           "3"
           :name         "TITLE"
           :display-name "Product - TITLE"
           :group        {:id "b", :type "connection", :display-name "Product"}}]
         (metrics/modernize-pre-curation-dimensions
          [{:id "1", :display-name "Total", :group {:id "a", :type "main", :display-name "Orders"}}
           {:id "2", :display-name "Category", :group {:id "b", :type "connection", :display-name "Product"}}
           {:id "3", :name "TITLE", :group {:id "b", :type "connection", :display-name "Product"}}]))))

(deftest pre-curation-legacy-metric-default-dimension-on-read-test
  (mt/with-temp [:model/Card stored {:name          "Legacy Metric With Dimensions"
                                     :type          :metric
                                     :database_id   (mt/id)
                                     :table_id      (mt/id :orders)
                                     :dataset_query (metrics.tu/count-metric-query :orders)}
                 :model/Card blank  {:name          "Legacy Metric Without Dimensions"
                                     :type          :metric
                                     :database_id   (mt/id)
                                     :table_id      (mt/id :orders)
                                     :dataset_query (metrics.tu/count-metric-query :orders)}]
    (let [stored-list (metrics.tu/store-every-reachable-dimension! (:id stored))]
      ;; Raw UPDATE with a legacy MBQL query, which is not valid MBQL 5 on purpose: the rows look like they were
      ;; written before curated dimensions existed, by a release that stored legacy MBQL.
      (t2/query-one {:update (t2/table-name :model/Card)
                     :set    {:card_schema   23
                              :dataset_query (json/encode
                                              {:database (mt/id)
                                               :type     :query
                                               :query    {:source-table (mt/id :orders)
                                                          :aggregation  [[:count]]
                                                          :breakout     [[:field (mt/id :orders :created_at)
                                                                          {:temporal-unit :month}]]}})}
                     :where  [:in :id [(:id stored) (:id blank)]]})
      (testing "a pre-curation metric stored as legacy MBQL that stores dimensions gets its breakout's dimension as the
                default on read"
        (let [{:keys [dimensions dimension_mappings]} (metrics.tu/metric-with-dimensions (:id stored))
              default (filter :default dimensions)
              target  (some #(when (= (:id (first default)) (:dimension-id %)) (:target %)) dimension_mappings)]
          (is (= (mapv :id (:dimensions stored-list)) (mapv :id dimensions)))
          (is (= 1 (count default)))
          (is (= :month (:default-temporal-unit (first default))))
          (is (= (mt/id :orders :created_at) (nth target 2 nil)))
          (testing "and the display names of its joined dimensions with the name of their table"
            (is (= #{"Product - Category" "User - Name"}
                   (into #{}
                         (comp (filter #(#{"Product - Category" "User - Name" "Category" "Name"} (:display-name %)))
                               (map :display-name))
                         dimensions))))))
      (testing "one that stores no dimensions gets the default ones, which have no default dimension"
        (let [{:keys [dimensions]} (metrics.tu/metric-with-dimensions (:id blank))]
          (is (seq dimensions))
          (is (not-any? :default dimensions)))))))

(deftest metric-earlier-format-list-reads-as-curated-list-test
  (testing "a metric that stores a dimension list in the earlier format, in `dimensions` and `dimension_mappings`"
    (mt/with-temp [:model/Card metric {:name          "Metric with a list in the earlier format"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (metrics.tu/count-metric-query :orders)}]
      (let [stored      (metrics.tu/store-every-reachable-dimension! (:id metric))
            before      (metrics.tu/stored-dimension-list (:id metric))
            target-key  (fn [mapping] (lib-metric/field-ref->key (:target mapping)))
            read-list   (metrics.tu/metric-with-dimensions (:id metric))]
        (is (some #(= "connection" (-> % :group :type)) (:dimensions stored))
            "the stored list holds columns reachable through a foreign key")
        (testing "shows the same dimensions, in the same order and with the same ids"
          (is (= (mapv :id (:dimensions stored))
                 (mapv :id (:dimensions read-list))))
          (is (= (mapv :name (:dimensions stored))
                 (mapv :name (:dimensions read-list))))
          (is (every? #(= :status/active (:status %)) (:dimensions read-list))))
        (testing "maps each to the same column"
          (is (= (into {} (map (juxt :dimension-id target-key)) (:dimension_mappings stored))
                 (into {} (map (juxt :dimension-id target-key)) (:dimension_mappings read-list)))))
        (testing "is read as the curated list it converts to, which names each column and holds no Field id"
          (let [curated (:curated-dimensions (metrics.tu/metric-metadata (lib-metric/metadata-provider) (:id metric)))]
            (is (= (mapv :id (:dimensions stored)) (mapv :id curated)))
            (is (= {:column "EMAIL", :fk "USER_ID"}
                   (select-keys (m/find-first #(and (= "EMAIL" (:column %)) (:fk %)) curated)
                                [:column :fk :join-alias])))
            (is (not-any? #(some int? (vals %)) curated))))
        (testing "and reading it writes nothing"
          (is (= before (metrics.tu/stored-dimension-list (:id metric)))))))))

(deftest metric-earlier-format-list-keeps-orphaned-dimensions-orphaned-test
  (testing "a dimension in the earlier format whose target matches no column of the metric's query stays orphaned,
            also when a column of the query has its name"
    (mt/with-temp [:model/Card metric {:name          "Metric with a list in the earlier format"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (metrics.tu/count-metric-query :orders)}]
      (let [{:keys [dimensions dimension_mappings]} (metrics.tu/store-every-reachable-dimension! (:id metric))
            active    (m/find-first #(= "TOTAL" (:name %)) dimensions)
            dimension (fn [id dimension-name]
                        {:id id, :name dimension-name, :display-name dimension-name, :status :status/orphaned})
            mapping   (fn [id table-kw field-id]
                        {:type :table, :table-id (mt/id table-kw), :dimension-id id, :target [:field {} field-id]})
            gone-field "00000000-0000-0000-0000-000000000001"
            unmapped   "00000000-0000-0000-0000-000000000002"
            other-name "00000000-0000-0000-0000-000000000003"
            other-id   "00000000-0000-0000-0000-000000000004"]
        (t2/update! :model/Card :id (:id metric)
                    {:dimensions         [active
                                          (dimension gone-field "TOTAL")
                                          (dimension unmapped "SUBTOTAL")
                                          (dimension other-name "NAME")
                                          (dimension other-id "ID")]
                     :dimension_mappings [(m/find-first #(= (:id active) (:dimension-id %)) dimension_mappings)
                                          (mapping gone-field :orders Integer/MAX_VALUE)
                                          (mapping other-name :people (mt/id :people :name))
                                          (mapping other-id :products (mt/id :products :id))]})
        (doseq [[reader dimension-list] {"with-dimensions"
                                         (metrics.tu/metric-with-dimensions (:id metric))

                                         "compute-dimensions"
                                         (metrics/compute-dimensions :metadata/metric (:id metric))}]
          (testing reader
            (is (=? [{:id (:id active), :status :status/active}
                     {:id gone-field, :status :status/orphaned}
                     {:id unmapped, :status :status/orphaned}
                     {:id other-name, :status :status/orphaned}
                     {:id other-id, :status :status/orphaned}]
                    (:dimensions dimension-list)))
            (testing "only the dimension whose target is a column of the query has a mapping"
              (is (= [(:id active)]
                     (mapv :dimension-id (:dimension_mappings dimension-list)))))))))))

(deftest stored-lists->curated-dimensions-test
  (mt/with-temp [:model/Card metric {:name          "Metric with a list in the earlier format"
                                     :type          :metric
                                     :database_id   (mt/id)
                                     :table_id      (mt/id :orders)
                                     :dataset_query (metrics.tu/count-metric-query :orders)}]
    (let [{entity-id :entity_id, query :dataset_query} (t2/select-one :model/Card :id (:id metric))
          {:keys [dimensions dimension-mappings]} (metrics.tu/every-reachable-dimension-list entity-id query)
          card      {:entity_id          entity-id
                     :dataset_query      query
                     :dimensions         dimensions
                     :dimension_mappings dimension-mappings}
          email     (fn [curated]
                      (m/find-first #(and (= "EMAIL" (:column %)) (:fk %)) curated))]
      (testing "each card's list in the earlier format converts to a curated list, in order"
        (let [[with-fks without-fks] (metrics/stored-lists->curated-dimensions
                                      [card
                                       (update card :dimensions #(filterv (fn [dimension]
                                                                            (= "main" (-> dimension :group :type)))
                                                                          %))])]
          (is (= (mapv :id dimensions) (mapv :id with-fks)))
          (is (=? {:column "EMAIL", :fk "USER_ID", :name "EMAIL"} (email with-fks)))
          (is (< 0 (count without-fks) (count with-fks)))
          (is (not-any? :fk without-fks))))
      (testing "a card with no query has its list converted from the names of the Fields in its mappings"
        (let [[curated] (metrics/stored-lists->curated-dimensions [(assoc card :dataset_query {})])]
          (is (= (mapv :id dimensions) (mapv :id curated)))
          (is (=? {:column "EMAIL", :fk "USER_ID"} (email curated)))
          (is (= ["ID" "USER_ID" "PRODUCT_ID"] (mapv :column (take 3 curated))))))
      (testing "a card with no list in the earlier format has nil, and one with an empty list has an empty list"
        (is (= [nil nil []]
               (metrics/stored-lists->curated-dimensions [(assoc card :dimensions nil, :dimension_mappings nil)
                                                          (dissoc card :dimensions :dimension_mappings)
                                                          (assoc card :dimensions [], :dimension_mappings [])])))))))

(deftest with-default-dimension-test
  (mt/with-temp [:model/Card marked   {:name          "Marks a default dimension"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}
                 :model/Card unmarked {:name          "Curated, marks none"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}
                 :model/Card blank    {:name          "Not curated"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
    (metrics.tu/store-default-dimensions! (:id marked))
    (metrics.tu/store-default-dimensions! (:id unmarked))
    (let [[default-entry & others] (metrics.tu/curated-dimensions (:id marked))]
      (metrics.tu/store-curated-dimensions! (:id marked) (into [(assoc default-entry :default true)] others))
      (let [calls (atom 0)
            orig  (mt/original-fn #'lib-metric.dimension.jvm/compute-dimension-pairs)
            cards (t2/select :model/Card :id [:in (map :id [marked unmarked blank])] {:order-by [[:id :asc]]})
            [marked' unmarked' blank']
            (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/compute-dimension-pairs
                                        (fn [& args] (swap! calls inc) (apply orig args))]
              (metrics/with-default-dimension cards))]
        (testing "a card that marks a default dimension gets its dimension list"
          (is (= [(:id default-entry)]
                 (into [] (comp (filter :default) (map :id)) (:dimensions marked'))))
          (is (some #(= (:id default-entry) (:dimension-id %)) (:dimension_mappings marked'))))
        (testing "a card that marks none gets no list, curated or not"
          (is (nil? (:dimensions unmarked')))
          (is (nil? (:dimensions blank'))))
        (testing "and only the list of the card that marks one is computed"
          (is (= 1 @calls)))))))

(deftest curated-dimension-table-ids-test
  (mt/with-temp [:model/Card curated  {:name          "Curated"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (metrics.tu/count-metric-query :orders)}
                 :model/Card blank    {:name          "Not curated"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (metrics.tu/count-metric-query :orders)}
                 :model/Card question {:name          "Question"
                                       :type          :question
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (metrics.tu/count-metric-query :orders)}]
    (metrics.tu/store-curated-dimensions!
     (:id curated)
     [{:id (str (random-uuid)), :name "TOTAL", :column "TOTAL"}
      {:id (str (random-uuid)), :name "EMAIL", :column "EMAIL", :fk "USER_ID"}
      {:id (str (random-uuid)), :name "GONE", :column "NO_SUCH_COLUMN", :fk "PRODUCT_ID"}])
    (testing "a metric with a curated list has the tables its dimensions map to; an orphaned dimension maps to none"
      (is (= {(:id curated) #{(mt/id :orders) (mt/id :people)}}
             (metrics/curated-dimension-table-ids (mapv :id [curated blank question])))))))

(deftest measure-sync-dimensions-saves-nothing-when-one-measure-throws-test
  (testing "sync-dimensions! throws, and saves nothing, when the dimensions of one measure cannot be computed"
    (mt/with-temp [:model/Measure broken  {:name       "Broken"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (measure-definition (lib/count))}
                   :model/Measure healthy {:name       "Healthy"
                                           :creator_id (mt/user->id :rasta)
                                           :definition (measure-definition (lib/count))}]
      (let [original (mt/original-fn #'lib-metric.dimension.jvm/compute-dimension-pairs)]
        (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/compute-dimension-pairs
                                    (fn [mp owner-key & more]
                                      (if (= (str "measure/" (:id broken)) owner-key)
                                        (throw (ex-info "broken" {}))
                                        (apply original mp owner-key more)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"broken"
                                (metrics/sync-dimensions! :metadata/measure [(:id broken) (:id healthy)])))
          (is (nil? (t2/select-one-fn :dimensions :model/Measure :id (:id healthy)))))))))
