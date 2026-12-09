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

(defn- make-old-metric!
  "Return `card-id` to the state a metric created before v64 that never stored a dimension list is in: no stored
  dimensions, and a `card_schema` from before curated dimensions."
  [card-id]
  (t2/query-one {:update (t2/table-name :model/Card)
                 :set    {:card_schema        23
                          :dimensions         nil
                          :dimension_mappings nil}
                 :where  [:= :id card-id]}))

(defn- orders-metric-query
  "A metric-style query on ORDERS, a table with foreign keys."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/aggregate (lib/count)))))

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
      (make-old-metric! (:id old-metric))
      (doseq [{:keys [id]} [new-metric old-metric]]
        (metrics/sync-dimensions! :metadata/metric [id])
        (is (seq (:dimensions (metrics/compute-dimensions :metadata/metric id))))
        (is (seq (:dimensions (metrics.tu/metric-with-dimensions id))))
        (is (= {:dimensions nil, :dimension_mappings nil}
               (metrics.tu/stored-dimension-list id)))))))

(deftest metric-default-dimensions-follow-the-table-test
  (testing "a metric that stores no dimensions gets the columns of its own table, and none that a foreign key reaches,
            whether it was created before v64 or since"
    (mt/with-temp [:model/Card new-metric {:name          "New Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :orders)
                                           :dataset_query (orders-metric-query)}
                   :model/Card old-metric {:name          "Old Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :orders)
                                           :dataset_query (orders-metric-query)}]
      (make-old-metric! (:id old-metric))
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

(deftest metric-sync-dimensions-is-idempotent-test
  (testing "re-syncing an unchanged metric must not rewrite its dimensions. Every dimension carries
            the id of the column group it came from, and `dimensions-changed?` compares that id, so
            a group id generated afresh on each compute would make every sync — including the ones
            on read paths — perform a write."
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (metrics.tu/store-default-dimensions! (:id metric))
      (let [dimensions #(t2/select-one-fn :dimensions :model/Card :id (:id metric))
            before     (dimensions)]
        (is (seq before)
            "The metric should store dimensions")
        (metrics/sync-dimensions! :metadata/metric [(:id metric)])
        (is (= before (dimensions))
            "A sync over an unchanged metric rewrote the stored dimensions")))))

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
      (make-old-metric! (:id old-metric))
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
      (make-old-metric! (:id metric-a))
      (make-old-metric! (:id metric-b))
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
      (make-old-metric! (:id old-metric))
      (doseq [{:keys [id]} [new-metric old-metric]]
        (let [extract #(first (serialization/export-batch :model/Card [(t2/select-one :model/Card :id id)]))
              before  (extract)]
          (is (=? {:dimensions         (symbol "nil #_\"key is not present.\"")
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
          query (lib/breakout (orders-metric-query)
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
        (make-old-metric! (:id old-metric))
        (doseq [{:keys [id]} [new-metric old-metric]]
          (let [dimensions (:dimensions (metrics/compute-dimensions :metadata/metric id))]
            (is (seq dimensions))
            (is (empty? (filter :default dimensions)))))))))

(deftest metric-sync-dimensions-preserves-user-modifications-test
  (testing "sync-dimensions! preserves user modifications like display-name for metrics"
    (mt/with-temp [:model/Card metric {:name "Test Metric"
                                       :type :metric
                                       :database_id (mt/id)
                                       :table_id (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [first-dim (first (:dimensions (metrics.tu/store-default-dimensions! (:id metric))))
            dim-id (:id first-dim)]
        ;; Manually update the dimension to have a custom display name
        (t2/update! :model/Card :id (:id metric)
                    {:dimensions [{:id dim-id
                                   :name (:name first-dim)
                                   :display-name "My Custom Metric Dimension"
                                   :status :status/active}]})
        ;; Sync again
        (metrics/sync-dimensions! :metadata/metric [(:id metric)])
        (let [reloaded (t2/select-one :model/Card :id (:id metric))
              matching-dim (first (filter #(= dim-id (:id %)) (:dimensions reloaded)))]
          (is (= "My Custom Metric Dimension" (:display-name matching-dim))
              "User's custom display-name should be preserved"))))))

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

(deftest metric-sync-dimensions-does-not-re-add-removed-test
  (testing "sync-dimensions! does not re-add a user-removed dimension on subsequent syncs"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [{:keys [dimensions dimension_mappings]} (metrics.tu/store-default-dimensions! (:id metric))
            removed-id    (:id (first dimensions))
            kept          (rest dimensions)
            kept-ids      (into #{} (map :id) kept)
            kept-mappings (filter (comp kept-ids :dimension-id)
                                  dimension_mappings)]
        (is (>= (count dimensions) 2)
            "Venues should yield multiple dimensions to curate")
        ;; Simulate the user removing the first dimension (and its mapping).
        (t2/update! :model/Card :id (:id metric)
                    {:dimensions         kept
                     :dimension_mappings kept-mappings})
        (metrics/sync-dimensions! :metadata/metric [(:id metric)])
        (let [reloaded-ids (into #{} (map :id)
                                 (t2/select-one-fn :dimensions :model/Card :id (:id metric)))]
          (is (not (contains? reloaded-ids removed-id))
              "Removed dimension must not reappear")
          (is (= kept-ids reloaded-ids)
              "Only the curated dimensions remain"))
        (is (= kept-ids (into #{} (map :id) (:dimensions (metrics.tu/metric-with-dimensions (:id metric)))))
            "A reader sees the stored dimensions, not the default ones")))))

(deftest metric-emptied-dimensions-stay-empty-test
  (testing "a metric whose user removed every dimension keeps none: no sync and no read brings the default ones back"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      ;; User removes every dimension; the empty `:dimensions` is a stored list, not "no stored list".
      (t2/update! :model/Card :id (:id metric) {:dimensions         []
                                                :dimension_mappings []})
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (is (= [] (t2/select-one-fn :dimensions :model/Card :id (:id metric))))
      (is (= [] (:dimensions (metrics.tu/metric-with-dimensions (:id metric)))))
      (is (= [] (:dimensions (metrics/compute-dimensions :metadata/metric (:id metric))))))))

(deftest metric-sync-dimensions-orphans-deleted-column-test
  (testing "sync-dimensions! marks a dimension whose underlying column no longer exists as orphaned"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [{:keys [dimensions dimension_mappings]} (metrics.tu/store-default-dimensions! (:id metric))
            dim     (first dimensions)
            mapping (m/find-first #(= (:id dim) (:dimension-id %))
                                  dimension_mappings)
            ;; Repoint this dimension at a column the venues query can't see (users.name is not
            ;; reachable from venues), simulating a deleted column — keeping the rest of the
            ;; field ref (incl. :lib/uuid) intact.
            orphan-mapping (assoc-in mapping [:target 2] (mt/id :users :name))]
        (t2/update! :model/Card :id (:id metric)
                    {:dimensions         [dim]
                     :dimension_mappings [orphan-mapping]})
        (metrics/sync-dimensions! :metadata/metric [(:id metric)])
        (let [reloaded (first (t2/select-one-fn :dimensions :model/Card :id (:id metric)))]
          (is (= :status/orphaned (:status reloaded))
              "A dimension with a missing column should be orphaned")
          (is (some? (:status-message reloaded))
              "Orphaned dimension should carry a status message"))))))

(deftest compute-dimensions-refreshes-status-of-stored-list-test
  (testing "compute-dimensions reports a stored dimension whose column the query cannot reach as orphaned, and stores
            nothing"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [{:keys [dimensions dimension_mappings]} (metrics.tu/store-default-dimensions! (:id metric))
            dim            (first dimensions)
            mapping        (m/find-first #(= (:id dim) (:dimension-id %)) dimension_mappings)
            ;; users.name is not reachable from venues.
            orphan-mapping (assoc-in mapping [:target 2] (mt/id :users :name))]
        (t2/update! :model/Card :id (:id metric) {:dimensions [dim] :dimension_mappings [orphan-mapping]})
        (is (=? {:dimensions [{:id (:id dim) :status :status/orphaned}]}
                (metrics/compute-dimensions :metadata/metric (:id metric))))
        (testing "the stored status is unchanged"
          (is (=? [{:id (:id dim) :status (:status dim)}]
                  (t2/select-one-fn :dimensions :model/Card :id (:id metric)))))))))

(deftest with-dimensions-test
  (mt/with-temp [:model/Card stored {:name          "Stored"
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
    (let [dimension-list (metrics.tu/store-default-dimensions! (:id stored))
          one-dimension  (update dimension-list :dimensions #(vec (take 1 %)))]
      (t2/update! :model/Card :id (:id stored) (select-keys one-dimension [:dimensions]))
      (let [cards (t2/select :model/Card :id [:in (map :id [stored blank question])] {:order-by [[:id :asc]]})
            [stored' blank' question'] (metrics/with-dimensions cards)]
        (testing "a card that stores dimensions keeps them"
          (is (= (:dimensions one-dimension) (:dimensions stored'))))
        (testing "a card that stores none gets its default ones"
          (is (= (count (:dimensions dimension-list)) (count (:dimensions blank'))))
          (is (= (count (:dimension_mappings dimension-list)) (count (:dimension_mappings blank')))))
        (testing "a card that is not a metric is returned as it is"
          (is (nil? (:dimensions question'))))
        (testing "nothing is stored"
          (is (nil? (:dimensions (metrics.tu/stored-dimension-list (:id blank))))))))))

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
                                     :dataset_query (orders-metric-query)}
                 :model/Card blank  {:name          "Legacy Metric Without Dimensions"
                                     :type          :metric
                                     :database_id   (mt/id)
                                     :table_id      (mt/id :orders)
                                     :dataset_query (orders-metric-query)}]
    (metrics.tu/store-default-dimensions! (:id stored))
    ;; Raw UPDATE, so the rows look like they were written before curated dimensions existed.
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
      (let [{:keys [dimensions dimension_mappings]} (t2/select-one :model/Card :id (:id stored))
            default (filter :default dimensions)
            target  (some #(when (= (:id (first default)) (:dimension-id %)) (:target %)) dimension_mappings)]
        (is (= 1 (count default)))
        (is (= :month (:default-temporal-unit (first default))))
        (is (= (mt/id :orders :created_at) (nth target 2 nil)))))
    (testing "one that stores no dimensions gets the default ones, which have no default dimension"
      (let [{:keys [dimensions]} (metrics.tu/metric-with-dimensions (:id blank))]
        (is (seq dimensions))
        (is (not-any? :default dimensions))))))

(defn- insert-metrics-with-stale-dimensions!
  "Insert `n` metrics on the same Table that store their default dimensions, each with its first dimension wrongly
  marked as orphaned, so that a sync has a change to store, and return their ids."
  [n]
  (let [ids (t2/insert-returning-pks! :model/Card (repeatedly n #(merge (mt/with-temp-defaults :model/Card)
                                                                        {:name          "Stale Metric"
                                                                         :type          :metric
                                                                         :database_id   (mt/id)
                                                                         :table_id      (mt/id :venues)
                                                                         :dataset_query (metric-query)})))]
    (doseq [id ids]
      (let [{:keys [dimensions]} (metrics.tu/store-default-dimensions! id)]
        (t2/update! :model/Card :id id
                    {:dimensions (assoc-in (vec dimensions) [0 :status] :status/orphaned)})))
    ids))

(defn- first-dimension-status
  [card-id]
  (:status (first (t2/select-one-fn :dimensions :model/Card :id card-id))))

(deftest sync-dimensions-saves-nothing-when-one-metric-throws-test
  (testing "sync-dimensions! throws, and saves nothing, when the dimensions of one metric cannot be computed"
    (mt/with-model-cleanup [:model/Card]
      (let [[broken-id healthy-id] (insert-metrics-with-stale-dimensions! 2)
            original               (mt/original-fn #'metrics/dimension-changes)]
        (mt/with-dynamic-fn-redefs [metrics/dimension-changes (fn [mp entity]
                                                                (if (= broken-id (:id entity))
                                                                  (throw (ex-info "broken" {}))
                                                                  (original mp entity)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"broken"
                                (metrics/sync-dimensions! :metadata/metric [broken-id healthy-id])))
          (is (= :status/orphaned (first-dimension-status healthy-id))))))))
