(ns metabase.metrics.api-dimension-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.performance :refer [dropv]]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db :web-server :test-users))

;;; ------------------------------------------------ Helper Functions ------------------------------------------------

(defn- metric-query []
  (let [mp (mt/metadata-provider)
        table-metadata (lib.metadata/table mp (mt/id :venues))]
    (-> (lib/query mp table-metadata)
        (lib/aggregate (lib/count)))))

(defn- orders-metric-query []
  (let [mp (mt/metadata-provider)
        table-metadata (lib.metadata/table mp (mt/id :orders))]
    (-> (lib/query mp table-metadata)
        (lib/aggregate (lib/count)))))

(defn- people-metric-query []
  (let [mp (mt/metadata-provider)
        table-metadata (lib.metadata/table mp (mt/id :people))]
    (-> (lib/query mp table-metadata)
        (lib/aggregate (lib/count)))))

(defn- get-dimension-id [metric dimension-name]
  (let [dim (first (filter #(= (:name %) dimension-name) (:dimensions metric)))]
    (:id dim)))

(defn- metric-with-dimensions
  "The metric Card with `metric-id` and its computed dimensions."
  [metric-id]
  (first (metrics/hydrate-metric-dimensions [(t2/select-one :model/Card :id metric-id)])))

(def ^:private fake-dimension-id
  "550e8400-e29b-41d4-a716-446655440000")

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                 GET /api/metric/:id/dimension/:key/values                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dimension-values-endpoint-test
  (testing "GET /api/metric/:id/dimension/:key/values returns field values"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [hydrated-metric (metric-with-dimensions (:id metric))
            dim-id          (get-dimension-id hydrated-metric "PRICE")]
        (is (some? dim-id) "PRICE dimension should exist")
        (let [response (mt/user-http-request :rasta :get 200
                                             (str "metric/" (:id metric) "/dimension/" dim-id "/values"))]
          (is (= (mt/id :venues :price) (:field_id response)))
          (is (= [[1] [2] [3] [4]] (:values response)))
          (is (false? (:has_more_values response))))))))

(deftest dimension-values-missing-metric-test
  (testing "GET /api/metric/:id/dimension/:key/values returns 404 for non-existent metric"
    (is (= "Not found."
           (mt/user-http-request :rasta :get 404
                                 (str "metric/" Integer/MAX_VALUE "/dimension/" fake-dimension-id "/values"))))))

