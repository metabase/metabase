(ns metabase.metrics.core-test
  "Tests for metrics.core dimension sync functionality."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib-metric.dimension.jvm :as lib-metric.dimension.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.test-util :as metrics.tu]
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
        (is (= {:curated_dimensions               nil
                :dimensions_for_downgrade         nil
                :dimension_mappings_for_downgrade nil}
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
          (is (= {:curated_dimensions               nil
                  :dimensions_for_downgrade         nil
                  :dimension_mappings_for_downgrade nil}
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
