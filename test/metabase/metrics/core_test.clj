(ns metabase.metrics.core-test
  "Tests for metrics.core dimension sync functionality."
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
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

;;; ------------------------------------------------ Metric Dimension Sync Tests ------------------------------------------------

(deftest metric-sync-dimensions-basic-test
  (testing "sync-dimensions! computes and persists dimensions from visible columns for metrics"
    (mt/with-temp [:model/Card metric {:name "Test Metric"
                                       :type :metric
                                       :database_id (mt/id)
                                       :table_id (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (let [reloaded (t2/select-one :model/Card :id (:id metric))]
        (is (some? (:dimensions reloaded))
            "Should have dimensions populated")
        (is (some? (:dimension_mappings reloaded))
            "Should have dimension-mappings populated")
        ;; Venues table has ID, NAME, CATEGORY_ID, LATITUDE, LONGITUDE, PRICE columns
        (is (>= (count (:dimensions reloaded)) 1)
            "Should have at least one dimension from the venues table")
        (is (= (count (:dimensions reloaded)) (count (:dimension_mappings reloaded)))
            "Should have same number of dimensions and mappings")))))

(deftest metric-sync-dimensions-persists-on-first-read-test
  (testing "sync-dimensions! persists dimensions and mappings to database for metrics"
    (mt/with-temp [:model/Card metric {:name "Test Metric"
                                       :type :metric
                                       :database_id (mt/id)
                                       :table_id (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (is (nil? (:dimensions (t2/select-one :model/Card :id (:id metric))))
          "Dimensions should be nil before sync")
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (let [reloaded (t2/select-one :model/Card :id (:id metric))]
        (is (some? (:dimensions reloaded))
            "Dimensions should be persisted to database")
        (is (some? (:dimension_mappings reloaded))
            "Dimension mappings should be persisted to database")))))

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
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (let [dimensions #(t2/select-one-fn :dimensions :model/Card :id (:id metric))
            before     (dimensions)]
        (is (seq before)
            "Dimensions should be persisted by the first sync")
        (metrics/sync-dimensions! :metadata/metric [(:id metric)])
        (is (= before (dimensions))
            "A second sync over an unchanged metric rewrote the stored dimensions")))))

(deftest metric-sync-dimensions-persists-schema-upgraded-dimensions-test
  (testing "sync-dimensions! persists dimensions generated by the legacy metric schema upgrade (UXW-4808)"
    (mt/with-temp [:model/Card metric {:name          "Legacy Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (t2/query-one {:update (t2/table-name :model/Card)
                     :set    {:card_schema 23, :dimensions nil, :dimension_mappings nil}
                     :where  [:= :id (:id metric)]})
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (let [stored     (t2/query-one {:select [:dimensions :dimension_mappings]
                                      :from   [(t2/table-name :model/Card)]
                                      :where  [:= :id (:id metric)]})
            first-ids (mapv :id (:dimensions (t2/select-one :model/Card :id (:id metric))))
            next-ids  (mapv :id (:dimensions (t2/select-one :model/Card :id (:id metric))))]
        (is (some? (:dimensions stored)))
        (is (some? (:dimension_mappings stored)))
        (is (= first-ids next-ids))))))

(defn- uncurate!
  "Return `card-id` to the state a metric created before curated dimensions shipped is in: no stored dimensions, and
  a `card_schema` old enough that the 23->24 backfill still runs on read."
  [card-id]
  (t2/query-one {:update (t2/table-name :model/Card)
                 :set    {:card_schema        23
                          :dimensions         nil
                          :dimension_mappings nil}
                 :where  [:= :id card-id]}))

(deftest metric-upgraded-dimension-ids-are-stable-without-a-write-test
  (testing "Backfilled dimension IDs are stable across reads even without persisting (UXW-4943)"
    (mt/with-temp [:model/Card metric {:name          "Legacy Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (uncurate! (:id metric))
      (let [ids #(mapv :id (:dimensions (t2/select-one :model/Card :id (:id metric))))]
        (is (seq (ids))
            "the backfill produces dimensions")
        (is (= (ids) (ids))
            "two reads agree")
        (is (nil? (:dimensions (t2/query-one {:select [:dimensions]
                                              :from   [(t2/table-name :model/Card)]
                                              :where  [:= :id (:id metric)]})))
            "and neither read persisted anything")))))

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
      (uncurate! (:id metric-a))
      (uncurate! (:id metric-b))
      (let [ids #(into #{} (map :id) (:dimensions (t2/select-one :model/Card :id %)))
            a   (ids (:id metric-a))
            b   (ids (:id metric-b))]
        (is (seq a))
        (is (= (count a) (count b))
            "the same query produces the same number of dimensions")
        (is (empty? (set/intersection a b))
            "but no id is shared between the two metrics")))))

(deftest metric-upgraded-dimensions-serialize-identically-across-reads-test
  (testing "Pre-curation metrics serialize stably; no remote sync churn (UXW-4943)"
    (mt/with-temp [:model/Card metric {:name          "Legacy Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (uncurate! (:id metric))
      (let [extract #(first (serialization/export-batch :model/Card [(t2/select-one :model/Card :id (:id metric))]))
            before  (extract)]
        (is (= {} (select-keys before [:card_schema :dimensions :dimension_mappings]))
            "the backfilled dimensions are not part of what a metric serializes to")
        (is (= before (extract))
            "two extractions of the same un-curated metric agree")
        (metrics/sync-dimensions! :metadata/metric [(:id metric)])
        (is (= before (extract))
            "and persisting the backfill leaves the serialization untouched")))))

(deftest metric-sync-dimensions-picks-no-default-test
  (testing "new metrics are seeded with a curated dimension list and no default dimension"
    (let [mp (mt/metadata-provider)
          orders-query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                         :type          :metric
                                         :database_id   (mt/id)
                                         :table_id      (mt/id :orders)
                                         :dataset_query orders-query}]
        (metrics/sync-dimensions! :metadata/metric [(:id metric)])
        (let [dimensions (t2/select-one-fn :dimensions :model/Card :id (:id metric))]
          (is (seq dimensions))
          (is (empty? (filter :default dimensions))))))))

(deftest metric-sync-dimensions-preserves-user-modifications-test
  (testing "sync-dimensions! preserves user modifications like display-name for metrics"
    (mt/with-temp [:model/Card metric {:name "Test Metric"
                                       :type :metric
                                       :database_id (mt/id)
                                       :table_id (mt/id :venues)
                                       :dataset_query (metric-query)}]
      ;; First sync to get dimensions
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (let [first-dim (first (:dimensions (t2/select-one :model/Card :id (:id metric))))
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

(deftest metric-sync-dimensions-no-op-without-query-test
  (testing "sync-dimensions! is a no-op when dataset_query is empty for metrics"
    (mt/with-temp [:model/Card metric {:name "Test Metric"
                                       :type :metric
                                       :database_id (mt/id)
                                       :table_id (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (t2/update! :model/Card :id (:id metric) {:dataset_query {}})
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (let [reloaded (t2/select-one :model/Card :id (:id metric))]
        (is (nil? (:dimensions reloaded))
            "Dimensions should remain nil when query is empty")
        (is (nil? (:dimension_mappings reloaded))
            "Dimension mappings should remain nil when query is empty")))))

(deftest metric-sync-dimensions-sql-model-test
  (testing "sync-dimensions! computes dimensions for a metric built on a native-SQL model (UXW-4475)"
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
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (let [reloaded (t2/select-one :model/Card :id (:id metric))]
        (is (= #{"ID" "NAME" "CATEGORY_ID"}
               (into #{} (map :name) (:dimensions reloaded)))
            "dimensions come from the model's result_metadata")
        (is (= (count (:dimensions reloaded)) (count (:dimension_mappings reloaded))))))))

(deftest metric-sync-dimensions-does-not-re-add-removed-test
  (testing "sync-dimensions! does not re-add a user-removed dimension on subsequent syncs"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (let [{:keys [dimensions dimension_mappings]} (t2/select-one :model/Card :id (:id metric))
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
              "Only the curated dimensions remain"))))))

(deftest metric-sync-dimensions-does-not-reseed-when-emptied-test
  (testing "sync-dimensions! does not regenerate dimensions after the user removes them all"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      ;; User removes every dimension; the empty `:dimensions` is authoritative, not "uninitialized".
      (t2/update! :model/Card :id (:id metric) {:dimensions         []
                                                :dimension_mappings []})
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (is (zero? (count (t2/select-one-fn :dimensions :model/Card :id (:id metric))))
          "Emptied dimensions must not be re-seeded"))))

(deftest metric-sync-dimensions-orphans-deleted-column-test
  (testing "sync-dimensions! marks a dimension whose underlying column no longer exists as orphaned"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (metrics/sync-dimensions! :metadata/metric [(:id metric)])
      (let [{:keys [dimensions dimension_mappings]} (t2/select-one :model/Card :id (:id metric))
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

(deftest pre-curation-legacy-metric-recovers-default-dimension-on-read-test
  (testing "a pre-curation metric stored as legacy MBQL gets its breakout's dimension as the default on read"
    (mt/with-temp [:model/Card metric {:name          "Legacy Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (metric-query)}]
      ;; Raw UPDATE, so the row looks like it was written before curated dimensions existed.
      (t2/query-one {:update (t2/table-name :model/Card)
                     :set    {:card_schema        23
                              :dimensions         nil
                              :dimension_mappings nil
                              :dataset_query      (json/encode
                                                   {:database (mt/id)
                                                    :type     :query
                                                    :query    {:source-table (mt/id :orders)
                                                               :aggregation  [[:count]]
                                                               :breakout     [[:field (mt/id :orders :created_at)
                                                                               {:temporal-unit :month}]]}})}
                     :where  [:= :id (:id metric)]})
      (let [{:keys [dimensions dimension_mappings]} (t2/select-one :model/Card :id (:id metric))
            default (filter :default dimensions)
            target  (some #(when (= (:id (first default)) (:dimension-id %)) (:target %)) dimension_mappings)]
        (is (seq dimensions)
            "The schema upgrade should have backfilled the full dimension set")
        (is (= 1 (count default)))
        (is (= :month (:default-temporal-unit (first default))))
        (is (= (mt/id :orders :created_at) (nth target 2 nil)))))))

;;; ------------------------------------------ Database-wide backfill ------------------------------------------

(deftest sync-metric-dimensions-for-database-backfills-empty-test
  (testing "sync-metric-dimensions-for-database! backfills metrics whose dimensions were never synced"
    (mt/with-temp [:model/Card metric {:name          "Backfill Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (is (nil? (:dimensions (t2/select-one :model/Card :id (:id metric))))
          "precondition: dimensions empty before backfill")
      (metrics/sync-metric-dimensions-for-database! (mt/id))
      (is (seq (:dimensions (t2/select-one :model/Card :id (:id metric))))
          "backfill populates dimensions for the metric")
      (is (seq (:dimension_mappings (t2/select-one :model/Card :id (:id metric))))
          "backfill populates dimension_mappings for the metric"))))

(defn- insert-metrics-without-dimensions!
  "Insert `n` metrics on the same Table with no stored dimensions and return their ids."
  [n]
  (t2/insert-returning-pks! :model/Card (repeatedly n #(merge (mt/with-temp-defaults :model/Card)
                                                              {:name          "Backfill Metric"
                                                               :type          :metric
                                                               :database_id   (mt/id)
                                                               :table_id      (mt/id :venues)
                                                               :dataset_query (metric-query)}))))

(defn- database-backfill-statement-count!
  "The number of app DB statements the database-wide backfill runs for `n` new metrics with no dimensions."
  [n]
  (insert-metrics-without-dimensions! n)
  (t2/with-call-count [call-count]
    (metrics/sync-metric-dimensions-for-database! (mt/id))
    (call-count)))

(defn- single-sync-statement-count!
  "The number of app DB statements the sync of one new metric with no dimensions runs."
  []
  (let [[id] (insert-metrics-without-dimensions! 1)]
    (t2/with-call-count [call-count]
      (metrics/sync-dimensions! :metadata/metric [id])
      (call-count))))

(deftest sync-metric-dimensions-for-database-statement-count-test
  (testing "the database-wide backfill of 4 more metrics adds fewer statements than 2 single syncs"
    (mt/with-model-cleanup [:model/Card]
      (database-backfill-statement-count! 2)
      (single-sync-statement-count!)
      (let [single (single-sync-statement-count!)
            few    (database-backfill-statement-count! 2)
            many   (database-backfill-statement-count! 6)]
        (is (< (- many few) (* 2 single)))))))

(deftest sync-dimensions-skip-failures-syncs-other-metrics-test
  (testing "sync-dimensions! with :skip-failures? syncs the other metrics when the dimensions of one cannot be computed"
    (mt/with-model-cleanup [:model/Card]
      (let [[broken-id healthy-id] (insert-metrics-without-dimensions! 2)
            original               (mt/original-fn #'metrics/dimension-changes)]
        (mt/with-dynamic-fn-redefs [metrics/dimension-changes (fn [mp entity initialized?]
                                                                (if (= broken-id (:id entity))
                                                                  (throw (ex-info "broken" {}))
                                                                  (original mp entity initialized?)))]
          (testing "sync-dimensions! throws and saves nothing"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"broken"
                                  (metrics/sync-dimensions! :metadata/metric [broken-id healthy-id])))
            (is (nil? (:dimensions (t2/select-one [:report_card :dimensions] :id healthy-id)))))
          (metrics/sync-dimensions! :metadata/metric [broken-id healthy-id] {:skip-failures? true}))
        (is (seq (:dimensions (t2/select-one [:report_card :dimensions] :id healthy-id))))
        (is (nil? (:dimensions (t2/select-one [:report_card :dimensions] :id broken-id))))))))