(deftest dimension-values-missing-dimension-test
  (testing "GET /api/metric/:id/dimension/:key/values returns 400 for non-existent dimension"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [response (mt/user-http-request :rasta :get 400
                                           (str "metric/" (:id metric) "/dimension/" fake-dimension-id "/values"))]
        (is (re-find #"Dimension not found" response))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                              GET /api/metric/:id/dimension/:key/search/:query                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dimension-search-endpoint-test
  (testing "GET /api/metric/:id/dimension/:key/search searches field values"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [hydrated-metric (metric-with-dimensions (:id metric))
            dim-id          (get-dimension-id hydrated-metric "NAME")]
        (is (some? dim-id) "NAME dimension should exist")
        (let [response (mt/user-http-request :rasta :get 200
                                             (str "metric/" (:id metric) "/dimension/" dim-id "/search")
                                             :query "Red Med")]
          (is (= [["Red Medicine"]] response)))))))

(deftest dimension-search-missing-metric-test
  (testing "GET /api/metric/:id/dimension/:key/search returns 404 for non-existent metric"
    (is (= "Not found."
           (mt/user-http-request :rasta :get 404
                                 (str "metric/" Integer/MAX_VALUE "/dimension/" fake-dimension-id "/search")
                                 :query "test")))))

(deftest dimension-search-missing-dimension-test
  (testing "GET /api/metric/:id/dimension/:key/search returns 400 for non-existent dimension"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [response (mt/user-http-request :rasta :get 400
                                           (str "metric/" (:id metric) "/dimension/" fake-dimension-id "/search")
                                           :query "test")]
        (is (re-find #"Dimension not found" response))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                               GET /api/metric/:id/dimension/:key/remapping                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dimension-remapping-endpoint-test
  (testing "GET /api/metric/:id/dimension/:key/remapping returns value"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [hydrated-metric (metric-with-dimensions (:id metric))
            dim-id          (get-dimension-id hydrated-metric "PRICE")]
        (is (some? dim-id) "PRICE dimension should exist")
        (let [response (mt/user-http-request :rasta :get 200
                                             (str "metric/" (:id metric) "/dimension/" dim-id "/remapping")
                                             :value "1")]
          (is (= [1] response)))))))

(deftest dimension-remapping-missing-metric-test
  (testing "GET /api/metric/:id/dimension/:key/remapping returns 404 for non-existent metric"
    (is (= "Not found."
           (mt/user-http-request :rasta :get 404
                                 (str "metric/" Integer/MAX_VALUE "/dimension/" fake-dimension-id "/remapping")
                                 :value "1")))))

(deftest dimension-remapping-missing-dimension-test
  (testing "GET /api/metric/:id/dimension/:key/remapping returns 400 for non-existent dimension"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [response (mt/user-http-request :rasta :get 400
                                           (str "metric/" (:id metric) "/dimension/" fake-dimension-id "/remapping")
                                           :value "1")]
        (is (re-find #"Dimension not found" response))))))

(deftest dimension-remapping-requires-value-param-test
  (testing "GET /api/metric/:id/dimension/:key/remapping requires value parameter"
    (mt/with-temp [:model/Card metric {:name          "Test Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
      (let [hydrated-metric (metric-with-dimensions (:id metric))
            dim-id          (get-dimension-id hydrated-metric "PRICE")]
        (is (some? dim-id) "PRICE dimension should exist")
        (is (some? (mt/user-http-request :rasta :get 400
                                         (str "metric/" (:id metric) "/dimension/" dim-id "/remapping"))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           Permission Tests                                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest dimension-values-permission-test
  (testing "GET /api/metric/:id/dimension/:key/values respects collection permissions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       metric {:name          "Protected Metric"
                                               :type          :metric
                                               :collection_id (:id collection)
                                               :database_id   (mt/id)
                                               :table_id      (mt/id :venues)
                                               :dataset_query (metric-query)}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403
                                     (str "metric/" (:id metric) "/dimension/" fake-dimension-id "/values"))))))))

(deftest dimension-search-permission-test
  (testing "GET /api/metric/:id/dimension/:key/search respects collection permissions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       metric {:name          "Protected Metric"
                                               :type          :metric
                                               :collection_id (:id collection)
                                               :database_id   (mt/id)
                                               :table_id      (mt/id :venues)
                                               :dataset_query (metric-query)}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403
                                     (str "metric/" (:id metric) "/dimension/" fake-dimension-id "/search")
                                     :query "test")))))))

(deftest dimension-remapping-permission-test
  (testing "GET /api/metric/:id/dimension/:key/remapping respects collection permissions"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       metric {:name          "Protected Metric"
                                               :type          :metric
                                               :collection_id (:id collection)
                                               :database_id   (mt/id)
                                               :table_id      (mt/id :venues)
                                               :dataset_query (metric-query)}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :get 403
                                     (str "metric/" (:id metric) "/dimension/" fake-dimension-id "/remapping")
                                     :value "1")))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Dimension CRUD Endpoints                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmacro ^:private with-seeded-metric [[binding] & body]
  `(mt/with-temp [:model/Card metric# {:name          "CRUD Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
     (let [~binding metric#]
       ~@body)))

(deftest list-dimensions-test
  (testing "GET /api/metric/:id/dimension lists the curated (self-table) dimensions"
    (with-seeded-metric [metric]
      (let [resp (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension"))]
        (is (seq (:added resp)) "should list seeded self-table dimensions")
        (is (= [] (:addable resp)) "addable is empty unless requested")
        (is (contains? (set (map :display_name (:added resp))) "Price"))))))

(deftest list-dimensions-with-addable-test
  (testing "GET /api/metric/:id/dimension?with-addable=true returns joinable columns to add"
    (with-seeded-metric [metric]
      (let [resp (mt/user-http-request :crowberto :get 200
                                       (str "metric/" (:id metric) "/dimension") :with-addable true)]
        (is (seq (:addable resp)) "FK-joinable (categories) columns should be addable")
        (is (every? #(and (contains? % :group) (seq (:dimensions %))) (:addable resp))
            "each addable entry is a {group, dimensions} group")))))

(deftest list-dimensions-search-test
  (testing "GET /api/metric/:id/dimension?query=… filters added dimensions by name"
    (with-seeded-metric [metric]
      (let [names (->> (mt/user-http-request :crowberto :get 200
                                             (str "metric/" (:id metric) "/dimension") :query "Price")
                       :added (map :display_name) set)]
        (is (contains? names "Price"))
        (is (not (contains? names "Latitude")))))))

(deftest list-dimensions-excludes-orphaned-dimensions-test
  (testing "GET /api/metric/:id/dimension refreshes status of stored dimensions and optionally includes orphaned ones"
    (with-seeded-metric [metric]
      (let [{:keys [dimensions dimension_mappings]} (metric-with-dimensions (:id metric))
            orphan-id (:id (first dimensions))
            mappings  (mapv #(if (= orphan-id (:dimension-id %))
                               (assoc-in % [:target 2] (mt/id :users :name))
                               %)
                            dimension_mappings)]
        (t2/update! :model/Card :id (:id metric) {:dimensions dimensions :dimension_mappings mappings})
        (let [response (mt/user-http-request :crowberto :get 200
                                             (str "metric/" (:id metric) "/dimension"))]
          (is (not (some #(= orphan-id (:id %)) (:added response)))))
        (let [response (mt/user-http-request :crowberto :get 200
                                             (str "metric/" (:id metric) "/dimension")
                                             :include-orphaned true)
              orphan   (some #(when (= orphan-id (:id %)) %) (:added response))]
          (is (= "status/orphaned" (:status orphan))))))))

(deftest remove-dimensions-test
  (testing "POST /api/metric/:id/dimension/remove removes dimensions by id and persists"
    (with-seeded-metric [metric]
      (let [price-id (get-dimension-id (metric-with-dimensions (:id metric)) "PRICE")
            resp     (mt/user-http-request :crowberto :post 200
                                           (str "metric/" (:id metric) "/dimension/remove")
                                           {:dimension_ids [price-id]})]
        (is (not (contains? (set (map :id resp)) price-id))
            "removed dimension is gone from the response")
        (is (not (contains? (set (map :id (:dimensions (metric-with-dimensions (:id metric))))) price-id))
            "removal is persisted")))))

(deftest remove-default-dimension-test
  (testing "removing the default dimension leaves the metric without a default"
    (with-seeded-metric [metric]
      (let [dimension-id (:id (first (:dimensions (metric-with-dimensions (:id metric)))))]
        (mt/user-http-request :crowberto :post 200
                              (str "metric/" (:id metric) "/dimension/set-default")
                              {:dimension_id dimension-id})
        (let [resp (mt/user-http-request :crowberto :post 200
                                         (str "metric/" (:id metric) "/dimension/remove")
                                         {:dimension_ids [dimension-id]})]
          (is (seq resp))
          (is (empty? (filter :default resp))))))))

(deftest remove-all-dimensions-test
  (testing "removing all dimensions leaves the metric without a default"
    (with-seeded-metric [metric]
      (let [dimension-ids (mapv :id (:dimensions (metric-with-dimensions (:id metric))))
            resp          (mt/user-http-request :crowberto :post 200
                                                (str "metric/" (:id metric) "/dimension/remove")
                                                {:dimension_ids dimension-ids})]
        (is (empty? resp))
        (is (empty? (:dimensions (metric-with-dimensions (:id metric)))))))))

(deftest add-dimensions-test
  (testing "POST /api/metric/:id/dimension/add adds a full dimension object and preserves the default"
    (with-seeded-metric [metric]
      (let [default-id (:id (first (:dimensions (metric-with-dimensions (:id metric)))))
            addable    (-> (mt/user-http-request :crowberto :get 200
                                                 (str "metric/" (:id metric) "/dimension") :with-addable true)
                           :addable first :dimensions first)]
        (is (some? addable) "there should be an addable joinable dimension")
        (mt/user-http-request :crowberto :post 200
                              (str "metric/" (:id metric) "/dimension/set-default")
                              {:dimension_id default-id})
        (let [resp      (mt/user-http-request :crowberto :post 200
                                              (str "metric/" (:id metric) "/dimension/add")
                                              {:dimensions [addable]})
              field-ids (->> resp (mapcat :sources) (map :field-id) set)]
          (is (contains? (set (map :id resp)) (:id addable))
              "added dimension keeps the posted UUID")
          (is (contains? field-ids (-> addable :sources first :field-id))
              "added dimension targets the chosen column")
          (is (contains? (set (map :id (:dimensions (metric-with-dimensions (:id metric))))) (:id addable))
              "the addition is persisted")
          (is (= [default-id] (mapv :id (filter :default resp)))
              "the existing default is preserved"))))))

(defn- do-with-removed-model-expression-dimension!
  "Create a metric on a model with the custom column \"Is Cheap\", remove that column's dimension so it becomes
   addable, and call `f` with the metric's id and the addable entry from GET."
  [f]
  (let [mp    (mt/metadata-provider)
        price (lib.metadata/field mp (mt/id :venues :price))
        query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                  (lib/expression "Is Cheap" (lib/case [[(lib/< price 2) true]] false)))]
    (mt/with-temp [:model/Card model  {:name          "Venues Model"
                                       :type          :model
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query query}
                   :model/Card metric {:name          "Model Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (-> (lib/query mp (lib.metadata/card mp (:id model)))
                                                          (lib/aggregate (lib/count)))}]
      (mt/user-http-request :crowberto :post 200 (str "metric/" (:id metric) "/dimension/remove")
                            {:dimension_ids [(get-dimension-id (metric-with-dimensions (:id metric))
                                                               "Is Cheap")]})
      (let [addable (->> (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension")
                                               :with-addable true)
                         :addable
                         (mapcat :dimensions)
                         (m/find-first #(= "Is Cheap" (:name %))))]
        (is (some? addable))
        (when (some? addable)
          (f (:id metric) addable))))))

(defn- add-dimensions! [metric-id status dimensions]
  (mt/user-http-request :crowberto :post status (str "metric/" metric-id "/dimension/add") {:dimensions dimensions}))

(defn- added-dimensions-named [dimension-name dimensions]
  (filter #(= dimension-name (:name %)) dimensions))

(deftest add-model-expression-dimension-echoed-from-addable-test
  (testing "POST /api/metric/:id/dimension/add accepts an addable model custom column (#85634)"
    (do-with-removed-model-expression-dimension!
     (fn [metric-id addable]
       (is (= ["field" {} "Is Cheap"] (:mapping_target addable))
           "the addable mapping target is the type-less target key")
       (is (=? [{:id (:id addable)
                 :name "Is Cheap"
                 :effective_type "type/Boolean"}]
               (added-dimensions-named "Is Cheap" (add-dimensions! metric-id 200 [addable]))))))))

(deftest add-model-expression-dimension-with-typed-target-test
  (testing "POST /api/metric/:id/dimension/add still accepts a full field ref carrying type options"
    (do-with-removed-model-expression-dimension!
     (fn [metric-id addable]
       (let [typed (assoc addable :mapping_target ["field"
                                                   {:base-type "type/Boolean" :effective-type "type/Boolean"}
                                                   "Is Cheap"])]
         (is (=? [{:id (:id addable)
                   :name "Is Cheap"}]
                 (added-dimensions-named "Is Cheap" (add-dimensions! metric-id 200 [typed])))))))))

(deftest add-dimension-rejects-non-field-target-test
  (testing "POST /api/metric/:id/dimension/add rejects a mapping target that isn't a :field target key"
    (do-with-removed-model-expression-dimension!
     (fn [metric-id addable]
       (add-dimensions! metric-id 400 [(assoc addable :mapping_target ["expression" {} "Is Cheap"])])))))

(deftest add-dimension-validation-test
  (testing "POST /api/metric/:id/dimension/add validates names and descriptions"
    (with-seeded-metric [metric]
      (let [path    (str "metric/" (:id metric) "/dimension/add")
            addable (-> (mt/user-http-request :crowberto :get 200
                                              (str "metric/" (:id metric) "/dimension") :with-addable true)
                        :addable first :dimensions first)]
        (doseq [display-name [nil "" " "]]
          (mt/user-http-request :crowberto :post 400 path
                                {:dimensions [(assoc addable :display_name display-name)]}))
        (mt/user-http-request :crowberto :post 400 path
                              {:dimensions [(assoc addable :description 42)]})))))

(deftest add-dimension-through-one-of-multiple-foreign-key-paths-test
  (testing "adding a dimension reached through duplicate foreign key paths preserves the selected path"
    (let [product-id-field-id (mt/id :orders :product_id)
          user-id-field-id    (mt/id :orders :user_id)
          product-title-id    (mt/id :products :title)]
      (mt/with-temp-vals-in-db :model/Field user-id-field-id
                               {:fk_target_field_id (mt/id :products :id)}
        (mt/with-temp [:model/Card metric {:name          "Duplicate FK Metric"
                                           :type          :metric
                                           :database_id   (mt/id)
                                           :table_id      (mt/id :orders)
                                           :dataset_query (orders-metric-query)}]
          (let [response (mt/user-http-request :crowberto :get 200
                                               (str "metric/" (:id metric) "/dimension")
                                               :with-addable true)
                title-dimensions (->> (:addable response)
                                      (mapcat :dimensions)
                                      (filter #(= product-title-id (-> % :sources first :field-id))))
                source-field     #(get (second (:mapping_target %)) :source-field)
                by-source-field  (m/index-by source-field
                                             title-dimensions)
                selected         (get by-source-field product-id-field-id)]
            (is (= #{product-id-field-id user-id-field-id}
                   (set (keys by-source-field))))
            (is (some? selected))
            (when selected
              (mt/user-http-request :crowberto :post 200
                                    (str "metric/" (:id metric) "/dimension/add")
                                    {:dimensions [selected]})
              (let [stored-mapping (->> (t2/select-one-fn :dimension_mappings
                                                          :model/Card :id (:id metric))
                                        (m/find-first #(= (:id selected) (:dimension-id %))))
                    remaining     (->> (mt/user-http-request :crowberto :get 200
                                                             (str "metric/" (:id metric) "/dimension")
                                                             :with-addable true)
                                       :addable
                                       (mapcat :dimensions)
                                       (filter #(= product-title-id (-> % :sources first :field-id))))]
                (is (= product-id-field-id (get-in stored-mapping [:target 1 :source-field])))
                (is (= [user-id-field-id]
                       (mapv source-field remaining)))))))))))

(deftest update-dimension-display-name-test
  (testing "POST /api/metric/:id/dimension/:id updates display_name"
    (with-seeded-metric [metric]
      (let [price-id (get-dimension-id (metric-with-dimensions (:id metric)) "PRICE")
            resp     (mt/user-http-request :crowberto :post 200
                                           (str "metric/" (:id metric) "/dimension/" price-id)
                                           {:display_name "Cost"})]
        (is (= "Cost" (:display_name resp)))
        (is (= "Cost" (->> (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension"))
                           :added (m/find-first #(= price-id (:id %))) :display_name))
            "the rename is persisted")))))

(deftest update-dimension-stores-skeletons-test
  (testing "POST /api/metric/:id/dimension/:id stores each dimension as its id and the values it overrides"
    (with-seeded-metric [metric]
      (let [price-id (get-dimension-id (metric-with-dimensions (:id metric)) "PRICE")]
        (mt/user-http-request :crowberto :post 200 (str "metric/" (:id metric) "/dimension/" price-id)
                              {:display_name "Cost"})
        (let [{:keys [dimensions dimension_mappings]} (t2/select-one [:model/Card :dimensions :dimension_mappings]
                                                                     :id (:id metric))]
          (is (= {:id price-id :display-name "Cost"}
                 (m/find-first #(= price-id (:id %)) dimensions)))
          (is (every? #(= [:id] (keys %)) (remove #(= price-id (:id %)) dimensions)))
          (is (every? #(= #{:type :dimension-id :target} (set (keys %))) dimension_mappings)))))))

(deftest update-dimension-default-temporal-unit-test
  (testing "POST /api/metric/:id/dimension/:id persists and returns a temporal default"
    (mt/with-temp [:model/Card metric {:name          "Orders CRUD Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (orders-metric-query)}]
      (let [created-at-id (get-dimension-id (metric-with-dimensions (:id metric)) "CREATED_AT")
            path          (str "metric/" (:id metric) "/dimension/" created-at-id)
            topics        (atom [])
            resp          (with-redefs [events/publish-event! (fn [topic _event]
                                                                (swap! topics conj topic))]
                            (mt/user-http-request :crowberto :post 200 path
                                                  {:default_temporal_unit "week"}))
            stored        (->> (metric-with-dimensions (:id metric))
                               :dimensions
                               (m/find-first #(= created-at-id (:id %))))
            fetched       (->> (mt/user-http-request :crowberto :get 200
                                                     (str "metric/" (:id metric) "/dimension"))
                               :added
                               (m/find-first #(= created-at-id (:id %))))]
        (is (= "week" (:default_temporal_unit resp)))
        (is (= :week (:default-temporal-unit stored)))
        (is (= "week" (:default_temporal_unit fetched)))
        (is (some #{:event/card-update} @topics)
            (str "a presentation-only dimension edit still announces a Card update, so remote sync marks the "
                 "metric dirty; re-running the dependency graph is the accepted cost"))))))

(deftest update-dimension-default-temporal-unit-validation-test
  (testing "default_temporal_unit must be visible and compatible with the dimension type"
    (with-seeded-metric [metric]
      (let [price-id (get-dimension-id (metric-with-dimensions (:id metric)) "PRICE")
            path     (str "metric/" (:id metric) "/dimension/" price-id)]
        (mt/user-http-request :crowberto :post 400 path {:default_temporal_unit "week"})))
    (mt/with-temp [:model/Card metric {:name          "Orders CRUD Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (orders-metric-query)}]
      (let [created-at-id (get-dimension-id (metric-with-dimensions (:id metric)) "CREATED_AT")
            path          (str "metric/" (:id metric) "/dimension/" created-at-id)]
        (doseq [unit ["default" "millisecond" "not-a-unit"]]
          (mt/user-http-request :crowberto :post 400 path {:default_temporal_unit unit}))
        (mt/user-http-request :crowberto :post 400 path {:default_temporal_unit nil})))
    (mt/with-temp [:model/Card metric {:name          "People CRUD Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :people)
                                       :dataset_query (people-metric-query)}]
      (let [birth-date-id (get-dimension-id (metric-with-dimensions (:id metric)) "BIRTH_DATE")
            path          (str "metric/" (:id metric) "/dimension/" birth-date-id)]
        (doseq [unit ["hour" "year-of-era"]]
          (mt/user-http-request :crowberto :post 400 path {:default_temporal_unit unit}))))))

(deftest update-dimension-validation-test
  (testing "POST /api/metric/:id/dimension/:id validates names and descriptions"
    (with-seeded-metric [metric]
      (let [price-id (get-dimension-id (metric-with-dimensions (:id metric)) "PRICE")
            path     (str "metric/" (:id metric) "/dimension/" price-id)]
        (doseq [display-name [nil "" " "]]
          (mt/user-http-request :crowberto :post 400 path {:display_name display-name}))
        (mt/user-http-request :crowberto :post 400 path {:description 42})
        (is (= "A price"
               (:description (mt/user-http-request :crowberto :post 200 path {:description "A price"}))))
        (is (nil? (:description (mt/user-http-request :crowberto :post 200 path {:description nil}))))))))

(deftest update-dimension-source-type-mismatch-test
  (testing "POST /api/metric/:id/dimension/:id rejects a source column of a different type"
    (with-seeded-metric [metric]
      (let [name-id (get-dimension-id (metric-with-dimensions (:id metric)) "NAME")
            resp    (mt/user-http-request :crowberto :post 400
                                          (str "metric/" (:id metric) "/dimension/" name-id)
                                          {:source {:type "field" :field-id (mt/id :venues :price)}})]
        (is (re-find #"different type" resp))))))

(deftest dimension-crud-permission-test
  (testing "dimension CRUD endpoints require write permission"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       metric {:name          "Protected Metric"
                                               :type          :metric
                                               :collection_id (:id collection)
                                               :database_id   (mt/id)
                                               :table_id      (mt/id :venues)
                                               :dataset_query (metric-query)}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403
                                     (str "metric/" (:id metric) "/dimension/remove")
                                     {:dimension_ids [fake-dimension-id]})))))))

(deftest no-default-dimension-picked-on-seed-test
  (testing "a freshly seeded metric has a curated dimension list and no default dimension"
    (with-seeded-metric [metric]
      (let [added (:added (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension")))]
        (is (seq added))
        (is (empty? (filter :default added)))))))

(deftest set-default-dimension-test
  (testing "POST /api/metric/:id/dimension/set-default keeps exactly one dimension as the default"
    (with-seeded-metric [metric]
      (let [added    (:added (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension")))
            a        (:id (first added))
            b        (:id (second added))
            defaults (fn [resp] (into #{} (comp (filter :default) (map :id)) resp))]
        (let [{:keys [dimensions dimension_mappings]} (metric-with-dimensions (:id metric))]
          (t2/update! :model/Card :id (:id metric)
                      {:dimensions         (mapv #(assoc % :default true) dimensions)
                       :dimension_mappings dimension_mappings}))
        (is (= #{a} (defaults (mt/user-http-request :crowberto :post 200
                                                    (str "metric/" (:id metric) "/dimension/set-default")
                                                    {:dimension_id a})))
            "setting A repairs multiple persisted defaults")
        (is (= #{b} (defaults (mt/user-http-request :crowberto :post 200
                                                    (str "metric/" (:id metric) "/dimension/set-default")
                                                    {:dimension_id b})))
            "setting B clears A — still exactly one default")
        (is (= #{b} (defaults (:added (mt/user-http-request :crowberto :get 200
                                                            (str "metric/" (:id metric) "/dimension")))))
            "the default is persisted")))))

(deftest unset-default-dimension-test
  (testing "set-default with a null dimension_id clears the default"
    (with-seeded-metric [metric]
      (let [added        (:added (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension")))
            dimension-id (:id (first added))
            path         (str "metric/" (:id metric) "/dimension/set-default")]
        (is (= [dimension-id]
               (mapv :id (filter :default (mt/user-http-request :crowberto :post 200 path
                                                                {:dimension_id dimension-id})))))
        (let [resp (mt/user-http-request :crowberto :post 200 path {:dimension_id nil})]
          (is (= (mapv :id added) (mapv :id resp))
              "the dimensions themselves are untouched")
          (is (empty? (filter :default resp))))
        (is (empty? (filter :default (:added (mt/user-http-request :crowberto :get 200
                                                                   (str "metric/" (:id metric) "/dimension")))))
            "clearing the default is persisted")))))

(deftest set-default-dimension-not-found-test
  (testing "set-default returns 404 for an unknown dimension"
    (with-seeded-metric [metric]
      (is (mt/user-http-request :crowberto :post 404
                                (str "metric/" (:id metric) "/dimension/set-default")
                                {:dimension_id fake-dimension-id})))))

(deftest reorder-dimensions-test
  (testing "POST /api/metric/:id/dimension/reorder persists the given order"
    (with-seeded-metric [metric]
      (let [ids       (->> (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension"))
                           :added (mapv :id))
            new-order (vec (reverse ids))
            resp      (mt/user-http-request :crowberto :post 200
                                            (str "metric/" (:id metric) "/dimension/reorder")
                                            {:dimension_ids new-order})]
        (is (= new-order (mapv :id resp))
            "response reflects the new order")
        (is (= new-order
               (->> (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension"))
                    :added (mapv :id)))
            "the order is persisted")))))

(deftest reorder-dimensions-partial-list-test
  (testing "dimensions missing from the posted order keep their relative order after the listed ones"
    (with-seeded-metric [metric]
      (let [ids            (->> (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension"))
                                :added (mapv :id))
            [listed unlisted] [(vec (reverse (take 2 ids))) (dropv 2 ids)]
            resp           (mt/user-http-request :crowberto :post 200
                                                 (str "metric/" (:id metric) "/dimension/reorder")
                                                 {:dimension_ids listed})]
        (is (= (into listed unlisted) (mapv :id resp)))))))

(deftest reorder-dimensions-permission-test
  (testing "POST /api/metric/:id/dimension/reorder requires write permission"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       metric {:name          "Protected Metric"
                                               :type          :metric
                                               :collection_id (:id collection)
                                               :database_id   (mt/id)
                                               :table_id      (mt/id :venues)
                                               :dataset_query (metric-query)}]
        (is (= "You don't have permissions to do that."
               (mt/user-http-request :rasta :post 403
                                     (str "metric/" (:id metric) "/dimension/reorder")
                                     {:dimension_ids [fake-dimension-id]})))))))

(deftest update-dimension-preserves-other-mappings-test
  (testing "updating one dimension leaves every dimension mapping intact"
    (with-seeded-metric [metric]
      (let [before   (:dimension_mappings (metric-with-dimensions (:id metric)))
            price-id (get-dimension-id (metric-with-dimensions (:id metric)) "PRICE")]
        (mt/user-http-request :crowberto :post 200
                              (str "metric/" (:id metric) "/dimension/" price-id)
                              {:display_name "Cost"})
        (let [after (:dimension_mappings (metric-with-dimensions (:id metric)))]
          (is (= (count before) (count after)) "no mappings dropped")
          (is (every? some? after) "no nil mappings")
          (is (= (set (map :dimension-id before)) (set (map :dimension-id after)))
              "every dimension is still mapped"))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                     Curated dimensions: metrics without stored dimensions                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- metric-without-stored-dimensions!
  "Insert a metric on ORDERS, which has no stored `:dimensions`, and call `f` with its id."
  [f]
  (let [mp       (mt/metadata-provider)
        orders-q (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                     (lib/aggregate (lib/count)))]
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query orders-q}]
      (f (:id metric)))))

(deftest metric-dashboard-filter-on-implicitly-joined-column-works-test
  (testing (str "UXW-4808: dashboard filter bound to implicitly-joined column of metric with no stored `:dimensions` "
                "resolves and filters query: parameter mapping (field ref via :source-field) executes correctly.")
    (metric-without-stored-dimensions!
     (fn [metric-id]
       (let [cat-field (mt/id :products :category)
             fk-field  (mt/id :orders :product_id)
             target    [:dimension [:field cat-field {:source-field fk-field}]]]
         (mt/with-temp [:model/Dashboard dash {:name       "Dash"
                                               :parameters [{:id "cat" :name "Category"
                                                             :slug "category" :type "string/="}]}
                        :model/DashboardCard dc {:dashboard_id (:id dash)
                                                 :card_id      metric-id
                                                 :parameter_mappings
                                                 [{:parameter_id "cat"
                                                   :card_id      metric-id
                                                   :target       target}]}]
           (let [run      (fn [params]
                            (mt/user-http-request
                             :crowberto :post 202
                             (format "dashboard/%d/dashcard/%d/card/%d/query"
                                     (:id dash) (:id dc) metric-id)
                             {:parameters params}))
                 total    (-> (run []) :data :rows ffirst)
                 filtered (-> (run [{:id     "cat"
                                     :target target
                                     :value  ["Gadget"]}])
                              :data :rows ffirst)]
             (testing "join-column filter applies to metric's dashcard query"
               (is (pos-int? total)
                   "unfiltered metric returns a positive count")
               (is (pos-int? filtered)
                   "the filtered query executes and returns a count")
               (is (< filtered total)
                   "filtering by a single joined product category returns fewer rows than unfiltered")))))))))
