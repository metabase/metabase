(ns metabase.metrics.api-dimension-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.events.core :as events]
   [metabase.lib-metric.core :as lib-metric]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.queries.card-schema :as card-schema]
   [metabase.queries.models.card :as card]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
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
      (let [hydrated-metric (metrics.tu/metric-with-dimensions (:id metric))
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
      (let [hydrated-metric (metrics.tu/metric-with-dimensions (:id metric))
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
      (let [hydrated-metric (metrics.tu/metric-with-dimensions (:id metric))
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
      (let [hydrated-metric (metrics.tu/metric-with-dimensions (:id metric))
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

(defmacro ^:private with-blank-list-metric
  "Binds a metric on VENUES that stores no dimensions, as a metric no user has edited the dimensions of: the endpoints
  work on its default ones, and the first edit stores the whole list."
  [[metric-binding] & body]
  `(mt/with-temp [:model/Card metric# {:name          "CRUD Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :venues)
                                       :dataset_query (metric-query)}]
     (let [~metric-binding metric#]
       ~@body)))

(deftest list-dimensions-test
  (testing "GET /api/metric/:id/dimension lists the default (self-table) dimensions of a metric that stores none"
    (with-blank-list-metric [metric]
      (let [resp (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension"))]
        (is (seq (:added resp)) "should list the default self-table dimensions")
        (is (= [] (:addable resp)) "addable is empty unless requested")
        (is (contains? (set (map :display_name (:added resp))) "Price"))))))

(deftest list-dimensions-with-addable-test
  (testing "GET /api/metric/:id/dimension?with-addable=true returns joinable columns to add"
    (with-blank-list-metric [metric]
      (let [resp (mt/user-http-request :crowberto :get 200
                                       (str "metric/" (:id metric) "/dimension") :with-addable true)]
        (is (seq (:addable resp)) "FK-joinable (categories) columns should be addable")
        (is (every? #(and (contains? % :group) (seq (:dimensions %))) (:addable resp))
            "each addable entry is a {group, dimensions} group")))))

(deftest list-dimensions-search-test
  (testing "GET /api/metric/:id/dimension?query=… filters added dimensions by name"
    (with-blank-list-metric [metric]
      (let [names (->> (mt/user-http-request :crowberto :get 200
                                             (str "metric/" (:id metric) "/dimension") :query "Price")
                       :added (map :display_name) set)]
        (is (contains? names "Price"))
        (is (not (contains? names "Latitude")))))))

(deftest list-dimensions-excludes-orphaned-dimensions-test
  (testing "GET /api/metric/:id/dimension optionally includes orphaned dimensions"
    (with-blank-list-metric [metric]
      (metrics.tu/store-default-dimensions! (:id metric))
      (let [orphan-id (metrics.tu/orphan-first-dimension! (:id metric))
            others    (rest (metrics.tu/curated-dimensions (:id metric)))]
        (let [response (mt/user-http-request :crowberto :get 200
                                             (str "metric/" (:id metric) "/dimension"))]
          (is (= (mapv :id others) (mapv :id (:added response))))
          (is (not (some #(= orphan-id (:id %)) (:added response)))))
        (let [response (mt/user-http-request :crowberto :get 200
                                             (str "metric/" (:id metric) "/dimension")
                                             :include-orphaned true)
              orphan'  (some #(when (= orphan-id (:id %)) %) (:added response))]
          (is (= "status/orphaned" (:status orphan'))))))))

(deftest remove-dimensions-test
  (testing "POST /api/metric/:id/dimension/remove removes dimensions by id and persists"
    (with-blank-list-metric [metric]
      (let [price-id (get-dimension-id (metrics.tu/metric-with-dimensions (:id metric)) "PRICE")
            resp     (mt/user-http-request :crowberto :post 200
                                           (str "metric/" (:id metric) "/dimension/remove")
                                           {:dimension_ids [price-id]})]
        (is (not (contains? (set (map :id resp)) price-id))
            "removed dimension is gone from the response")
        (is (not (contains? (set (map :id (:dimensions (metrics.tu/metric-with-dimensions (:id metric))))) price-id))
            "removal is persisted")))))

(deftest remove-default-dimension-test
  (testing "removing the default dimension leaves the metric without a default"
    (with-blank-list-metric [metric]
      (let [dimension-id (:id (first (:dimensions (metrics.tu/metric-with-dimensions (:id metric)))))]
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
    (with-blank-list-metric [metric]
      (let [dimension-ids (mapv :id (:dimensions (metrics.tu/metric-with-dimensions (:id metric))))
            resp          (mt/user-http-request :crowberto :post 200
                                                (str "metric/" (:id metric) "/dimension/remove")
                                                {:dimension_ids dimension-ids})]
        (is (empty? resp))
        (is (empty? (:dimensions (metrics.tu/metric-with-dimensions (:id metric)))))))))

(deftest add-dimensions-test
  (testing "POST /api/metric/:id/dimension/add adds a full dimension object and preserves the default"
    (with-blank-list-metric [metric]
      (let [default-id (:id (first (:dimensions (metrics.tu/metric-with-dimensions (:id metric)))))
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
          (is (contains? (set (map :id (:dimensions (metrics.tu/metric-with-dimensions (:id metric))))) (:id addable))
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
                            {:dimension_ids [(get-dimension-id (metrics.tu/metric-with-dimensions (:id metric))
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
    (with-blank-list-metric [metric]
      (let [path    (str "metric/" (:id metric) "/dimension/add")
            addable (-> (mt/user-http-request :crowberto :get 200
                                              (str "metric/" (:id metric) "/dimension") :with-addable true)
                        :addable first :dimensions first)]
        (doseq [display-name [nil "" " "]]
          (mt/user-http-request :crowberto :post 400 path
                                {:dimensions [(assoc addable :display_name display-name)]}))
        (mt/user-http-request :crowberto :post 400 path
                              {:dimensions [(assoc addable :description 42)]})
        (testing "and that the id is a UUID, as the endpoints with the id in the path take it"
          (mt/user-http-request :crowberto :post 400 path
                                {:dimensions [(assoc addable :id "not-a-uuid")]})
          (is (not-any? #(= "not-a-uuid" (:id %))
                        (:dimensions (metrics.tu/metric-with-dimensions (:id metric))))))))))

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
              (let [stored        (m/find-first #(= (:id selected) (:id %))
                                                (metrics.tu/curated-dimensions (:id metric)))
                    mapping       (->> (metrics.tu/metric-with-dimensions (:id metric))
                                       :dimension_mappings
                                       (m/find-first #(= (:id selected) (:dimension-id %))))
                    remaining     (->> (mt/user-http-request :crowberto :get 200
                                                             (str "metric/" (:id metric) "/dimension")
                                                             :with-addable true)
                                       :addable
                                       (mapcat :dimensions)
                                       (filter #(= product-title-id (-> % :sources first :field-id))))]
                (is (=? {:column "TITLE", :fk "PRODUCT_ID"} stored)
                    "the stored dimension names the foreign key it was added through")
                (is (= product-id-field-id (get-in mapping [:target 1 :source-field])))
                (is (= [user-id-field-id]
                       (mapv source-field remaining)))))))))))

(deftest update-dimension-display-name-test
  (testing "POST /api/metric/:id/dimension/:id updates display_name"
    (with-blank-list-metric [metric]
      (let [price-id (get-dimension-id (metrics.tu/metric-with-dimensions (:id metric)) "PRICE")
            resp     (mt/user-http-request :crowberto :post 200
                                           (str "metric/" (:id metric) "/dimension/" price-id)
                                           {:display_name "Cost"})]
        (is (= "Cost" (:display_name resp)))
        (is (= "Cost" (->> (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension"))
                           :added (m/find-first #(= price-id (:id %))) :display_name))
            "the rename is persisted")))))

(deftest update-dimension-default-temporal-unit-test
  (testing "POST /api/metric/:id/dimension/:id persists and returns a temporal default"
    (mt/with-temp [:model/Card metric {:name          "Orders CRUD Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (orders-metric-query)}]
      (let [created-at-id (get-dimension-id (metrics.tu/metric-with-dimensions (:id metric)) "CREATED_AT")
            path          (str "metric/" (:id metric) "/dimension/" created-at-id)
            topics        (atom [])
            resp          (with-redefs [events/publish-event! (fn [topic _event]
                                                                (swap! topics conj topic))]
                            (mt/user-http-request :crowberto :post 200 path
                                                  {:default_temporal_unit "week"}))
            stored        (->> (metrics.tu/metric-with-dimensions (:id metric))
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
    (with-blank-list-metric [metric]
      (let [price-id (get-dimension-id (metrics.tu/metric-with-dimensions (:id metric)) "PRICE")
            path     (str "metric/" (:id metric) "/dimension/" price-id)]
        (mt/user-http-request :crowberto :post 400 path {:default_temporal_unit "week"})))
    (mt/with-temp [:model/Card metric {:name          "Orders CRUD Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (orders-metric-query)}]
      (let [created-at-id (get-dimension-id (metrics.tu/metric-with-dimensions (:id metric)) "CREATED_AT")
            path          (str "metric/" (:id metric) "/dimension/" created-at-id)]
        (doseq [unit ["default" "millisecond" "not-a-unit"]]
          (mt/user-http-request :crowberto :post 400 path {:default_temporal_unit unit}))
        (mt/user-http-request :crowberto :post 400 path {:default_temporal_unit nil})))
    (mt/with-temp [:model/Card metric {:name          "People CRUD Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :people)
                                       :dataset_query (people-metric-query)}]
      (let [birth-date-id (get-dimension-id (metrics.tu/metric-with-dimensions (:id metric)) "BIRTH_DATE")
            path          (str "metric/" (:id metric) "/dimension/" birth-date-id)]
        (doseq [unit ["hour" "year-of-era"]]
          (mt/user-http-request :crowberto :post 400 path {:default_temporal_unit unit}))))))

(deftest update-dimension-validation-test
  (testing "POST /api/metric/:id/dimension/:id validates names and descriptions"
    (with-blank-list-metric [metric]
      (let [price-id (get-dimension-id (metrics.tu/metric-with-dimensions (:id metric)) "PRICE")
            path     (str "metric/" (:id metric) "/dimension/" price-id)]
        (doseq [display-name [nil "" " "]]
          (mt/user-http-request :crowberto :post 400 path {:display_name display-name}))
        (mt/user-http-request :crowberto :post 400 path {:description 42})
        (is (= "A price"
               (:description (mt/user-http-request :crowberto :post 200 path {:description "A price"}))))
        (is (nil? (:description (mt/user-http-request :crowberto :post 200 path {:description nil}))))))))

(deftest update-dimension-source-type-mismatch-test
  (testing "POST /api/metric/:id/dimension/:id rejects a source column of a different type"
    (with-blank-list-metric [metric]
      (let [name-id (get-dimension-id (metrics.tu/metric-with-dimensions (:id metric)) "NAME")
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

(deftest no-default-dimension-in-default-list-test
  (testing "a metric that stores no dimensions has a default list with no default dimension"
    (with-blank-list-metric [metric]
      (let [added (:added (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension")))]
        (is (seq added))
        (is (empty? (filter :default added)))))))

(deftest set-default-dimension-test
  (testing "POST /api/metric/:id/dimension/set-default keeps exactly one dimension as the default"
    (with-blank-list-metric [metric]
      (let [added    (:added (mt/user-http-request :crowberto :get 200 (str "metric/" (:id metric) "/dimension")))
            a        (:id (first added))
            b        (:id (second added))
            defaults (fn [resp] (into #{} (comp (filter :default) (map :id)) resp))]
        (t2/update! :model/Card :id (:id metric)
                    (-> (metrics.tu/metric-with-dimensions (:id metric))
                        (select-keys [:dimensions :dimension_mappings])
                        (update :dimensions (fn [dimensions] (mapv #(assoc % :default true) dimensions)))))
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
    (with-blank-list-metric [metric]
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
    (with-blank-list-metric [metric]
      (is (mt/user-http-request :crowberto :post 404
                                (str "metric/" (:id metric) "/dimension/set-default")
                                {:dimension_id fake-dimension-id})))))

(deftest reorder-dimensions-test
  (testing "POST /api/metric/:id/dimension/reorder persists the given order"
    (with-blank-list-metric [metric]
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

(deftest first-edit-stores-the-whole-dimension-list-test
  (testing "a metric stores no dimensions until a user edits them, and the first edit stores the whole list"
    (let [post!    (fn [metric-id path body]
                     (mt/user-http-request :crowberto :post 200 (str "metric/" metric-id "/dimension/" path) body))
          added-id (str (random-uuid))]
      (doseq [[edit {:keys [request! expected check-stored]}]
              {"add"         {:request! (fn [metric-id _ids]
                                          (let [addable (-> (mt/user-http-request
                                                             :crowberto :get 200
                                                             (str "metric/" metric-id "/dimension")
                                                             :with-addable true)
                                                            :addable first :dimensions first)]
                                            (post! metric-id "add" {:dimensions [(assoc addable :id added-id)]})))
                              :expected (fn [ids] (conj ids added-id))}
               "change the source column"
               {:request! (fn [metric-id _ids]
                            (let [price-id (get-dimension-id (metrics.tu/metric-with-dimensions metric-id) "PRICE")]
                              (post! metric-id price-id {:source {:type     "field"
                                                                  :field-id (mt/id :venues :category_id)}})
                              price-id))
                :expected identity
                :check-stored (fn [price-id stored {:keys [dimension_mappings]}]
                                (is (=? {:column "CATEGORY_ID", :name "CATEGORY_ID"}
                                        (m/find-first #(= price-id (:id %)) stored))
                                    "the edited dimension names the new column")
                                (is (= (mt/id :venues :category_id)
                                       (get-in (m/find-first #(= price-id (:dimension-id %)) dimension_mappings)
                                               [:target 2]))
                                    "the mapping of the edited dimension targets the new column"))}
               "reorder"     {:request! (fn [metric-id ids]
                                          (post! metric-id "reorder" {:dimension_ids (vec (reverse ids))}))
                              :expected (fn [ids] (vec (reverse ids)))}
               "rename"      {:request! (fn [metric-id ids] (post! metric-id (first ids) {:display_name "Renamed"}))
                              :expected identity}
               "describe"    {:request! (fn [metric-id ids] (post! metric-id (first ids) {:description "Described"}))
                              :expected identity}
               "set default" {:request! (fn [metric-id ids] (post! metric-id "set-default" {:dimension_id (first ids)}))
                              :expected identity}
               "remove"      {:request! (fn [metric-id ids] (post! metric-id "remove" {:dimension_ids [(first ids)]}))
                              :expected (fn [ids] (vec (rest ids)))}}]
        (testing edit
          (with-blank-list-metric [metric]
            (let [ids (mapv :id (:dimensions (metrics.tu/metric-with-dimensions (:id metric))))]
              (is (>= (count ids) 2))
              (is (= {:curated_dimensions nil, :dimensions nil, :dimension_mappings nil}
                     (metrics.tu/stored-dimension-list (:id metric)))
                  "nothing is stored before the edit")
              (let [edited (request! (:id metric) ids)
                    stored (metrics.tu/curated-dimensions (:id metric))
                    after  (metrics.tu/metric-with-dimensions (:id metric))]
                (is (= (expected ids) (mapv :id stored))
                    "the edit stores every dimension, with the ids the metric had before")
                (is (every? #(and (string? (:column %)) (not-any? int? (vals %))) stored)
                    "each names its column, and holds no Field id")
                (is (=? {:dimensions nil, :dimension_mappings nil}
                        (metrics.tu/stored-dimension-list (:id metric)))
                    "nothing is stored in the columns of the earlier format")
                (is (= (expected ids) (mapv :id (:dimensions after))))
                (is (= (set (expected ids)) (into #{} (map :dimension-id) (:dimension_mappings after)))
                    "and a reader gets the mapping of each")
                (when check-stored
                  (check-stored edited stored after))))))))))

(deftest edit-of-list-in-earlier-format-stores-curated-dimensions-test
  (testing "an edit of a metric that stores its dimension list in the earlier format, in `dimensions` and
            `dimension_mappings`, stores the edited list as curated dimensions and clears those two columns"
    (mt/with-temp [:model/Card metric {:name          "Orders Metric"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query (orders-metric-query)}]
      (let [stored  (metrics.tu/store-every-reachable-dimension! (:id metric))
            ids     (mapv :id (:dimensions stored))
            removed (first ids)]
        (is (some #(= "connection" (-> % :group :type)) (:dimensions stored))
            "the stored list holds columns reachable through a foreign key")
        (is (=? {:curated_dimensions nil, :dimensions some?, :dimension_mappings some?}
                (metrics.tu/stored-dimension-list (:id metric))))
        (testing "an edit that changes nothing leaves the row as it is"
          (mt/user-http-request :crowberto :post 200 (str "metric/" (:id metric) "/dimension/reorder")
                                {:dimension_ids ids})
          (is (=? {:curated_dimensions nil, :dimensions some?, :dimension_mappings some?}
                  (metrics.tu/stored-dimension-list (:id metric)))))
        (let [response (mt/user-http-request :crowberto :post 200 (str "metric/" (:id metric) "/dimension/remove")
                                             {:dimension_ids [removed]})
              curated  (metrics.tu/curated-dimensions (:id metric))]
          (is (= (vec (rest ids)) (mapv :id response)))
          (testing "the other dimensions are stored as curated dimensions, in order and with their ids"
            (is (= (vec (rest ids)) (mapv :id curated)))
            (is (some :fk curated))
            (is (every? #(and (string? (:column %)) (not-any? int? (vals %))) curated)))
          (testing "the two columns of the earlier format are cleared"
            (is (=? {:dimensions nil, :dimension_mappings nil}
                    (metrics.tu/stored-dimension-list (:id metric)))))
          (testing "a reader gets the same dimensions, each mapped to the column it was mapped to"
            (let [target-key (fn [mapping] (lib-metric/field-ref->key (:target mapping)))
                  after      (metrics.tu/metric-with-dimensions (:id metric))]
              (is (= (vec (rest ids)) (mapv :id (:dimensions after))))
              (is (= (into {}
                           (comp (remove #(= removed (:dimension-id %)))
                                 (map (juxt :dimension-id target-key)))
                           (:dimension_mappings stored))
                     (into {} (map (juxt :dimension-id target-key)) (:dimension_mappings after)))))))))))

(deftest edit-that-changes-nothing-stores-nothing-test
  (testing "an edit that leaves the default list as it is stores nothing, so the metric keeps its default list"
    (let [post! (fn [metric-id path body]
                  (mt/user-http-request :crowberto :post 200 (str "metric/" metric-id "/dimension/" path) body))]
      (doseq [[edit request!]
              {"remove an unknown id"       (fn [metric-id _ids]
                                              (post! metric-id "remove" {:dimension_ids [(str (random-uuid))]}))
               "reorder in the same order"  (fn [metric-id ids]
                                              (post! metric-id "reorder" {:dimension_ids ids}))
               "clear an unset default"     (fn [metric-id _ids]
                                              (post! metric-id "set-default" {:dimension_id nil}))
               "add a column already there" (fn [metric-id _ids]
                                              (let [{:keys [dimension_mappings]}
                                                    (metrics.tu/metric-with-dimensions metric-id)
                                                    addable (-> (mt/user-http-request
                                                                 :crowberto :get 200
                                                                 (str "metric/" metric-id "/dimension")
                                                                 :with-addable true)
                                                                :addable first :dimensions first)]
                                                (post! metric-id "add"
                                                       {:dimensions
                                                        [(assoc addable
                                                                :id (str (random-uuid))
                                                                :mapping_target
                                                                (lib-metric/field-ref->key
                                                                 (:target (first dimension_mappings))))]})))}]
        (testing edit
          (with-blank-list-metric [metric]
            (let [ids (mapv :id (:dimensions (metrics.tu/metric-with-dimensions (:id metric))))]
              (request! (:id metric) ids)
              (is (= {:curated_dimensions nil, :dimensions nil, :dimension_mappings nil}
                     (metrics.tu/stored-dimension-list (:id metric)))))))))))

(deftest reorder-dimensions-partial-list-test
  (testing "dimensions missing from the posted order keep their relative order after the listed ones"
    (with-blank-list-metric [metric]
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
    (with-blank-list-metric [metric]
      (let [before   (:dimension_mappings (metrics.tu/metric-with-dimensions (:id metric)))
            price-id (get-dimension-id (metrics.tu/metric-with-dimensions (:id metric)) "PRICE")]
        (mt/user-http-request :crowberto :post 200
                              (str "metric/" (:id metric) "/dimension/" price-id)
                              {:display_name "Cost"})
        (let [after (:dimension_mappings (metrics.tu/metric-with-dimensions (:id metric)))]
          (is (= (count before) (count after)) "no mappings dropped")
          (is (every? some? after) "no nil mappings")
          (is (= (set (map :dimension-id before)) (set (map :dimension-id after)))
              "every dimension is still mapped"))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                     Curated dimensions: pre-curation metric modernization on read                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- pre-curation-metric!
  "Insert a metric on ORDERS and stamp it with the previous release's `card_schema` and no persisted
   `:dimensions`, simulating a metric created before curated dimensions shipped. `f` receives the
   metric id."
  [f]
  (let [mp       (mt/metadata-provider)
        orders-q (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                     (lib/aggregate (lib/count)))]
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query orders-q}]
      ;; Force the previous release's card_schema (23) and no stored dimensions, so the row looks like a metric
      ;; created before curated dimensions shipped that never stored a dimension list.
      ;; Done with a raw UPDATE to bypass before-update, so nothing bumps the schema back up.
      (t2/query-one {:update (t2/table-name :model/Card)
                     :set    {:card_schema        23
                              :dimensions         nil
                              :dimension_mappings nil}
                     :where  [:= :id (:id metric)]})
      (f (:id metric)))))

(deftest pre-curation-metric-has-default-dimension-set-test
  (testing (str "a metric created before curated dimensions shipped that stores no `:dimensions` has the same "
                "default dimensions as a newer metric: the columns of its own table. The FK-joined columns it "
                "implicitly exposed pre-curation are not dimensions until a user adds them.")
    (pre-curation-metric!
     (fn [metric-id]
       (let [cat-field (mt/id :products :category)   ; reachable from ORDERS only via the implicit FK join
             dims      (:dimensions (mt/user-http-request :crowberto :get 200 (str "metric/" metric-id)))
             groups    (into #{} (comp (map :group)
                                       (map :type))
                             dims)
             fields    (into #{} (comp (mapcat :sources)
                                       (map :field-id))
                             dims)]
         (testing "the set holds the own-table columns only"
           (is (= #{"main"} groups))
           (is (contains? fields (mt/id :orders :total)))
           (is (not (contains? fields cat-field))
               "implicitly-joined PRODUCTS.CATEGORY is not a dimension"))
         (testing "no dimension is the default"
           (is (not-any? :default dims)))
         (testing "a joined column can be added"
           (let [addable (->> (mt/user-http-request :crowberto :get 200 (str "metric/" metric-id "/dimension")
                                                    :with-addable true)
                              :addable
                              (mapcat :dimensions)
                              (mapcat :sources)
                              (into #{} (map :field-id)))]
             (is (contains? addable cat-field))))
         (testing "reading the metric stores nothing"
           (is (= {:curated_dimensions nil, :dimensions nil, :dimension_mappings nil}
                  (metrics.tu/stored-dimension-list metric-id)))))))))

(deftest pre-curation-metric-dashboard-filter-on-joined-column-works-test
  (testing (str "UXW-4808: a dashboard filter bound to an implicitly-joined column of a pre-curation metric "
                "(previous-release `card_schema`, no persisted `:dimensions`) resolves and filters the "
                "query: the parameter mapping (a field ref via :source-field) executes correctly, though the "
                "column is not one of the metric's default dimensions.")
    (pre-curation-metric!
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
             (testing "the join-column filter applies to the pre-curation metric's dashcard query"
               (is (pos-int? total)
                   "unfiltered metric returns a positive count")
               (is (pos-int? filtered)
                   "the filtered query executes and returns a count")
               (is (< filtered total)
                   "filtering by a single joined product category returns fewer rows than unfiltered")))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |            Curated dimensions: modernizing a pre-curation metric that ALREADY has dimensions                     |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- legacy-curated-metric!
  "Insert a metric on ORDERS whose row looks like a metric that was curated *before* schema 24: previous
   release's `card_schema` and a persisted dimension set using the old un-prefixed `:display-name`s.
   `f` receives the metric id.

   Distinct from [[pre-curation-metric!]], which leaves `:dimensions` NULL, so that the metric has its default
   dimensions and the schema-24 upgrade has nothing to modernize."
  [f]
  (let [orders-q (orders-metric-query)]
    (mt/with-temp [:model/Card metric {:name          "Orders Count"
                                       :type          :metric
                                       :database_id   (mt/id)
                                       :table_id      (mt/id :orders)
                                       :dataset_query orders-q}]
      (let [{:keys [dimensions dimension-mappings]}
            (metrics.tu/every-reachable-dimension-list (:entity_id metric) orders-q)]
        ;; Raw UPDATE so nothing bumps the schema back up or re-modernizes on the way in.
        (t2/query-one {:update (t2/table-name :model/Card)
                       :set    {:card_schema        23
                                :dimensions         (json/encode dimensions)
                                :dimension_mappings (json/encode dimension-mappings)}
                       :where  [:= :id (:id metric)]})
        (f (:id metric))))))

(defn- stored-card
  "Read `card-id` straight out of `report_card`, bypassing `:model/Card`'s after-select. Necessary for any
   assertion about what was actually *persisted* — a `t2/select-one` re-runs the schema upgrade on read and
   would report the modernized value whether or not it ever reached the database."
  [card-id]
  (let [row (t2/query-one {:select [:card_schema :dimensions]
                           :from   [(t2/table-name :model/Card)]
                           :where  [:= :id card-id]})]
    (update row :dimensions #(some-> % (json/decode true)))))

(defn- display-name-by-field-id [dimensions]
  (into {} (map (juxt #(-> % :sources first :field-id) :display-name)) dimensions))

(deftest legacy-curated-metric-dimensions-modernized-on-read-test
  (testing (str "UXW-4987: a metric with the previous release's `card_schema` and dimensions ALREADY "
                "persisted in the old un-prefixed form is modernized on read — the schema-24 upgrade "
                "rewrites implicitly-joined dimensions' `:display-name`s to carry their group prefix.")
    (legacy-curated-metric!
     (fn [metric-id]
       (testing "precondition: the stored dimensions are the un-prefixed, pre-24 form"
         (let [{:keys [card_schema dimensions]} (stored-card metric-id)
               stored-names (display-name-by-field-id dimensions)]
           (is (= 23 card_schema))
           (is (= "ID" (stored-names (mt/id :products :id))))
           (is (= "ID" (stored-names (mt/id :people :id))))))
       (let [dims  (:dimensions (t2/select-one :model/Card :id metric-id))
             names (display-name-by-field-id dims)]
         (testing "implicitly-joined dimensions gain their group prefix"
           (is (= "Product - ID" (names (mt/id :products :id))))
           (is (= "User - ID" (names (mt/id :people :id)))))
         (testing "own-table dimensions are left alone"
           (is (= "ID" (names (mt/id :orders :id))))))))))

(deftest legacy-curated-metric-unrelated-update-leaves-vintage-alone-test
  (testing (str "UXW-4987: an update that touches no schema-governed column must NOT bump `card_schema`. "
                "Stamping the current version while leaving the legacy dimensions in place would strand "
                "them — the schema-24 upgrade would never run again and the un-prefixed `:display-name`s "
                "would become permanent.")
    (legacy-curated-metric!
     (fn [metric-id]
       (t2/update! :model/Card :id metric-id {:name "Renamed"})
       (let [{:keys [card_schema dimensions]} (stored-card metric-id)
             stored-names (display-name-by-field-id dimensions)]
         (is (= "Renamed" (t2/select-one-fn :name :model/Card :id metric-id))
             "the rename itself is persisted")
         (is (= 23 card_schema)
             "the vintage is left behind, so the read-time upgrade keeps applying")
         (testing "the stored dimensions are untouched"
           (is (= "ID" (stored-names (mt/id :products :id))))
           (is (= "ID" (stored-names (mt/id :people :id))))))
       (testing "and reads still modernize"
         (let [names (display-name-by-field-id
                      (:dimensions (t2/select-one :model/Card :id metric-id)))]
           (is (= "Product - ID" (names (mt/id :products :id))))
           (is (= "User - ID" (names (mt/id :people :id))))))))))

(deftest legacy-curated-metric-governed-update-migrates-whole-group-test
  (testing (str "UXW-4987: an update that DOES touch a schema-governed column migrates the whole group and "
                "stamps `:card_schema`, so the vintage and the representation move together.")
    (legacy-curated-metric!
     (fn [metric-id]
       ;; `:dataset_query` is a migration trigger: upgrade 24 derives a metric's dimensions from it.
       (card/update-cards! [{:id metric-id :dataset_query (people-metric-query)}])
       (let [{:keys [card_schema dimensions]} (stored-card metric-id)
             stored-names (display-name-by-field-id dimensions)]
         (is (= card-schema/current-card-schema-version card_schema)
             "the vintage advances alongside the migrated columns")
         (testing "the dimensions written alongside that bump are the modernized ones"
           (is (= "Product - ID" (stored-names (mt/id :products :id))))
           (is (= "User - ID" (stored-names (mt/id :people :id))))
           (is (= "ID" (stored-names (mt/id :orders :id))))))))))

(deftest legacy-curated-metric-explicit-dimensions-win-over-migration-test
  (testing (str "UXW-4987: when the caller supplies `:dimensions` explicitly, those values win over the "
                "migrated ones — writing back an already-modernized set must not re-prefix it into "
                "`User - User - ID`.")
    (legacy-curated-metric!
     (fn [metric-id]
       (let [modernized (:dimensions (t2/select-one :model/Card :id metric-id))]
         (card/update-cards! [{:id metric-id :dimensions modernized}])
         (let [{:keys [card_schema dimensions]} (stored-card metric-id)
               stored-names (display-name-by-field-id dimensions)]
           (is (= card-schema/current-card-schema-version card_schema))
           (is (= "Product - ID" (stored-names (mt/id :products :id))))
           (is (= "User - ID" (stored-names (mt/id :people :id))))
           (doseq [[field-id display-name] stored-names]
             (is (not (re-find #"(.+ - )\1" display-name))
                 (format "field %d has a doubled group prefix: %s" field-id display-name)))))))))

(deftest legacy-curated-metric-not-modernized-twice-test
  (testing (str "UXW-4987: once persisted, the modernization must not be applied a second time. If the "
                "`card_schema` bump were lost, the next read would re-prefix already-prefixed names and "
                "produce `User - User - ID`.")
    (legacy-curated-metric!
     (fn [metric-id]
       (metrics/sync-dimensions! :metadata/metric [metric-id])
       (let [names (display-name-by-field-id
                    (:dimensions (t2/select-one :model/Card :id metric-id)))]
         (is (= "User - ID" (names (mt/id :people :id)))
             "re-reading after the write does not double-prefix")
         (is (= "Product - ID" (names (mt/id :products :id))))
         (doseq [[field-id display-name] names]
           (is (not (re-find #"(.+ - )\1" display-name))
               (format "field %d has a doubled group prefix: %s" field-id display-name))))))))
