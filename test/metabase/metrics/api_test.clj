(ns metabase.metrics.api-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.metrics.api-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.collections.models.collection :as collection]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

(defn- do-with-sample-metrics-archived
  "Temporarily archive any metric cards belonging to the sample database so they
   don't interfere with test assertions. Restores them after `thunk` completes."
  [thunk]
  (let [sample-db-id   (t2/select-one-pk :model/Database :is_sample true)
        metric-ids     (when sample-db-id
                         (t2/select-pks-vec :model/Card
                                            :type :metric
                                            :archived false
                                            :database_id sample-db-id))]
    (if (seq metric-ids)
      (try
        (t2/query {:update (t2/table-name :model/Card)
                   :set    {:archived true}
                   :where  [:in :id metric-ids]})
        (thunk)
        (finally
          (t2/query {:update (t2/table-name :model/Card)
                     :set    {:archived false}
                     :where  [:in :id metric-ids]})))
      (thunk))))

(defmacro with-sample-metrics-archived
  "Execute `body` with any sample-database metric cards temporarily archived."
  [& body]
  `(do-with-sample-metrics-archived (fn [] ~@body)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              GET /api/metric/                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest list-metric-returns-accessible-metric-test
  (testing "GET /api/metric returns metric the user has access to"
    (with-sample-metrics-archived
      (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                         :type          :metric
                                         :description   "A test metric"
                                         :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (let [response (mt/user-http-request :rasta :get 200 "metric")]
          (is (= 1 (:total response)))
          (is (= 500 (:limit response)))
          (is (= 0 (:offset response)))
          (is (= 1 (count (:data response))))
          (let [returned-metric (first (:data response))]
            (is (= (:id metric) (:id returned-metric)))
            (is (= "Test Metric" (:name returned-metric)))
            (is (= "A test metric" (:description returned-metric)))))))))

(deftest list-metric-limit-test
  (testing "GET /api/metric respects limit parameter"
    (with-sample-metrics-archived
      (mt/with-temp [:model/Card _metric1 {:name          "Metric A"
                                           :type          :metric
                                           :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                     :model/Card _metric2 {:name          "Metric B"
                                           :type          :metric
                                           :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                     :model/Card _metric3 {:name          "Metric C"
                                           :type          :metric
                                           :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (let [response (mt/user-http-request :rasta :get 200 "metric" :limit 2)]
          (is (= 3 (:total response)))
          (is (= 2 (:limit response)))
          (is (= 2 (count (:data response)))))))))

(deftest list-metric-offset-test
  (testing "GET /api/metric respects offset parameter"
    (with-sample-metrics-archived
      (mt/with-temp [:model/Card _metric1 {:name          "Metric A"
                                           :type          :metric
                                           :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                     :model/Card _metric2 {:name          "Metric B"
                                           :type          :metric
                                           :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                     :model/Card _metric3 {:name          "Metric C"
                                           :type          :metric
                                           :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (let [response (mt/user-http-request :rasta :get 200 "metric" :offset 1 :limit 2)]
          (is (= 3 (:total response)))
          (is (= 1 (:offset response)))
          (is (= 2 (count (:data response)))))))))

(deftest list-metric-excludes-archived-test
  (testing "GET /api/metric does not return archived metric"
    (with-sample-metrics-archived
      (mt/with-temp [:model/Card _metric {:name          "Archived Metric"
                                          :type          :metric
                                          :archived      true
                                          :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (is (= 0 (:total (mt/user-http-request :rasta :get 200 "metric"))))))))

(deftest list-metric-excludes-non-metric-test
  (testing "GET /api/metric does not return non-metric cards"
    (with-sample-metrics-archived
      (mt/with-temp [:model/Card _card {:name          "Regular Card"
                                        :type          :question
                                        :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (is (= 0 (:total (mt/user-http-request :rasta :get 200 "metric"))))))))

(deftest list-metric-hydrates-collection-test
  (testing "GET /api/metric hydrates collection information"
    (mt/with-model-cleanup [:model/Collection]
      (let [collection (first (collection/create-collections! [{:location "/" :name "Test Collection"}]))]
        (mt/with-temp [:model/Card _metric {:name          "Metric in Collection"
                                            :type          :metric
                                            :collection_id (:id collection)
                                            :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
          (let [response        (mt/user-http-request :rasta :get 200 "metric")
                returned-metric (first (:data response))]
            (is (= (:id collection) (:collection_id returned-metric)))
            (is (= (:id collection) (get-in returned-metric [:collection :id])))
            (is (= "Test Collection" (get-in returned-metric [:collection :name])))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            GET /api/metric/:id                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest fetch-metric-test
  (testing "GET /api/metric/:id"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :description   "A test metric"
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [response (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))]
        (is (= (:id metric) (:id response)))
        (is (= "Test Metric" (:name response)))
        (is (= "A test metric" (:description response)))))))

(deftest fetch-metric-not-found-test
  (testing "GET /api/metric/:id returns 404 for non-existent metric"
    (is (= "Not found."
           (mt/user-http-request :rasta :get 404 (str "metric/" Integer/MAX_VALUE))))))

(deftest fetch-metric-hydrates-dimensions-test
  (testing "GET /api/metric/:id returns dimensions and dimension_mappings"
    (mt/with-temp [:model/Card metric {:name          "Metric with Dimensions"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [response (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))]
        (is (contains? response :dimensions))
        (is (contains? response :dimension_mappings))))))

(deftest fetch-metric-normalizes-nil-dimensions-test
  (testing "GET /api/metric/:id returns empty lists when dimensions cannot be hydrated"
    (mt/with-temp [:model/Card metric {:name "Metric without a query"
                                       :type :metric}]
      (let [response (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))]
        (is (= [] (:dimensions response)))
        (is (= [] (:dimension_mappings response)))))))

(deftest fetch-metric-permissions-test
  (testing "GET /api/metric/:id respects collection permissions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card metric {:name          "Protected Metric"
                                         :type          :metric
                                         :collection_id (:id collection)
                                         :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (testing "returns 403 without permissions"
          (is (= "You don't have permissions to do that."
                 (mt/user-http-request :rasta :get 403 (str "metric/" (:id metric))))))))))

(deftest fetch-metric-rejects-non-metric-card-test
  (testing "GET /api/metric/:id returns 404 for non-metric cards"
    (mt/with-temp [:model/Card card {:name          "Regular Question"
                                     :type          :question
                                     :dataset_query (mt/mbql-query venues)}]
      (is (= "Not found."
             (mt/user-http-request :rasta :get 404 (str "metric/" (:id card))))))))

(deftest fetch-metric-does-not-store-dimensions-test
  (testing "a metric Card stores no dimensions until a user edits them. Creating the Card writes none, and the GET
            returns its default ones, computed for the response, and writes nothing to the Card."
    (mt/with-temp [:model/Card metric {:name          "Metric with Dimensions"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [stored-row #(t2/query-one {:select [:*]
                                       :from   [(t2/table-name :model/Card)]
                                       :where  [:= :id (:id metric)]})
            before     (stored-row)]
        (testing "no dimensions saved initially"
          (is (nil? (:dimensions before)))
          (is (nil? (:dimension_mappings before))))
        (testing "response contains dimensions with active status"
          (let [response (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))]
            (is (seq (:dimensions response)))
            (is (seq (:dimension_mappings response)))
            (is (every? #(= "status/active" (:status %)) (:dimensions response)))
            (testing "and a second read returns the same dimensions, with the same ids"
              (is (= (:dimensions response)
                     (:dimensions (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))))))))
        (testing "the stored Card is as it was: no dimensions, and no other column changed"
          (is (= before (stored-row))))))))

(deftest fetch-metric-excludes-orphaned-dimensions-test
  (testing "GET /api/metric/:id excludes orphaned dimensions unless explicitly requested"
    (mt/with-temp [:model/Card metric {:name          "Metric with orphaned dimension"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (metrics.tu/store-default-dimensions! (:id metric))
      (let [orphan-id            (metrics.tu/orphan-first-dimension! (:id metric))
            others               (rest (metrics.tu/curated-dimensions (:id metric)))
            stored               (metrics.tu/stored-dimension-list (:id metric))
            response             (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))
            response-ids         (into #{} (map :id) (:dimensions response))
            response-mapping-ids (into #{} (map :dimension_id) (:dimension_mappings response))]
        (is (= (into #{} (map :id) others) response-ids))
        (is (not (contains? response-ids orphan-id)))
        (is (not (contains? response-mapping-ids orphan-id)))
        (testing "a user who is not an admin does not get it even when asking for orphaned dimensions"
          (is (= (into #{} (map :id) others)
                 (into #{} (map :id) (:dimensions (mt/user-http-request :rasta :get 200
                                                                        (str "metric/" (:id metric))
                                                                        :include-orphaned true))))))
        (let [response (mt/user-http-request :crowberto :get 200
                                             (str "metric/" (:id metric))
                                             :include-orphaned true)
              orphan'  (some #(when (= orphan-id (:id %)) %) (:dimensions response))]
          (is (= "status/orphaned" (:status orphan')))
          (testing "an orphaned dimension has no mapping, since its column is gone"
            (is (= (into #{} (map :id) others)
                   (into #{} (map :dimension_id) (:dimension_mappings response))))))
        (testing "the status is computed for the response, and nothing is stored"
          (is (= stored (metrics.tu/stored-dimension-list (:id metric)))))))))

(deftest fetch-metric-dimensions-have-has-field-values-test
  (testing "GET /api/metric/:id returns dimensions with has-field-values populated"
    (mt/with-temp [:model/Card metric {:name          "Metric with HFV"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [response   (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))
            dimensions (:dimensions response)]
        (is (seq dimensions) "should have dimensions")
        (testing "at least some dimensions have has_field_values"
          (let [dims-with-hfv (filter :has_field_values dimensions)]
            (is (seq dims-with-hfv)
                "at least some dimensions should have has_field_values")
            (doseq [dim dims-with-hfv]
              (is (#{"list" "search" "none"} (:has_field_values dim))
                  (str "dimension " (:name dim) " has_field_values should be list, search, or none")))))))))

(deftest fetch-metric-dimension-wire-format-test
  (testing "GET /api/metric/:id serves dimensions and dimension_mappings with snake_case keys on the wire"
    (mt/with-temp [:model/Card metric {:name          "Wire Format Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [{:keys [dimensions dimension_mappings]}
            (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))]
        (is (seq dimensions))
        (is (seq dimension_mappings))
        (testing "dimension keys are snake_case"
          (doseq [dim dimensions]
            (is (string? (:display_name dim)))
            (is (string? (:effective_type dim)))
            (is (not (contains? dim :display-name))
                (str "kebab-case :display-name leaked onto the wire: " (pr-str (keys dim))))
            (when (contains? dim :has_field_values)
              (is (string? (:has_field_values dim))))
            (when-let [group (:group dim)]
              (is (string? (:display_name group))
                  (str "group keys should be snake_case: " (pr-str (keys group)))))
            (testing "sources entries keep the kebab-case :field-id key"
              (doseq [source (:sources dim)]
                (is (contains? source :field-id)
                    (str "source keys: " (pr-str (keys source))))))))
        (testing "mapping keys are snake_case, target untouched"
          (doseq [mapping dimension_mappings]
            (is (string? (:dimension_id mapping)))
            (is (int? (:table_id mapping)))
            (is (sequential? (:target mapping)))
            (is (not (contains? mapping :dimension-id))
                (str "kebab-case :dimension-id leaked onto the wire: " (pr-str (keys mapping))))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          POST /api/metric/dataset                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dataset-endpoint-requires-definition-test
  (testing "POST /api/metric/dataset requires definition"
    (is (some? (mt/user-http-request :rasta :post 400 "metric/dataset" {})))))

(deftest dataset-endpoint-requires-expression-test
  (testing "POST /api/metric/dataset requires expression in definition"
    (is (some? (mt/user-http-request :rasta :post 400 "metric/dataset"
                                     {:definition {}})))))

(deftest dataset-endpoint-rejects-duplicate-uuids-test
  (testing "POST /api/metric/dataset rejects duplicate UUIDs in expression"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (is (some? (mt/user-http-request :rasta :post 400 "metric/dataset"
                                       {:definition {:expression [:- {}
                                                                  [:metric {:lib/uuid "a"} (:id metric)]
                                                                  [:metric {:lib/uuid "a"} (:id metric)]]}}))))))

(deftest dataset-endpoint-metric-source-test
  (testing "POST /api/metric/dataset with metric expression"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (let [response (mt/user-http-request :rasta :post 202 "metric/dataset"
                                           {:definition {:expression [:metric {:lib/uuid "a"} (:id metric)]}})]
        (is (= "completed" (:status response)))
        (is (= 1 (:row_count response)))
        (is (= [[100]] (get-in response [:data :rows])))))))

(deftest dataset-endpoint-measure-source-test
  (testing "POST /api/metric/dataset with measure expression"
    (let [mp               (mt/metadata-provider)
          table-metadata   (lib.metadata/table mp (mt/id :venues))
          mbql5-definition (-> (lib/query mp table-metadata)
                               (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Measure measure {:name       "Test Measure"
                                             :definition mbql5-definition}]
        (mt/with-full-data-perms-for-all-users!
          (let [response (mt/user-http-request :rasta :post 202 "metric/dataset"
                                               {:definition {:expression [:measure {:lib/uuid "a"} (:id measure)]}})]
            (is (= "completed" (:status response)))
            (is (= 1 (:row_count response)))
            (is (= [[100]] (get-in response [:data :rows])))))))))

(deftest dataset-endpoint-measure-required-filter-test
  (testing "POST /api/metric/dataset rejects a measure with no filter on its Table's required field"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                               {:required_filter_field_id (mt/id :orders :created_at)
                                :required_filter_set_at   (t/minus (t/offset-date-time) (t/minutes 1))}
        (mt/with-temp [:model/Measure measure {:name       "Number of orders"
                                               :definition (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                               (lib/aggregate (lib/count)))}]
          (is (=? {:status "failed"
                   :error  "Queries on Orders need a filter on Created At."}
                  (mt/user-http-request :crowberto :post 400 "metric/dataset"
                                        {:definition {:expression [:measure {:lib/uuid "a"} (:id measure)]}}))))))))

(deftest dataset-endpoint-metric-not-found-test
  (testing "POST /api/metric/dataset returns 404 for non-existent metric"
    (is (= "Not found."
           (mt/user-http-request :rasta :post 404 "metric/dataset"
                                 {:definition {:expression [:metric {:lib/uuid "a"} Integer/MAX_VALUE]}})))))

(deftest dataset-endpoint-measure-not-found-test
  (testing "POST /api/metric/dataset returns 404 for non-existent measure"
    (is (= "Not found."
           (mt/user-http-request :rasta :post 404 "metric/dataset"
                                 {:definition {:expression [:measure {:lib/uuid "a"} Integer/MAX_VALUE]}})))))

(deftest dataset-endpoint-metric-permissions-test
  (testing "POST /api/metric/dataset respects metric collection permissions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card metric {:name          "Protected Metric"
                                         :type          :metric
                                         :collection_id (:id collection)
                                         :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403 "metric/dataset"
                                     {:definition {:expression [:metric {:lib/uuid "a"} (:id metric)]}})))))))

(deftest dataset-endpoint-metric-without-query-building-permissions-test
  (testing "POST /api/metric/dataset runs a readable metric without query-building permissions"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      (mt/with-no-data-perms-for-all-users!
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/view-data :unrestricted)
        (data-perms/set-database-permission! (perms-group/all-users) (mt/id) :perms/create-queries :no)
        (is (= [[100]]
               (-> (mt/user-http-request :rasta :post 202 "metric/dataset"
                                         {:definition {:expression [:metric {:lib/uuid "a"} (:id metric)]}})
                   (get-in [:data :rows]))))))))

(deftest dataset-endpoint-rejects-non-metric-card-test
  (testing "POST /api/metric/dataset returns 404 for non-metric cards"
    (mt/with-temp [:model/Card card {:name          "Regular Question"
                                     :type          :question
                                     :dataset_query (mt/mbql-query venues)}]
      (is (= "Not found."
             (mt/user-http-request :rasta :post 404 "metric/dataset"
                                   {:definition {:expression [:metric {:lib/uuid "a"} (:id card)]}}))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     POST /api/metric/breakout-values                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest breakout-values-endpoint-test
  (testing "POST /api/metric/breakout-values returns distinct breakout values"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      ;; Fetch metric to trigger dimension sync
      (let [hydrated   (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))
            dim        (first (:dimensions hydrated))
            dim-id     (:id dim)
            response   (mt/user-http-request :rasta :post 200 "metric/breakout-values"
                                             {:definition {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                                           :projections [{:type     :metric
                                                                          :id       (:id metric)
                                                                          :lib/uuid "a"
                                                                          :projection [[:dimension {} dim-id]]}]}})]
        (is (sequential? (:values response)))
        (is (seq (:values response)))
        (is (map? (:col response)))))))

(deftest dataset-endpoint-accepts-filters-and-projections-test
  (testing "POST /api/metric/dataset accepts filters parameter (returns 202 even if filters can't be applied)"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      ;; The endpoint accepts filters even if the metric doesn't have matching dimensions
      ;; This tests the endpoint parameter validation, not full filter functionality
      (let [response (mt/user-http-request :rasta :post 202 "metric/dataset"
                                           {:definition {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                         :filters []}})]
        (is (= "completed" (:status response))))))
  (testing "POST /api/metric/dataset accepts projections parameter (returns 202 even if projections can't be applied)"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
      ;; The endpoint accepts projections even if the metric doesn't have matching dimensions
      (let [response (mt/user-http-request :rasta :post 202 "metric/dataset"
                                           {:definition {:expression [:metric {:lib/uuid "a"} (:id metric)]
                                                         :projections []}})]
        (is (= "completed" (:status response)))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                      QueryExecution tracking                                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- rasta-metric-executions
  "Return `QueryExecution` rows owned by the `:rasta` user, newest first.
   Filtering by executor keeps us from picking up unrelated rows written by
   concurrent tests."
  []
  (t2/select :model/QueryExecution
             :executor_id (mt/user->id :rasta)
             {:order-by [[:started_at :desc]]}))

(deftest dataset-leaf-records-query-execution-test
  (testing "POST /api/metric/dataset (leaf path) writes a QueryExecution row with :context :metric"
    (mt/test-helpers-set-global-values!
      (mt/with-temporary-setting-values [synchronous-batch-updates true]
        (mt/with-temp [:model/Card metric {:name          "QE Leaf Metric"
                                           :type          :metric
                                           :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
          (let [before (count (rasta-metric-executions))]
            (mt/user-http-request :rasta :post 202 "metric/dataset"
                                  {:definition {:expression [:metric {:lib/uuid "a"} (:id metric)]}})
            (let [rows (rasta-metric-executions)]
              (is (= (inc before) (count rows))
                  "exactly one new QueryExecution row for rasta")
              (is (= :metric (:context (first rows)))
                  "the new row is tagged :context :metric"))))))))

(deftest dataset-arithmetic-records-one-qe-per-leaf-test
  (testing "POST /api/metric/dataset (arithmetic) writes one QueryExecution row per leaf"
    (mt/test-helpers-set-global-values!
      (mt/with-temporary-setting-values [synchronous-batch-updates true]
        (mt/with-temp [:model/Card metric-a {:name          "QE Arith A"
                                             :type          :metric
                                             :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                       :model/Card metric-b {:name          "QE Arith B"
                                             :type          :metric
                                             :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
          (let [before (count (rasta-metric-executions))]
            (mt/user-http-request :rasta :post 202 "metric/dataset"
                                  {:definition {:expression [:+ {}
                                                             [:metric {:lib/uuid "a"} (:id metric-a)]
                                                             [:metric {:lib/uuid "b"} (:id metric-b)]]}})
            (let [rows      (rasta-metric-executions)
                  new-rows  (take (- (count rows) before) rows)]
              (is (= 2 (count new-rows))
                  "two new QueryExecution rows, one per arithmetic leaf")
              (is (every? #(= :metric (:context %)) new-rows)
                  "both rows are tagged :context :metric"))))))))

(deftest breakout-values-records-query-execution-test
  (testing "POST /api/metric/breakout-values writes a QueryExecution row with :context :metric"
    (mt/test-helpers-set-global-values!
      (mt/with-temporary-setting-values [synchronous-batch-updates true]
        (mt/with-temp [:model/Card metric {:name          "QE Breakout Metric"
                                           :type          :metric
                                           :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}]
          (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))
          (let [dim-uuid (-> (mt/user-http-request :rasta :get 200 (str "metric/" (:id metric)))
                             :dimensions first :id)
                before   (count (rasta-metric-executions))]
            (mt/user-http-request :rasta :post 200 "metric/breakout-values"
                                  {:definition {:expression  [:metric {:lib/uuid "a"} (:id metric)]
                                                :projections [{:type :metric :id (:id metric) :lib/uuid "a"
                                                               :projection [[:dimension {} dim-uuid]]}]}})
            (let [rows (rasta-metric-executions)]
              (is (= (inc before) (count rows))
                  "exactly one new QueryExecution row")
              (is (= :metric (:context (first rows)))))))))))

(deftest curated-dimensions-are-not-returned-as-stored-test
  (testing "the curated dimension list of a metric, which names columns, is not part of a response: the dimensions
            computed from it are"
    (let [mp (mt/metadata-provider)
          q  (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                 (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Card {metric-id :id} {:type :metric, :dataset_query q}]
        (metrics.tu/store-default-dimensions! metric-id)
        (is (seq (metrics.tu/curated-dimensions metric-id)))
        (testing "GET /api/metric/:id"
          (let [response (mt/user-http-request :rasta :get 200 (str "metric/" metric-id))]
            (is (seq (:dimensions response)))
            (is (=? {:curated_dimensions (symbol "nil #_\"key is not present.\"")} response))))
        (testing "GET /api/card/:id"
          (let [response (mt/user-http-request :rasta :get 200 (str "card/" metric-id))]
            (is (=? {:id metric-id, :curated_dimensions (symbol "nil #_\"key is not present.\"")} response))))))))

(deftest get-metric-writes-nothing-test
  (testing "GET /api/metric/:id computes the status of the dimensions of a metric and writes nothing to it (#89702)"
    (let [mp (mt/metadata-provider)
          q  (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                 (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Card {metric-id :id} {:type :metric, :dataset_query q}]
        (metrics.tu/store-default-dimensions! metric-id)
        ;; A curated dimension whose column is gone, so that the read has a status to report.
        (metrics.tu/orphan-first-dimension! metric-id)
        (t2/update! :model/Card :id metric-id {:updated_at #t "2000-01-01T00:00:00Z"})
        (let [row    #(t2/query-one {:select [:curated_dimensions :dimensions_for_downgrade
                                              :dimension_mappings_for_downgrade :updated_at]
                                     :from   [(t2/table-name :model/Card)]
                                     :where  [:= :id metric-id]})
              before (row)]
          (is (= "status/orphaned"
                 (-> (mt/user-http-request :crowberto :get 200 (str "metric/" metric-id) :include-orphaned true)
                     :dimensions first :status)))
          (is (= before (row))))))))

(deftest remove-metric-dimension-changes-updated-at-test
  (testing "POST /api/metric/:id/dimension/remove changes updated_at of metric"
    (let [mp (mt/metadata-provider)
          q  (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                 (lib/aggregate (lib/count)))]
      (mt/with-temp [:model/Card {metric-id :id} {:type :metric, :dataset_query q}]
        (t2/update! :model/Card :id metric-id {:updated_at #t "2000-01-01T00:00:00Z"})
        (let [before (metrics.tu/metric-with-dimensions metric-id)]
          (mt/user-http-request :crowberto :post 200 (str "metric/" metric-id "/dimension/remove")
                                {:dimension_ids [(:id (first (:dimensions before)))]})
          (let [after (t2/select-one :model/Card :id metric-id)]
            (is (= (dec (count (:dimensions before))) (count (:curated_dimensions after))))
            (is (not= (:updated_at before) (:updated_at after)))))))))

(deftest dataset-endpoint-saved-metric-required-filter-test
  (testing "POST /api/metric/dataset runs a saved metric with no filter on its Table's required field"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card metric {:type          :metric
                                         :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                            (lib/aggregate (lib/count)))}]
        (mt/with-temp-vals-in-db :model/Table (mt/id :orders)
                                 {:required_filter_field_id (mt/id :orders :created_at)
                                  :required_filter_set_at   (t/offset-date-time)}
          (is (=? {:status "completed", :row_count 1}
                  (mt/user-http-request :crowberto :post 202 "metric/dataset"
                                        {:definition {:expression [:metric {:lib/uuid "a"} (:id metric)]}}))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                        Measures and required filters                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- do-with-orders-required-filter!
  "Runs `thunk` while `orders` has a required filter on `created_at`, set a minute ago."
  [thunk]
  (mt/with-temp-vals-in-db :model/Table (mt/id :orders) {:required_filter_field_id (mt/id :orders :created_at)
                                                         :required_filter_set_at   (t/minus (t/offset-date-time)
                                                                                            (t/minutes 1))}
    (thunk)))

(defn- count-orders-query []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/aggregate (lib/count)))))

(defn- a-day-ago []
  (t/minus (t/offset-date-time) (t/days 1)))

(defn- created-at-dimension-id [measure-id]
  (let [{:keys [dimensions dimension_mappings]} (mt/user-http-request :crowberto :get 200 (str "measure/" measure-id))
        own (into #{}
                  (keep (fn [{:keys [dimension_id target]}]
                          (when (and (= (mt/id :orders :created_at) (last target))
                                     (not (:source-field (second target))))
                            dimension_id)))
                  dimension_mappings)]
    (some #(own (:id %)) dimensions)))

(defn- measure-leaf [uuid measure-id]
  [:measure {:lib/uuid uuid} measure-id])

(defn- created-at-filter [uuid measure-id]
  {:lib/uuid uuid
   :filter   [:> {} [:dimension {} (created-at-dimension-id measure-id)] "2010-01-01"]})

(defn- post-definition [endpoint definition]
  (mt/user-http-request-full-response :crowberto :post (str "metric/" endpoint) {:definition definition}))

(def ^:private completed-count
  {:status 202, :body {:status "completed", :row_count 1}})

(def ^:private missing-filter-rejection
  {:status 400, :body {:status "failed", :error "Queries on Orders need a filter on Created At."}})

(defn- breakout-definition [measure-id]
  {:expression  (measure-leaf "a" measure-id)
   :projections [{:type     :measure
                  :id       measure-id
                  :lib/uuid "a"
                  :projection [[:dimension {} (created-at-dimension-id measure-id)]]}]})

(deftest required-filter-measure-test
  (mt/with-temp [:model/Measure {old :id} {:name "old", :definition (count-orders-query), :created_at (a-day-ago)}
                 :model/Measure {new :id} {:name "new", :definition (count-orders-query)}]
    (do-with-orders-required-filter!
     (fn []
       (testing "a Measure created before the rule runs with no filter"
         (is (=? completed-count
                 (post-definition "dataset" {:expression (measure-leaf "a" old)})))
         (is (=? {:status 200, :body {:values seq}}
                 (post-definition "breakout-values" (breakout-definition old)))))
       (testing "a Measure created after the rule needs the filter"
         (is (=? missing-filter-rejection
                 (post-definition "dataset" {:expression (measure-leaf "a" new)})))
         (is (=? {:status 200, :body {:values [], :col {}}}
                 (post-definition "breakout-values" (breakout-definition new))))
         (is (=? completed-count
                 (post-definition "dataset" {:expression (measure-leaf "a" new)
                                             :filters    [(created-at-filter "a" new)]}))))))))

(deftest required-filter-measure-arithmetic-test
  (mt/with-temp [:model/Measure {old :id} {:name "old", :definition (count-orders-query), :created_at (a-day-ago)}
                 :model/Measure {new :id} {:name "new", :definition (count-orders-query)}]
    (do-with-orders-required-filter!
     (fn []
       (testing "Measures created before the rule run with no filter"
         (is (=? completed-count
                 (post-definition "dataset" {:expression [:+ {} (measure-leaf "a" old) (measure-leaf "b" old)]}))))
       (testing "one Measure without the filter it needs rejects the whole expression, in either order"
         (doseq [expression [[:+ {} (measure-leaf "a" old) (measure-leaf "b" new)]
                             [:+ {} (measure-leaf "b" new) (measure-leaf "a" old)]]]
           (is (=? missing-filter-rejection
                   (post-definition "dataset" {:expression expression})))))
       (testing "a filter on the Measure that needs it is enough"
         (is (=? completed-count
                 (post-definition "dataset" {:expression [:+ {} (measure-leaf "a" old) (measure-leaf "b" new)]
                                             :filters    [(created-at-filter "b" new)]}))))))))

(defn- log-of-negative-quantity-query []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
        (lib/aggregate (lib/sum (lib/log (lib/* (lib.metadata/field mp (mt/id :orders :quantity)) -1)))))))

(deftest failed-measure-arithmetic-test
  (mt/with-temp [:model/Measure {healthy :id} {:name "healthy", :definition (count-orders-query)}
                 :model/Measure {failing :id} {:name "failing", :definition (log-of-negative-quantity-query)}]
    (let [status+error (fn [expression]
                         (let [{:keys [status body]} (post-definition "dataset" {:expression expression})]
                           {:http-status status, :status (:status body), :error (:error body)}))
          alone        (status+error (measure-leaf "b" failing))]
      (testing "the database rejects the failing Measure"
        (is (=? {:http-status 400, :status "failed", :error #"(?s).*LOG10.*"} alone)))
      (testing "an expression with the failing Measure, in either order, fails as the Measure does alone"
        (doseq [expression [[:+ {} (measure-leaf "a" healthy) (measure-leaf "b" failing)]
                            [:+ {} (measure-leaf "b" failing) (measure-leaf "a" healthy)]]]
          (is (= alone (status+error expression))))))))

(deftest required-filter-measure-referring-to-older-measure-test
  (mt/with-temp [:model/Measure {old :id} {:name "old", :definition (count-orders-query), :created_at (a-day-ago)}]
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Measure {new :id} {:name       "new"
                                               :definition (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                               (lib/aggregate (lib.metadata/measure mp old)))}]
        (do-with-orders-required-filter!
         (fn []
           (testing "a new Measure that refers to an older one gets no exemption from it"
             (is (=? missing-filter-rejection
                     (post-definition "dataset" {:expression (measure-leaf "a" new)}))))))))))
