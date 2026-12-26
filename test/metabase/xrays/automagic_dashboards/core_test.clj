(ns metabase.xrays.automagic-dashboards.core-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.xrays.automagic-dashboards.core-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.legacy-mbql.schema :as mbql.s]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.test-metadata :as meta]
   [metabase.models.interface :as mi]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.query-processor.card-test :as qp.card-test]
   [metabase.query-processor.metadata :as qp.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.match :as match]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.xrays.api.automagic-dashboards :as api.automagic-dashboards]
   [metabase.xrays.automagic-dashboards.comparison :as comparison]
   [metabase.xrays.automagic-dashboards.core :as magic]
   [metabase.xrays.automagic-dashboards.dashboard-templates :as dashboard-templates]
   [metabase.xrays.automagic-dashboards.interesting :as interesting]
   [metabase.xrays.test-util.automagic-dashboards :as automagic-dashboards.test]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:parallel normalize-query-filter-test
  (is (=? {:query-filter [[:= {} [:field {} 1] 2]]}
          (lib/normalize ::magic/automagic-analysis.opts {:query-filter [:= [:field 1 nil] 2]}))))

;;; ------------------- Dashboard template matching  -------------------

(deftest ^:parallel dashboard-template-matching-test
  (is (= [:entity/UserTable :entity/GenericTable :entity/*]
         (->> (mt/id :users)
              (t2/select-one :model/Table :id)
              (#'magic/->root)
              (#'magic/matching-dashboard-templates (dashboard-templates/get-dashboard-templates ["table"]))
              (map (comp first :applies_to))))))

(deftest ^:parallel dashboard-template-matching-test-2
  (testing "Test fallback to GenericTable"
    (is (= [:entity/GenericTable :entity/*]
           (->> (-> (t2/select-one :model/Table :id (mt/id :users))
                    (assoc :entity_type nil)
                    (#'magic/->root))
                (#'magic/matching-dashboard-templates (dashboard-templates/get-dashboard-templates ["table"]))
                (map (comp first :applies_to)))))))

;;; ------------------- `->root source` -------------------

(deftest ^:parallel source-root-table-test
  (testing "Demonstrate the stated methods in which ->root computes the source of a :model/Table"
    (mt/dataset test-data
      (testing "The source of a table is the table itself"
        (let [table (t2/select-one :model/Table :id (mt/id :orders))
              {:keys [entity source]} (#'magic/->root table)]
          (is (= source table))
          (is (= entity table))
          (is (= source entity)))))))

(deftest ^:parallel source-root-field-test
  (testing "Demonstrate the stated methods in which ->root computes the source of a :model/Field"
    (mt/dataset test-data
      (testing "The source of a field is the originating table of the field"
        (let [table (t2/select-one :model/Table :id (mt/id :orders))
              field (t2/select-one :model/Field :id (mt/id :orders :discount))
              {:keys [entity source]} (#'magic/->root field)]
          (is (= source table))
          (is (= entity field)))))))

(deftest ^:parallel source-root-card-test
  (testing "Demonstrate the stated methods in which ->root computes the source of a :model/Card"
    (mt/dataset test-data
      (testing "Card sourcing has four branches..."
        (testing "A model's (dataset = true) source is itself with the :entity_type :entity/GenericTable assoced in"
          (mt/with-temp
            [:model/Card card {:table_id      (mt/id :orders)
                               :dataset_query {:query    {:source-table (mt/id :orders)}
                                               :type     :query
                                               :database (mt/id)}
                               :type          :model}]
            (let [{:keys [entity source]} (#'magic/->root card)]
              (is (=? {:type :model}
                      card))
              (is (=? (dissoc entity :dataset_query)
                      card))
              (is (=? (dissoc source :dataset_query)
                      (assoc card :entity_type :entity/GenericTable))))))))))

(deftest ^:parallel source-root-card-test-2
  (testing "Demonstrate the stated methods in which ->root computes the source of a :model/Card"
    (mt/dataset test-data
      (testing "Card sourcing has four branches..."
        (testing "A nested query's source is itself with the :entity_type :entity/GenericTable assoced in"
          (mt/with-temp
            [:model/Card {source-query-id :id
                          :as             nested-query} {:table_id      (mt/id :orders)
                                                         :dataset_query {:query    {:source-table (mt/id :orders)}
                                                                         :type     :query
                                                                         :database (mt/id)}
                                                         :type          :model}
             :model/Card card {:table_id      (mt/id :orders)
                               :dataset_query {:query    {:limit        10
                                                          :source-table (format "card__%s" source-query-id)}
                                               :type     :query
                                               :database (mt/id)}}]
            (let [{:keys [entity source]} (#'magic/->root card)]
              (is (=? {:type :question}
                      card))
              (is (true? (#'magic/nested-query? card)))
              (is (=? (dissoc entity :dataset_query)
                      card))
              (is (=? (dissoc source :entity_type)
                      nested-query)))))))))

(deftest ^:parallel source-root-card-test-3
  (testing "Demonstrate the stated methods in which ->root computes the source of a :model/Card"
    (mt/dataset test-data
      (testing "Card sourcing has four branches..."
        (testing "A native query's source is itself with the :entity_type :entity/GenericTable assoced in"
          (let [query (mt/native-query {:query "select * from orders"})]
            (mt/with-temp [:model/Card card (mt/card-with-source-metadata-for-query query)]
              (let [{:keys [entity source]} (#'magic/->root card)]
                (is (=? {:type :question}
                        card))
                (is (true? (#'magic/native-query? card)))
                (is (=? (dissoc entity :dataset_query)
                        card))
                (is (=? (dissoc source :dataset_query :entity_type)
                        card))))))))))

(deftest ^:parallel source-root-card-test-4
  (testing "Demonstrate the stated methods in which ->root computes the source of a :model/Card"
    (mt/dataset test-data
      (testing "Card sourcing has four branches..."
        (testing "A plain query card (not native, nested, or a model) is sourced by its base table."
          (mt/with-temp
            [:model/Card {table-id :table_id
                          :as      card} {:table_id      (mt/id :orders)
                                          :dataset_query {:query    {:filter       [:> [:field (mt/id :orders :quantity) nil] 10]
                                                                     :source-table (mt/id :orders)}
                                                          :type     :query
                                                          :database (mt/id)}}]
            (let [{:keys [entity source]} (#'magic/->root card)]
              (is (=? {:type :question}
                      card))
              (is (false? (#'magic/nested-query? card)))
              (is (false? (#'magic/native-query? card)))
              (is (=? (dissoc entity :dataset_query)
                      card))
              (is (= source (t2/select-one :model/Table :id table-id))))))))))

(deftest ^:parallel source-root-query-test
  (testing "Demonstrate the stated methods in which ->root computes the source of a :model/Query"
    (mt/dataset test-data
      (testing "The source of a query is the underlying datasource of the query"
        (let [query (mi/instance
                     :model/Query
                     {:database-id   (mt/id)
                      :table-id      (mt/id :orders)
                      :dataset_query (lib/query
                                      (mt/metadata-provider)
                                      {:database (mt/id)
                                       :type     :query
                                       :query    {:source-table (mt/id :orders)
                                                  :aggregation  [[:count]]}})})
              {:keys [entity source]} (#'magic/->root query)]
          (is (= entity query))
          (is (= source (t2/select-one :model/Table :id (mt/id :orders)))))))))

(defn- mbql5-segment-definition
  "Create an MBQL5 segment definition"
  [table-id field-id value]
  (let [metadata-provider (lib-be/application-database-metadata-provider (t2/select-one-fn :db_id :model/Table :id table-id))
        table (lib.metadata/table metadata-provider table-id)
        query (lib/query metadata-provider table)
        field (lib.metadata/field metadata-provider field-id)]
    (dissoc (lib/filter query (lib/> field value)) :lib/metadata)))

(deftest ^:parallel source-root-segment-test
  (testing "Demonstrate the stated methods in which ->root computes the source of a :model/Segment"
    (testing "The source of a segment is its underlying table."
      (mt/with-temp [:model/Segment segment {:definition (mbql5-segment-definition (mt/id :venues) (mt/id :venues :price) 10)}]
        (let [{:keys [entity source]} (#'magic/->root segment)]
          (is (= entity segment))
          (is (= source (t2/select-one :model/Table :id (mt/id :venues)))))))))

;;; ------------------- `automagic-analysis` -------------------

(defn- test-automagic-analysis
  ([entity card-count] (test-automagic-analysis entity nil card-count))
  ([entity legacy-cell-query card-count]
   ;; We want to both generate as many cards as we can to catch all aberrations, but also make sure
   ;; that size limiting works.
   (let [cell-query (some-> legacy-cell-query automagic-dashboards.test/mbql5-cell-query)]
     (testing (u/pprint-to-str (list 'automagic-analysis entity {:cell-query cell-query, :show :all}))
       (automagic-dashboards.test/test-dashboard-is-valid (magic/automagic-analysis entity {:cell-query cell-query, :show :all}) card-count))
     (when (or (and (not (mi/instance-of? :model/Query entity))
                    (not (mi/instance-of? :model/Card entity)))
               (#'magic/table-like? entity))
       (testing (u/pprint-to-str (list 'automagic-analysis entity {:cell-query cell-query, :show 1}))
         ;; 1 for the actual card returned + 1 for the visual display card = 2
         (automagic-dashboards.test/test-dashboard-is-valid (magic/automagic-analysis entity {:cell-query cell-query, :show 1}) 2))))))

;; These test names were named by staring at them for a while, so they may be misleading

(deftest ^:parallel automagic-analysis-test
  (mt/with-test-user :rasta
    (automagic-dashboards.test/with-rollback-only-transaction
      (doseq [[table cardinality] (map vector
                                       (t2/select :model/Table :db_id (mt/id) :active true {:order-by [[:name :asc]]})
                                       [2 8 11 11 15 17 5 7])]
        (test-automagic-analysis table cardinality)))))

(deftest ^:parallel automagic-analysis-test-2
  (mt/with-test-user :rasta
    (automagic-dashboards.test/with-rollback-only-transaction
      (is (= 1
             (->> (magic/automagic-analysis (t2/select-one :model/Table :id (mt/id :venues)) {:show 1})
                  :dashcards
                  (filter :card)
                  count))))))

(deftest ^:parallel weird-characters-in-names-test
  (mt/with-test-user :rasta
    (automagic-dashboards.test/with-rollback-only-transaction
      (-> (t2/select-one :model/Table :id (mt/id :venues))
          (assoc :display_name "%Venues")
          (test-automagic-analysis 7)))))

;; Cardinality of cards genned from fields is much more labile than anything else
;; Not just with respect to drivers, but all sorts of other stuff that makes it chaotic
(deftest ^:parallel mass-field-test
  (mt/with-test-user :rasta
    (automagic-dashboards.test/with-rollback-only-transaction
      (doseq [field (t2/select :model/Field
                               :table_id [:in (t2/select-fn-set :id :model/Table :db_id (mt/id))]
                               :visibility_type "normal"
                               {:order-by [[:id :asc]]})]
        (is (pos? (count (:dashcards (magic/automagic-analysis field {})))))))))

(deftest ^:parallel parameter-mapping-test
  (mt/dataset test-data
    (testing "mbql queries have parameter mappings with field ids"
      (let [table (t2/select-one :model/Table :id (mt/id :products))
            dashboard (magic/automagic-analysis table {})
            expected-targets (mt/$ids #{[:dimension $products.category {:stage-number 0}]
                                        [:dimension $products.created_at {:stage-number 0}]})
            actual-targets (into #{}
                                 (comp (mapcat :parameter_mappings)
                                       (map :target))
                                 (:dashcards dashboard))]
        (is (= expected-targets actual-targets))))))

(deftest ^:parallel parameter-mapping-test-2
  (mt/dataset test-data
    (testing "native queries have parameter mappings with field ids"
      (let [query (mt/native-query {:query "select * from products"})]
        (mt/with-temp [:model/Card card (mt/card-with-source-metadata-for-query
                                         query)]
          (let [dashboard (magic/automagic-analysis card {})
                ;; i'm not sure why category isn't picked here
                expected-targets #{[:dimension
                                    [:field "CREATED_AT" {:base-type :type/DateTimeWithLocalTZ}]
                                    {:stage-number 0}]}
                actual-targets (into #{}
                                     (comp (mapcat :parameter_mappings)
                                           (map :target))
                                     (:dashcards dashboard))]
            (is (= expected-targets actual-targets))))))))

(deftest complicated-card-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp
      [:model/Collection {collection-id :id} {}
       :model/Card       {card-id :id}       {:table_id      (mt/id :venues)
                                              :collection_id collection-id
                                              :dataset_query {:query    {:filter [:> [:field (mt/id :venues :price) nil] 10]
                                                                         :source-table (mt/id :venues)}
                                                              :type     :query
                                                              :database (mt/id)}}]
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
          (test-automagic-analysis (t2/select-one :model/Card :id card-id) 7))))))

(deftest query-breakout-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp
      [:model/Collection {collection-id :id} {}
       :model/Card       {card-id :id}       {:table_id      (mt/id :venues)
                                              :collection_id collection-id
                                              :dataset_query {:query {:aggregation [[:count]]
                                                                      :breakout [[:field (mt/id :venues :category_id) nil]]
                                                                      :source-table (mt/id :venues)}
                                                              :type :query
                                                              :database (mt/id)}}]
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (test-automagic-analysis (t2/select-one :model/Card :id card-id) 17))))))

(deftest native-query-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp
      [:model/Collection {collection-id :id} {}
       :model/Card       {card-id :id}       {:table_id      nil
                                              :collection_id collection-id
                                              :dataset_query {:native {:query "select * from users"}
                                                              :type :native
                                                              :database (mt/id)}}]
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
          (test-automagic-analysis (t2/select-one :model/Card :id card-id) 2))))))

(mu/defn- result-metadata-for-query :- [:maybe [:sequential :map]]
  [query :- :metabase.legacy-mbql.schema/Query]
  ;; x-ray tests consume legacy-shaped result metadata (persisted card result_metadata format)
  #_{:clj-kondo/ignore [:deprecated-var]}
  (qp.metadata/legacy-result-metadata query nil))

(deftest explicit-filter-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (let [source-query {:query    {:source-table (mt/id :venues)}
                        :type     :query
                        :database (mt/id)}]
      (mt/with-temp
        [:model/Collection {collection-id :id} {}
         :model/Card       {source-id :id}     {:table_id        (mt/id :venues)
                                                :collection_id   collection-id
                                                :dataset_query   source-query
                                                :result_metadata (mt/with-test-user :rasta (result-metadata-for-query source-query))}
         :model/Card       {card-id :id}     {:table_id      (mt/id :venues)
                                              :collection_id collection-id
                                              :dataset_query {:query    {:filter       [:> [:field "PRICE" {:base-type "type/Number"}] 10]
                                                                         :source-table (str "card__" source-id)}
                                                              :type     :query
                                                              :database lib.schema.id/saved-questions-virtual-database-id}}]
        (mt/with-test-user :rasta
          (automagic-dashboards.test/with-rollback-only-transaction
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
            (test-automagic-analysis (t2/select-one :model/Card :id card-id) 7)))))))

(deftest native-query-with-cards-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-full-data-perms-for-all-users!
      (let [source-eid   (u/generate-nano-id)
            source-query {:native   {:query "select * from venues limit 1"}
                          :type     :native
                          :database (mt/id)}]
        (mt/with-temp [:model/Collection {collection-id :id} {}
                       :model/Card       {source-id :id}     {:table_id        nil
                                                              :collection_id   collection-id
                                                              :dataset_query   source-query
                                                              :entity_id       source-eid
                                                              :result_metadata
                                                              (-> source-query
                                                                  qp/process-query
                                                                  (get-in [:data :results_metadata :columns]))}
                       :model/Card       {card-id :id}       {:table_id      nil
                                                              :collection_id collection-id
                                                              :dataset_query {:query    {:filter       [:> [:field "PRICE" {:base-type "type/Number"}] 10]
                                                                                         :source-table (str "card__" source-id)}
                                                                              :type     :query
                                                                              :database lib.schema.id/saved-questions-virtual-database-id}}]
          (mt/with-test-user :rasta
            (automagic-dashboards.test/with-rollback-only-transaction
              (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
              (test-automagic-analysis (t2/select-one :model/Card :id card-id) 6))))))))

(deftest model-joining-on-deselected-column-generates-runnable-cards-test
  (testing "X-ray of a model whose join column is not selected and that has a custom column only generates queries that run (#46337)"
    (mt/dataset test-data
      (let [mp        (mt/metadata-provider)
            orders    (lib.metadata/table mp (mt/id :orders))
            people    (lib.metadata/table mp (mt/id :people))
            user-id   (lib.metadata/field mp (mt/id :orders :user_id))
            people-id (lib.metadata/field mp (mt/id :people :id))
            query     (-> (lib/query mp orders)
                          (lib/join (lib/join-clause people [(lib/= user-id people-id)]))
                          (lib/with-fields (for [field-name [:id :product_id :subtotal :tax :total :created_at :quantity]]
                                             (lib.metadata/field mp (mt/id :orders field-name))))
                          (lib/expression "Tax Rate" (lib// (lib.metadata/field mp (mt/id :orders :tax))
                                                            (lib.metadata/field mp (mt/id :orders :subtotal)))))]
        (mt/with-temp [:model/Collection {collection-id :id} {}
                       :model/Card {model-id :id} {:type            :model
                                                   :collection_id   collection-id
                                                   :dataset_query   query
                                                   :result_metadata (-> query
                                                                        qp/process-query
                                                                        (get-in [:data :results_metadata :columns]))}]
          (let [dashboard (mt/with-test-user :crowberto
                            (magic/automagic-analysis (t2/select-one :model/Card :id model-id) {}))
                cards     (into [] (comp (keep :card) (filter :dataset_query)) (:dashcards dashboard))]
            (is (some #(str/includes? (:name %) "Tax Rate") cards))
            (doseq [card cards]
              (is (= :completed
                     (try
                       (mt/with-test-user :crowberto
                         (:status (qp/process-query (lib-be/normalize-query (:dataset_query card)))))
                       (catch Exception e
                         (ex-message e))))
                  (:name card)))))))))

(deftest internal-remap-column-of-model-generates-runnable-cards-test
  (testing "X-ray of a model makes no card from an internal remap column, which a query on the model can't reference"
    (mt/with-temp [:model/Dimension   _ {:field_id (mt/id :venues :price), :name "Country", :type :internal}
                   :model/FieldValues _ {:field_id              (mt/id :venues :price)
                                         :values                [1 2 3 4]
                                         :human_readable_values ["US" "FR" "DE" "CA"]}]
      (let [mp    (mt/metadata-provider)
            query (lib/query mp (lib.metadata/table mp (mt/id :venues)))]
        (mt/with-temp [:model/Card {model-id :id} (assoc (mt/card-with-source-metadata-for-query query) :type :model)]
          (mt/with-test-user :crowberto
            (let [model     (t2/select-one :model/Card :id model-id)
                  dashboard (magic/automagic-analysis model {})
                  cards     (into [] (comp (keep :card) (filter :dataset_query)) (:dashcards dashboard))]
              (is (some #(= "Country" (:name %)) (:result_metadata model)))
              (is (seq cards))
              (doseq [card cards]
                (is (= :completed
                       (try
                         (:status (qp/process-query (lib-be/normalize-query (:dataset_query card))))
                         (catch Exception e
                           (ex-message e))))
                    (:name card))))))))))

(deftest external-remap-column-of-model-is-not-a-dimension-test
  (testing "X-ray of a model makes no card from an external remap column, which a query on the model doesn't return"
    (mt/with-column-remappings [orders.product_id products.category]
      (let [mp    (mt/metadata-provider)
            query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
        (mt/with-temp [:model/Card {model-id :id} (assoc (mt/card-with-source-metadata-for-query query) :type :model)]
          (mt/with-test-user :crowberto
            (let [model       (t2/select-one :model/Card :id model-id)
                  remap-label (some #(when (:remapped_from %) (:display_name %)) (:result_metadata model))
                  card-names  (into [] (keep (comp :name :card)) (:dashcards (magic/automagic-analysis model {})))]
              (is (some? remap-label))
              (is (seq card-names))
              (is (not-any? #(str/includes? % remap-label) card-names)))))))))

(deftest ensure-field-dimension-bindings-test
  (testing "A very simple card with two plain fields should return the singe assigned dimension for each field."
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [source-query (mt/mbql-query products
                             {:fields [$category $price]})]
          (mt/with-temp
            [:model/Collection {collection-id :id} {}
             :model/Card       card                {:table_id        (mt/id :products)
                                                    :collection_id   collection-id
                                                    :dataset_query   source-query
                                                    :result_metadata (mt/with-test-user
                                                                       :rasta
                                                                       (result-metadata-for-query
                                                                        source-query))
                                                    :type            :model}]
            (let [root               (#'magic/->root card)
                  {:keys [dimensions] :as _template} (dashboard-templates/get-dashboard-template ["table" "GenericTable"])
                  base-context       (#'magic/make-base-context root)
                  candidate-bindings (#'interesting/candidate-bindings base-context dimensions)
                  bindset            #(->> % candidate-bindings (map ffirst) set)]
              (is (= #{"GenericCategoryMedium"} (bindset (mt/id :products :category))))
              (is (= #{"GenericNumber"} (bindset (mt/id :products :price)))))))))))

(deftest ensure-field-dimension-bindings-test-2
  (testing "A model that spans 3 tables should use all fields, provide correct candidate bindings,
            and choose the best-match candidate."
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [source-query (mt/mbql-query orders
                             {:joins  [{:fields       [$people.state
                                                       $people.longitude
                                                       $people.latitude]
                                        :source-table $$people
                                        :condition    [:= $orders.user_id $people.id]}
                                       {:fields       [$products.price]
                                        :source-table $$products
                                        :condition    [:= $orders.product_id $products.id]}]
                              :fields [$orders.created_at]})]
          (mt/with-temp [:model/Collection {collection-id :id} {}
                         :model/Card       card                {:table_id        (mt/id :products)
                                                                :collection_id   collection-id
                                                                :dataset_query   source-query
                                                                :result_metadata (mt/with-test-user
                                                                                   :rasta
                                                                                   (result-metadata-for-query
                                                                                    source-query))
                                                                :type            :model}]
            (let [root               (#'magic/->root card)
                  {:keys [dimensions] :as _template} (dashboard-templates/get-dashboard-template ["table" "GenericTable"])
                  base-context       (#'magic/make-base-context root)
                  candidate-bindings (#'interesting/candidate-bindings base-context dimensions)
                  bindset            #(->> % candidate-bindings (map ffirst) set)
                  boundval            #(->> % candidate-bindings (#'interesting/most-specific-matched-dimension) ffirst)]
              (is (= #{"State"} (bindset (mt/id :people :state))))
              (is (= "State" (boundval (mt/id :people :state))))
              (is (= #{"GenericNumber" "Long"} (bindset (mt/id :people :longitude))))
              (is (= "Long" (boundval (mt/id :people :longitude))))
              (is (= #{"GenericNumber" "Lat"} (bindset (mt/id :people :latitude))))
              (is (= "Lat" (boundval (mt/id :people :latitude))))
              (is (= #{"GenericNumber"} (bindset (mt/id :products :price))))
              (is (= "GenericNumber" (boundval (mt/id :products :price))))
              (is (= #{"CreateTimestamp" "Timestamp"} (bindset (mt/id :orders :created_at))))
              (is (= "CreateTimestamp" (boundval (mt/id :orders :created_at)))))))))))

(deftest ensure-field-dimension-bindings-test-3
  (testing "A model that breaksout by non-source-table fields should not provide dimensions."
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [source-query (mt/mbql-query orders
                             {:joins        [{:fields       [$people.state
                                                             $people.longitude
                                                             $people.latitude]
                                              :source-table $$people
                                              :condition    [:= $orders.user_id $people.id]}
                                             {:fields       [$products.price]
                                              :source-table $$products
                                              :condition    [:= $orders.product_id $products.id]}]
                              :breakout     [$products.category $people.state]})]
          (mt/with-temp [:model/Collection {collection-id :id} {}
                         :model/Card       card                {:table_id        (mt/id :products)
                                                                :collection_id   collection-id
                                                                :dataset_query   source-query
                                                                :result_metadata (mt/with-test-user
                                                                                   :rasta
                                                                                   (result-metadata-for-query
                                                                                    source-query))
                                                                :type            :model}]
            (let [root               (#'magic/->root card)
                  {:keys [dimensions] :as _template} (dashboard-templates/get-dashboard-template ["table" "GenericTable"])
                  base-context       (#'magic/make-base-context root)
                  candidate-bindings (#'interesting/candidate-bindings base-context dimensions)]
              (is (= {} candidate-bindings)))))))))

(deftest field-candidate-matching-test
  (testing "Simple dimensions with only a tablespec can be matched directly against fields."
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        ;; This is a fabricated context with simple fields.
        ;; These can be matched against dimension definitions with simple 1-element vector table specs
        ;; Example: {:field_type [:type/CreationTimestamp]}
        ;; More context is needed (see below test) for two-element dimension definitions
        (let [context    {:source {:fields (t2/select :model/Field :id [:in [(mt/id :people :created_at)
                                                                             (mt/id :people :latitude)
                                                                             (mt/id :orders :created_at)]])}}
              ;; Lifted from the GenericTable dimensions definition
              dimensions {"CreateTimestamp"       {:field_type [:type/CreationTimestamp]}
                          "Lat"                   {:field_type [:entity/GenericTable :type/Latitude]}
                          "Timestamp"             {:field_type [:type/DateTime]}}]
          (is (= #{(mt/id :people :created_at)
                   (mt/id :orders :created_at)}
                 (set (map :id (#'interesting/matching-fields context (dimensions "Timestamp"))))))
          (is (= #{(mt/id :people :created_at)
                   (mt/id :orders :created_at)}
                 (set (map :id (#'interesting/matching-fields context (dimensions "CreateTimestamp"))))))
          ;; This does not match any of our fabricated context fields (even (mt/id :people :latitude)) because the
          ;; context is fabricated and needs additional data (:table). See above test for a working example with a match
          (is (= #{} (set (map :id (#'interesting/matching-fields context (dimensions "Lat")))))))))))

(deftest field-candidate-matching-test-2
  (testing "Verify dimension selection works for dimension definitions with 2-element [tablespec fieldspec] definitions."
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        ;; Unlike the above test, we do need to provide a full context to match these fields against the dimension
        ;; definitions.
        (let [source-query (mt/mbql-query orders
                             {:joins        [{:alias        "u"
                                              :fields       [&u.people.state
                                                             &u.people.source
                                                             &u.people.longitude
                                                             &u.people.latitude]
                                              :source-table $$people
                                              :condition    [:= $orders.user_id &u.people.id]}
                                             {:alias        "p"
                                              :fields       [&p.products.category
                                                             &p.products.price]
                                              :source-table $$products
                                              :condition    [:= $orders.product_id &p.products.id]}]
                              :fields       [$orders.created_at]})]
          (mt/with-temp
            [:model/Collection {collection-id :id} {}
             :model/Card       card                {:table_id        (mt/id :products)
                                                    :collection_id   collection-id
                                                    :dataset_query   source-query
                                                    :result_metadata (mt/with-test-user :rasta
                                                                       (result-metadata-for-query source-query))
                                                    :type            :model}]
            (let [base-context (#'magic/make-base-context (#'magic/->root card))
                  dimensions   {"GenericCategoryMedium" {:field_type [:entity/GenericTable :type/Category] :max_cardinality 10}
                                "GenericNumber"         {:field_type [:entity/GenericTable :type/Number]}
                                "Lat"                   {:field_type [:entity/GenericTable :type/Latitude]}
                                "Long"                  {:field_type [:entity/GenericTable :type/Longitude]}
                                "State"                 {:field_type [:entity/GenericTable :type/State]}}]
              (is (= #{(mt/id :people :state)}
                     (->> (#'interesting/matching-fields base-context (dimensions "State")) (map :id) set)))
              (is (= #{(mt/id :products :category)
                       (mt/id :people :source)}
                     (->> (#'interesting/matching-fields base-context (dimensions "GenericCategoryMedium")) (map :id) set)))
              (is (= #{(mt/id :products :price)
                       (mt/id :people :longitude)
                       (mt/id :people :latitude)}
                     (->> (#'interesting/matching-fields base-context (dimensions "GenericNumber")) (map :id) set)))
              (is (= #{(mt/id :people :latitude)}
                     (->> (#'interesting/matching-fields base-context (dimensions "Lat")) (map :id) set)))
              (is (= #{(mt/id :people :longitude)}
                     (->> (#'interesting/matching-fields base-context (dimensions "Long")) (map :id) set))))))))))

(defn- ensure-card-sourcing
  "Ensure that destination data is only derived from source data.
  This is a check against a card being generated that presents results unavailable to it with respect to its source data."
  [{source-card-id     :id
    source-database-id :database_id
    source-table-id    :table_id
    source-meta        :result_metadata
    :as                _source-card}
   {magic-card-table-id    :table_id
    magic-card-database-id :database_id
    magic-card-query       :dataset_query
    :as                    _magic-card}]
  (let [valid-source-ids        (set (map (fn [{:keys [name id]}] (or id name)) source-meta))
        magic-card-query        (lib-be/normalize-query magic-card-query)
        {query-db-id :database} magic-card-query]
    (is (= source-database-id magic-card-database-id))
    (is (= source-database-id query-db-id))
    (is (= source-table-id magic-card-table-id))
    (is (= source-card-id
           (lib/primary-source-card-id magic-card-query)))
    (doseq [breakout (lib/breakouts magic-card-query)
            field-id (lib/all-field-ids breakout)]
      (is (contains? valid-source-ids field-id)))))

(defn- ensure-dashboard-sourcing [source-card dashboard]
  (doseq [magic-card (->> dashboard
                          :dashcards
                          (filter :card)
                          (map :card))]
    (ensure-card-sourcing source-card magic-card)))

(defn- ensure-single-table-sourced
  "Check that the related table from the x-ray is the table we are sourcing from.
  This is applicable for a query/card/etc/ that is sourced directly from one table only."
  [table-id dashboard]
  (is (=
       (format "/auto/dashboard/table/%s" table-id)
       (-> dashboard :related :zoom-out first :url))))

(deftest basic-root-model-test
  ;; These test scenarios consist of a single model sourced from one table.
  ;; Key elements being tested:
  ;; - The dashboard should only present data visible to the model
  ;; (don't show non-selected fields from within the model or its parent)
  ;; - The dashboard should reference its source as a :related field
  (testing "Simple model with a price dimension"
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [source-query {:database (mt/id)
                            :query    (mt/$ids
                                        {:source-table $$products
                                         :fields       [$products.category
                                                        $products.price]})
                            :type     :query}]
          (mt/with-temp
            [:model/Collection {collection-id :id} {}
             :model/Card       card                {:table_id        (mt/id :products)
                                                    :collection_id   collection-id
                                                    :dataset_query   source-query
                                                    :result_metadata (mt/with-test-user
                                                                       :rasta
                                                                       (result-metadata-for-query
                                                                        source-query))
                                                    :type            :model}]
            (let [dashboard (mt/with-test-user :rasta (magic/automagic-analysis card nil))]
              (ensure-single-table-sourced (mt/id :products) dashboard)
              ;; Count of records
              ;; Distributions:
              ;; - Binned price
              ;; - Binned by category
              (is (= 3 (->> dashboard :dashcards (filter :card) count)))
              (ensure-dashboard-sourcing card dashboard)
              ;; This ensures we get a card that does binning on price
              (is (= "PRICE"
                     (first
                      (for [dashcard (:dashcards dashboard)
                            :let     [query (get-in dashcard [:card :dataset_query])]
                            :when    query
                            :let     [breakouts (lib/breakouts query)]
                            column-name (match/match-many breakouts
                                          [:field {:binning &truthy} (column-name :guard string?)]
                                          column-name)]
                        column-name)))))))))))

(deftest basic-root-model-test-2
  (testing "Simple model with a temporal dimension detected"
    ;; Same as above, but the code should detect the time dimension of the model and present
    ;; cards with a time axis.
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [temporal-field-id (mt/id :products :created_at)
              source-query      {:database (mt/id)
                                 :query    (mt/$ids
                                             {:source-table $$products
                                              :fields       [$products.category
                                                             $products.price
                                                             [:field temporal-field-id nil]]}),
                                 :type     :query}]
          (mt/with-temp
            [:model/Collection {collection-id :id} {}
             :model/Card       card                {:table_id        (mt/id :products)
                                                    :collection_id   collection-id
                                                    :dataset_query   source-query
                                                    :result_metadata (mt/with-test-user
                                                                       :rasta
                                                                       (result-metadata-for-query
                                                                        source-query))
                                                    :type            :model}]
            (let [dashboard          (mt/with-test-user :rasta (magic/automagic-analysis card nil))
                  temporal-columns   (for [dashcard (:dashcards dashboard)
                                           :let     [query (get-in dashcard [:card :dataset_query])]
                                           :when    query
                                           :let     [breakouts (lib/breakouts query)]
                                           column-name (match/match-many breakouts
                                                         [:field {:temporal-unit &truthy} (column-name :guard string?)]
                                                         column-name)]
                                       column-name)]
              (ensure-single-table-sourced (mt/id :products) dashboard)
              (ensure-dashboard-sourcing card dashboard)
              ;; We want to produce at least one temporal axis card
              (is (pos? (count temporal-columns)))
              ;; We only have one temporal field, so ensure that's what's used for the temporal cards
              (is (every? #{"CREATED_AT"} temporal-columns)))))))))

(deftest basic-root-model-test-3
  (testing "A simple model with longitude and latitude dimensions should generate a card with a map."
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [source-query {:database (mt/id)
                            :query    (mt/$ids
                                        {:source-table $$people
                                         :fields       [$people.longitude
                                                        $people.latitude]}),
                            :type     :query}]
          (mt/with-temp
            [:model/Collection {collection-id :id} {}
             :model/Card       card                {:table_id        (mt/id :people)
                                                    :collection_id   collection-id
                                                    :dataset_query   source-query
                                                    :result_metadata (mt/with-test-user
                                                                       :rasta
                                                                       (result-metadata-for-query
                                                                        source-query))
                                                    :type            :model}]
            (let [{:keys [dashcards] :as dashboard} (mt/with-test-user :rasta (magic/automagic-analysis card nil))]
              (ensure-single-table-sourced (mt/id :people) dashboard)
              (ensure-dashboard-sourcing card dashboard)
              ;; We should generate two cards - locations and total values
              (is (= #{(format "%s by coordinates" (:name card))
                       (format "Total %s" (:name card))}
                     (set
                      (for [{:keys [card]} dashcards
                            :let [{:keys [name]} card]
                            :when name]
                        name)))))))))))

(deftest basic-root-model-test-4
  (testing "Simple model with an aggregation and a filter should not leak filter to the upper cards"
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [source-query (mt/mbql-query products
                             {:aggregation [[:count]],
                              :breakout [$products.id]
                              :filter [:time-interval $products.created_at -30 :day]})]
          (mt/with-temp
            [:model/Collection {collection-id :id} {}
             :model/Card       card                {:table_id        (mt/id :products)
                                                    :collection_id   collection-id
                                                    :dataset_query   source-query
                                                    :result_metadata (mt/with-test-user
                                                                       :rasta
                                                                       (result-metadata-for-query
                                                                        source-query))
                                                    :type            :model}]
            (let [dashboard (mt/with-test-user :rasta (magic/automagic-analysis card nil))]
              (ensure-single-table-sourced (mt/id :products) dashboard)
              ;; Count of records
              ;; Distributions:
              ;; - Summary statistics
              ;; - Count
              ;; - Distinct count
              ;; - Null values
              (is (= 4 (->> dashboard :dashcards (filter :card) count)))
              (ensure-dashboard-sourcing card dashboard)
              ;; This ensures we don't get :filter on queries derived from a model
              (is (empty?
                   (for [{:keys [dataset_query]} (:dashcards dashboard)
                         :when (:filter dataset_query)]
                     dataset_query))))))))))

(deftest model-title-does-not-leak-abstraction-test
  (testing "The title of a model or question card should not be X model or X question, but just X."
    (mt/dataset test-data
      (mt/with-non-admin-groups-no-root-collection-perms
        (let [source-query {:database (mt/id)
                            :query    (mt/$ids
                                        {:source-table $$products
                                         :fields       [$products.category
                                                        $products.price]})
                            :type     :query}]
          (mt/with-temp
            [:model/Collection {collection-id :id} {}
             :model/Card       model-card          {:table_id        (mt/id :products)
                                                    :collection_id   collection-id
                                                    :dataset_query   source-query
                                                    :result_metadata (mt/with-test-user
                                                                       :rasta
                                                                       (result-metadata-for-query
                                                                        source-query))
                                                    :type            :model}
             :model/Card       question-card       {:table_id        (mt/id :products)
                                                    :collection_id   collection-id
                                                    :dataset_query   source-query
                                                    :result_metadata (mt/with-test-user
                                                                       :rasta
                                                                       (result-metadata-for-query
                                                                        source-query))
                                                    :type            :question}]
            (let [{model-dashboard-name :name} (mt/with-test-user :rasta (magic/automagic-analysis model-card nil))
                  {question-dashboard-name :name} (mt/with-test-user :rasta (magic/automagic-analysis question-card nil))]
              (is (false? (str/ends-with? model-dashboard-name "question")))
              (is (false? (str/ends-with? model-dashboard-name "model")))
              (is (true? (str/ends-with? model-dashboard-name (format "\"%s\"" (:name model-card)))))
              (is (false? (str/ends-with? question-dashboard-name "question")))
              (is (false? (str/ends-with? question-dashboard-name "model")))
              (is (true? (str/ends-with? question-dashboard-name (format "\"%s\"" (:name question-card))))))))))))

(deftest question-with-measure-xray-title-test
  (testing "X-Ray dashboard should properly handle questions with measures"
    (let [mp (lib-be/application-database-metadata-provider (mt/id))
          venues-table (lib.metadata/table mp (mt/id :venues))
          price-field (lib.metadata/field mp (mt/id :venues :price))
          measure-definition (-> (lib/query mp venues-table)
                                 (lib/aggregate (lib/sum price-field)))]
      (mt/with-temp [:model/Measure {measure-id :id} {:name       "Total Price"
                                                      :definition measure-definition}]
        (let [mp' (lib-be/application-database-metadata-provider (mt/id))
              measure-meta (lib.metadata/measure mp' measure-id)
              query-with-measure (-> (lib/query mp' venues-table)
                                     (lib/aggregate measure-meta))]
          (mt/with-temp [:model/Card question-card {:table_id      (mt/id :venues)
                                                    :dataset_query query-with-measure
                                                    :type          :question}]
            (let [{:keys [name dashcards]} (mt/with-test-user :rasta (magic/automagic-analysis question-card nil))
                  all-text (str name " " (pr-str dashcards))]
              (testing "Dashboard should not contain 'null' from failed measure name resolution"
                (is (not (str/includes? name "null"))))
              (testing "Dashboard content should include the measure name"
                (is (str/includes? all-text "Total Price"))))))))))

(deftest model-with-measure-xray-title-test
  (testing "X-Ray dashboard should properly handle models with measures"
    (let [mp (lib-be/application-database-metadata-provider (mt/id))
          venues-table (lib.metadata/table mp (mt/id :venues))
          price-field (lib.metadata/field mp (mt/id :venues :price))
          measure-definition (-> (lib/query mp venues-table)
                                 (lib/aggregate (lib/sum price-field)))]
      (mt/with-temp [:model/Measure {measure-id :id} {:name       "Total Price"
                                                      :definition measure-definition}]
        (let [mp' (lib-be/application-database-metadata-provider (mt/id))
              measure-meta (lib.metadata/measure mp' measure-id)
              query-with-measure (-> (lib/query mp' venues-table)
                                     (lib/aggregate measure-meta))]
          (mt/with-temp [:model/Card model-card {:table_id      (mt/id :venues)
                                                 :dataset_query query-with-measure
                                                 :type          :model}]
            (let [{:keys [name dashcards]} (mt/with-test-user :rasta (magic/automagic-analysis model-card nil))
                  all-text (str name " " (pr-str dashcards))]
              (testing "Dashboard should not contain 'null' from failed measure name resolution"
                (is (not (str/includes? name "null"))))
              (testing "Dashboard content should include the measure name"
                (is (str/includes? all-text "Total Price"))))))))))

(deftest ^:parallel model-based-automagic-dashboards-have-correct-parameter-mappings-test
  (testing "Dashcard parameter mappings have valid targets when X-raying models (#58214)"
    (mt/dataset test-data
      (mt/with-temp
        [:model/Card model-card {:table_id      (mt/id :orders)
                                 :dataset_query (mt/mbql-query orders)
                                 :type          :model}]
        (is (vector? (-> (qp.card-test/run-query-for-card model-card) :data :results_metadata :columns)))
        (let [dashboard (magic/automagic-analysis model-card nil)
              parameter-mappings (eduction (comp (keep :parameter_mappings) cat) (:dashcards dashboard))
              dimension? (mr/validator ::mbql.s/dimension)]
          (is (every? (comp dimension? :target) parameter-mappings)))))))

(deftest test-table-title-test
  (testing "Given the current automagic_dashboards/field/GenericTable.yaml template, produce the expected dashboard title"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Table {table-name :name :as table} {:name "FOO" :display_name "Foo"}]
        (is (= (format "A look at %s" (u/capitalize-en table-name))
               (:name (mt/with-test-user :rasta (magic/automagic-analysis table nil)))))))))

(deftest test-field-title-test
  (testing "Given the current automagic_dashboards/field/GenericField.yaml template, produce the expected dashboard title"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Field {field-name :name :as field} {:name "TOTAL" :display_name "Total"}]
        (is (= (format "A look at the %s fields" (u/capitalize-en field-name))
               (:name (mt/with-test-user :rasta (magic/automagic-analysis field nil)))))))))

(deftest test-segment-title-test
  (testing (str "Given the current automagic_dashboards/metric/GenericTable.yaml template (This is the default"
                " template for segments), produce the expected dashboard title")
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Segment {table-id    :table_id
                                     segment-name :name
                                     :as          segment} {:definition (mbql5-segment-definition (mt/id :venues) (mt/id :venues :price) 10)}]
        (is (= (format "A look at %s in the %s segment"
                       (u/capitalize-en (t2/select-one-fn :name :model/Table :id table-id))
                       segment-name)
               (:name (mt/with-test-user :rasta (magic/automagic-analysis segment nil)))))))))

(deftest model-with-joins-test
  ;; This model does a join of 3 tables and aliases columns.
  ;; The created dashboard should use all the data with the correct labels.
  (mt/dataset test-data
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [source-query (mt/mbql-query orders
                           {:joins        [{:fields       [[:field (mt/id :people :state) {:join-alias "People - User"}]]
                                            :source-table (mt/id :people)
                                            :condition    [:=
                                                           [:field (mt/id :orders :user_id) nil]
                                                           [:field (mt/id :people :id) {:join-alias "People - User"}]]
                                            :alias        "People - User"}
                                           {:fields       [[:field (mt/id :products :price) {:join-alias "Products"}]]
                                            :source-table (mt/id :products)
                                            :condition    [:=
                                                           [:field (mt/id :orders :product_id) nil]
                                                           [:field (mt/id :products :id) {:join-alias "Products"}]]
                                            :alias        "Products"}]
                            :fields       [$created_at]})]
        (mt/with-temp [:model/Collection {collection-id :id} {}
                       :model/Card card {:table_id        (mt/id :orders)
                                         :collection_id   collection-id
                                         :dataset_query   source-query
                                         :result_metadata (->> (mt/with-test-user :rasta (result-metadata-for-query source-query))
                                                               (map (fn [m] (update m :display_name {"Created At"            "Created At"
                                                                                                     "People - User → State" "State Where Placed"
                                                                                                     "Products → Price"      "Ordered Item Price"}))))
                                         :type            :model}]
          (let [{:keys [dashcards] :as dashboard} (mt/with-test-user :rasta (magic/automagic-analysis card nil))
                card-names (set (filter identity (map (comp :name :card) dashcards)))
                expected-oip-labels #{"Ordered Item Price over time"
                                      (format "%s by Ordered Item Price" (:name card))}
                expected-time-labels (set
                                      (map
                                       #(format "%s when %s were added" % (:name card))
                                       ["Quarters" "Months" "Days" "Hours" "Weekdays"]))
                expected-geo-labels #{(format "%s per state" (:name card))}]
            (is (= 11 (->> dashboard :dashcards (filter :card) count)))
            ;; Note that this is only true because we currently only pick up the table referenced by the :table_id field
            ;; in the Card and don't use the :result_metadata :(
            (ensure-dashboard-sourcing card dashboard)
            ;; Ensure that the renamed Products → Price field shows the new name when used
            (is (= expected-oip-labels
                   (set/intersection card-names expected-oip-labels)))
            ;; Ensure that the "created at" column was picked up, which will trigger plots over time
            (is (= expected-time-labels
                   (set/intersection card-names expected-time-labels)))
            ;; Ensure that the state field was picked up as a geographic dimension
            (is (= expected-geo-labels
                   (set/intersection card-names expected-geo-labels)))))))))

(deftest card-breakout-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp
      [:model/Collection {collection-id :id} {}
       :model/Card       {card-id :id}       {:table_id      (mt/id :venues)
                                              :collection_id collection-id
                                              :dataset_query {:query    {:aggregation  [[:count]]
                                                                         :breakout     [[:field (mt/id :venues :category_id) nil]]
                                                                         :source-table (mt/id :venues)}
                                                              :type     :query
                                                              :database (mt/id)}}]
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
          (test-automagic-analysis (t2/select-one :model/Card :id card-id) 17))))))

(deftest figure-out-table-id-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Card {card-id :id} {:table_id      nil
                                              :collection_id collection-id
                                              :dataset_query {:native   {:query "select * from users"}
                                                              :type     :native
                                                              :database (mt/id)}}]
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
          (test-automagic-analysis (t2/select-one :model/Card :id card-id) 2))))))

(deftest card-cell-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Card {card-id :id} {:table_id      (mt/id :venues)
                                              :collection_id collection-id
                                              :dataset_query {:query    {:filter       [:> [:field (mt/id :venues :price) nil] 10]
                                                                         :source-table (mt/id :venues)}
                                                              :type     :query
                                                              :database (mt/id)}}]
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
          (-> (t2/select-one :model/Card :id card-id)
              (test-automagic-analysis [:= [:field (mt/id :venues :category_id) nil] 2] 7)))))))

(deftest cell-query-is-applied-test
  (testing "Ensure that the cell query is applied to every card in the resulting dashboard"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {collection-id :id} {}
                     :model/Card {card-id :id} {:table_id      (mt/id :venues)
                                                :collection_id collection-id
                                                :dataset_query {:query    {:filter       [:> [:field (mt/id :venues :price) nil] 10]
                                                                           :source-table (mt/id :venues)}
                                                                :type     :query
                                                                :database (mt/id)}}]
        (let [entity     (t2/select-one :model/Card :id card-id)
              cell-query (automagic-dashboards.test/mbql5-cell-query [:= [:field (mt/id :venues :category_id) nil] 2])]
          (mt/with-test-user :rasta
            (automagic-dashboards.test/with-rollback-only-transaction
              (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id) =
              (let [dashcards (:dashcards (magic/automagic-analysis entity {:cell-query cell-query :show :all}))]
                (is (= ["# Summary"
                        "Total Venues"
                        "Distinct Category ID"
                        "# Where these Venues are"
                        "Venues by coordinates"
                        "# How these Venues are distributed"
                        "Venues per Price"]
                       (map (some-fn (comp :name :card) (comp :text :visualization_settings)) dashcards)))
                (let [all-dashcard-filters (keep #(some-> %
                                                          (get-in [:card :dataset_query])
                                                          not-empty
                                                          lib/filters)
                                                 dashcards)]
                  (is (=? [[[:> {} [:field {:base-type :type/Integer} (mt/id :venues :price)] 10]
                            [:= {} [:field {} (mt/id :venues :category_id)] 2]]
                           [[:> {} [:field {:base-type :type/Integer} (mt/id :venues :price)] 10]
                            [:= {} [:field {} (mt/id :venues :category_id)] 2]]
                           [[:> {} [:field {:base-type :type/Integer} (mt/id :venues :price)] 10]
                            [:= {} [:field {} (mt/id :venues :category_id)] 2]]
                           [[:> {} [:field {:base-type :type/Integer} (mt/id :venues :price)] 10]
                            [:= {} [:field {} (mt/id :venues :category_id)] 2]]]
                          all-dashcard-filters)))))))))))

(deftest complicated-card-cell-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Card {card-id :id} {:table_id      (mt/id :venues)
                                              :collection_id collection-id
                                              :dataset_query {:query    {:filter       [:> [:field (mt/id :venues :price) nil] 10]
                                                                         :source-table (mt/id :venues)}
                                                              :type     :query
                                                              :database (mt/id)}}]
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
          (-> (t2/select-one :model/Card :id card-id)
              (test-automagic-analysis [:= [:field (mt/id :venues :category_id) nil] 2] 7)))))))

(deftest ^:parallel adhoc-filter-test
  (mt/with-test-user :rasta
    (automagic-dashboards.test/with-rollback-only-transaction
      (let [q (api.automagic-dashboards/adhoc-query-instance {:query {:filter [:> [:field (mt/id :venues :price) nil] 10]
                                                                      :source-table (mt/id :venues)}
                                                              :type :query
                                                              :database (mt/id)})]
        (test-automagic-analysis q 7)))))

(deftest ^:parallel adhoc-count-test
  (mt/with-test-user :rasta
    (automagic-dashboards.test/with-rollback-only-transaction
      (let [q (api.automagic-dashboards/adhoc-query-instance {:query {:aggregation [[:count]]
                                                                      :breakout [[:field (mt/id :venues :category_id) nil]]
                                                                      :source-table (mt/id :venues)}
                                                              :type :query
                                                              :database (mt/id)})]
        (test-automagic-analysis q 17)))))

(deftest ^:parallel adhoc-fk-breakout-test
  (mt/with-test-user :rasta
    (automagic-dashboards.test/with-rollback-only-transaction
      (let [q (api.automagic-dashboards/adhoc-query-instance {:query {:aggregation [[:count]]
                                                                      :breakout [[:field (mt/id :venues :category_id) {:source-field (mt/id :checkins)}]]
                                                                      :source-table (mt/id :checkins)}
                                                              :type :query
                                                              :database (mt/id)})]
        (test-automagic-analysis q 9)))))

(deftest ^:parallel adhoc-filter-cell-test
  (mt/with-test-user :rasta
    (automagic-dashboards.test/with-rollback-only-transaction
      (let [q (api.automagic-dashboards/adhoc-query-instance {:query {:filter [:> [:field (mt/id :venues :price) nil] 10]
                                                                      :source-table (mt/id :venues)}
                                                              :type :query
                                                              :database (mt/id)})]
        (test-automagic-analysis q [:= [:field (mt/id :venues :category_id) nil] 2] 7)))))

(deftest ^:parallel join-splicing-test
  (mt/with-test-user :rasta
    (automagic-dashboards.test/with-rollback-only-transaction
      (let [join-vec    [{:source-table (mt/id :categories)
                          :condition    [:= [:field (mt/id :categories :id) nil] 1]
                          :strategy     :left-join
                          :alias        "Dealios"}]
            q           (api.automagic-dashboards/adhoc-query-instance {:query    {:source-table (mt/id :venues)
                                                                                   :joins        join-vec
                                                                                   :aggregation  [[:sum [:field (mt/id :categories :id) {:join-alias "Dealios"}]]]}
                                                                        :type     :query
                                                                        :database (mt/id)})
            res         (magic/automagic-analysis q {})
            cards       (vec (:dashcards res))
            join-member (lib/joins (get-in cards [2 :card :dataset_query]))]
        (is (=? [{:strategy   :left-join
                  :alias      "Dealios"
                  :conditions [[:= {} [:field {} (mt/id :categories :id)] 1]]
                  :lib/type   :mbql/join
                  :stages     [{:lib/type :mbql.stage/mbql, :source-table (mt/id :categories)}]}]
                join-member))))))

;;; ------------------- /candidates -------------------

(deftest candidates-test
  (testing "/candidates"
    (testing "should work with the normal test-data DB"
      (mt/with-test-user :rasta
        (mt/with-full-data-perms-for-all-users!
          (is (malli= [:cat
                       [:map
                        [:tables [:sequential {:min 8, :max 8} :any]]]
                       [:* :any]]
                      (magic/candidate-tables (mt/db)))))))))

(deftest ^:parallel candidates-test-2
  (testing "/candidates"
    (testing "should work with unanalyzed tables"
      (mt/with-test-user :rasta
        (mt/with-temp [:model/Database {db-id :id} {}
                       :model/Table    {table-id :id} {:db_id db-id}
                       :model/Field    _ {:table_id table-id}
                       :model/Field    _ {:table_id table-id}]
          (is (=? [{:tables [{:table {:id table-id}}]}]
                  (magic/candidate-tables (t2/select-one :model/Database :id db-id)))))))))

(deftest call-count-test
  (testing "finding the candidate Tables of a Database takes the same number of queries for 2 Tables and for 6"
    (mt/with-temp [:model/Database database {}]
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (let [counted (fn [n]
                          (let [table-ids (t2/insert-returning-pks! :model/Table
                                                                    (for [i (range n)]
                                                                      (assoc (mt/with-temp-defaults :model/Table)
                                                                             :db_id (:id database)
                                                                             :name (str "T" n "_" i))))]
                            (t2/insert! :model/Field (for [table-id table-ids
                                                           field-name ["A" "B"]]
                                                       (assoc (mt/with-temp-defaults :model/Field)
                                                              :table_id table-id
                                                              :name field-name)))
                            (t2/with-call-count [call-count]
                              (let [candidates (magic/candidate-tables database)]
                                [(count (mapcat :tables candidates)) (call-count)]))))
                _                          (counted 1)
                [small-tables small-calls] (counted 2)
                [large-tables large-calls] (counted 6)]
            (is (= [3 9] [small-tables large-tables]))
            (is (= small-calls large-calls))))))))

(deftest ^:parallel empty-table-test
  (testing "candidate-tables should work with an empty Table (no Fields)"
    (mt/with-temp [:model/Database db {}
                   :model/Table    _  {:db_id (:id db)}]
      (mt/with-test-user :rasta
        (is (= []
               (magic/candidate-tables db)))))))

(deftest enhance-table-stats-test
  (mt/with-temp [:model/Database {db-id :id} {}
                 :model/Table    {table-id :id} {:db_id db-id}
                 :model/Field    _ {:table_id table-id :semantic_type :type/PK}
                 :model/Field    _ {:table_id table-id}]
    (mt/with-test-user :rasta
      (automagic-dashboards.test/with-rollback-only-transaction
        (is (partial= {:list-like?  true
                       :num-fields 2}
                      (-> (#'magic/load-tables-with-enhanced-table-stats db-id nil)
                          first)))))))

(deftest enhance-table-stats-honors-user-set-semantic-type-test
  (testing "load-tables-with-enhanced-table-stats honors a user-set semantic_type that differs from the sync value"
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Table    {table-id :id} {:db_id db-id}
                   :model/Field    {pk-id :id}    {:table_id table-id}
                   :model/Field    _              {:table_id table-id}]
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (testing "sanity check: neither Field is a PK by sync, so the Table isn't list-like"
            (is (partial= {:list-like? false, :num-fields 2}
                          (-> (#'magic/load-tables-with-enhanced-table-stats db-id nil)
                              first))))
          (field-user-settings/upsert-field-user-settings! {:id pk-id} {:semantic_type :type/PK})
          (is (partial= {:list-like? true, :num-fields 2}
                        (-> (#'magic/load-tables-with-enhanced-table-stats db-id nil)
                            first))))))))

(deftest enhance-table-stats-fk-test
  (mt/with-temp [:model/Database {db-id :id}    {}
                 :model/Table    {table-id :id} {:db_id db-id}
                 :model/Field    _              {:table_id table-id :semantic_type :type/PK}
                 :model/Field    _              {:table_id table-id :semantic_type :type/FK}
                 :model/Field    _              {:table_id table-id :semantic_type :type/FK}]
    (mt/with-test-user :rasta
      (automagic-dashboards.test/with-rollback-only-transaction
        (testing "filters out link-tables"
          (is (empty?
               (#'magic/load-tables-with-enhanced-table-stats db-id nil))))))))

;;; ------------------- Definition overloading -------------------

(deftest ^:parallel most-specific-definition-test
  (testing "Identity"
    (is (= :d1
           (-> [{:d1 {:field_type [:type/Category] :score 100}}]
               (#'interesting/most-specific-matched-dimension)
               first
               key)))))

(deftest ^:parallel ancestors-definition-test
  (testing "Base case: more ancestors"
    (is (= :d2
           (-> [{:d1 {:field_type [:type/Category] :score 100}}
                {:d2 {:field_type [:type/State] :score 100}}]
               (#'interesting/most-specific-matched-dimension)
               first
               key)))))

(deftest ^:parallel definition-tiebreak-test
  (testing "Break ties based on the number of additional filters"
    (is (= :d3
           (-> [{:d1 {:field_type [:type/Category] :score 100}}
                {:d2 {:field_type [:type/State] :score 100}}
                {:d3 {:field_type [:type/State]
                      :named      "foo"
                      :score      100}}]
               (#'interesting/most-specific-matched-dimension)
               first
               key)))))

(deftest ^:parallel definition-tiebreak-score-test
  (testing "Break ties on score"
    (is (= :d2
           (-> [{:d1 {:field_type [:type/Category] :score 100}}
                {:d2 {:field_type [:type/State] :score 100}}
                {:d3 {:field_type [:type/State] :score 90}}]
               (#'interesting/most-specific-matched-dimension)
               first
               key)))))

(deftest ^:parallel definition-tiebreak-precedence-test
  (testing "Number of additional filters has precedence over score"
    (is (= :d3
           (-> [{:d1 {:field_type [:type/Category] :score 100}}
                {:d2 {:field_type [:type/State] :score 100}}
                {:d3 {:field_type [:type/State]
                      :named      "foo"
                      :score      0}}]
               (#'interesting/most-specific-matched-dimension)
               first
               key)))))

;;; -------------------- Filters --------------------

(deftest ^:parallel most-specific-definition-inner-shape-test
  (testing "Ensure we have examples to understand the shape returned from most-specific-definition"
    (mt/dataset test-data
      (testing ""
        (testing "A table with a more specific entity-type will match to more specific binding definitions."
          (let [table (t2/select-one :model/Table :id (mt/id :people))
                {{:keys [entity_type]} :source :as root} (#'magic/->root table)
                base-context       (#'magic/make-base-context root)
                dimensions         [{"Loc" {:field_type [:type/Location], :score 60}}
                                    {"GenericNumber" {:field_type [:type/Number], :score 70}}
                                    {"GenericNumber" {:field_type [:entity/GenericTable :type/Number], :score 80}}
                                    {"GenericNumber" {:field_type [:entity/UserTable :type/Number], :score 85}}
                                    {"Lat" {:field_type [:type/Latitude], :score 90}}
                                    {"Lat" {:field_type [:entity/GenericTable :type/Latitude], :score 100}}
                                    {"Lat" {:field_type [:entity/UserTable :type/Latitude], :score 100}}]
                candidate-bindings (#'interesting/candidate-bindings base-context dimensions)]
            (testing "For a model, the entity_type is :entity/UserTable"
              (is (= :entity/UserTable entity_type)))
            (testing "A table of type :entity/UserTable will match on all 6 of the above dimension definitions."
              (is (= (count dimensions)
                     (-> (mt/id :people :latitude)
                         candidate-bindings
                         count))))
            (testing "The return shape of most-specific-definition a single dimension containing a matches vector
                        that contains a single field. Recall from candidate-binding-inner-shape-test that each
                        most-most-specific-definition call ensures every field is bound to at most one dimension
                        definition. The sequence of all most-specific-definition may have multiple of the same dimension
                        name, however. Example:

                        [{\"Lat\" {:matches [latitude field]}}
                         ;; Note - test does not have a Lon specified
                         {\"GenericNumber\" {:matches [longitude field]}}
                         ;; Both of these have higher semantic types than Loc, so match on :type/Loc since no
                         ;; dimension definitions are more specific
                         {\"Loc\" {:matches [state field]}}
                         {\"Loc\" {:matches [city field]}}]
                        "
              (testing "Latitude is very specific so binds to Lat"
                (is (=?
                     (-> (peek dimensions)
                         (update-vals (fn [v] (assoc v :matches [{:id (mt/id :people :latitude)}]))))
                     (-> (mt/id :people :latitude)
                         candidate-bindings
                         (#'interesting/most-specific-matched-dimension)))))
              (testing "Longitude binds to GenericNumber since there is no more specific Lon dimension definition."
                (is (=?
                     (-> {"GenericNumber" {:field_type [:entity/UserTable :type/Number], :score 85}}
                         (update-vals (fn [v] (assoc v :matches [{:id (mt/id :people :longitude)}]))))
                     (-> (mt/id :people :longitude)
                         candidate-bindings
                         (#'interesting/most-specific-matched-dimension)))))
              (testing "City and State both have semantic types that descend from type/Location"
                (is (=?
                     (-> {"Loc" {:field_type [:type/Location], :score 60}}
                         (update-vals (fn [v] (assoc v :matches [{:id (mt/id :people :city)}]))))
                     (-> (mt/id :people :city)
                         candidate-bindings
                         (#'interesting/most-specific-matched-dimension))))
                (is (=?
                     (-> {"Loc" {:field_type [:type/Location], :score 60}}
                         (update-vals (fn [v] (assoc v :matches [{:id (mt/id :people :state)}]))))
                     (-> (mt/id :people :state)
                         candidate-bindings
                         (#'interesting/most-specific-matched-dimension)))))
              (testing "Although type/ZipCode exists, in this table that classification wasn't made, so Zip doesn't
                          bind to anything since there isn't a more generic dimension definition to bind to."
                (is (nil? (-> (mt/id :people :zip)
                              candidate-bindings
                              (#'interesting/most-specific-matched-dimension))))))))))))

(deftest ^:parallel bind-dimensions-inner-shape-test
  (testing "Ensure we have examples to understand the shape returned from bind-dimensions"
    (mt/dataset test-data
      (testing "Clearly demonstrate the mechanism of full dimension binding"
        (let [table (t2/select-one :model/Table :id (mt/id :people))
              {{:keys [entity_type]} :source :as root} (#'magic/->root table)
              base-context     (#'magic/make-base-context root)
              dimensions       [{"Loc" {:field_type [:type/Location], :score 60}}
                                {"GenericNumber" {:field_type [:type/Number], :score 70}}
                                {"GenericNumber" {:field_type [:entity/GenericTable :type/Number], :score 80}}
                                {"GenericNumber" {:field_type [:entity/UserTable :type/Number], :score 85}}
                                {"Lat" {:field_type [:type/Latitude], :score 90}}
                                {"Lat" {:field_type [:entity/GenericTable :type/Latitude], :score 100}}
                                {"Lat" {:field_type [:entity/UserTable :type/Latitude], :score 100}}]
              bound-dimensions (#'interesting/find-dimensions base-context dimensions)]
          (testing "For a model, the entity_type is :entity/UserTable"
            (is (= :entity/UserTable entity_type)))
          (testing "The return shape of bound dimensions is a map of bound dimensions (those that are used from the
                      dimension definitions) to their own definitions with the addition of a `:matches` vector
                      containing the fields that most closely match this particular dimension definition."
            (is (=?
                 {"Lat"           {:field_type [:entity/UserTable :type/Latitude]
                                   :matches [{:id (mt/id :people :latitude)}]
                                   :score 100}
                  "GenericNumber" {:field_type [:entity/UserTable :type/Number]
                                   :matches [{:id (mt/id :people :longitude)}]
                                   :score 85}
                  "Loc"           {:field_type [:type/Location]
                                   :matches    (sort-by :id [{:id (mt/id :people :state)}
                                                             {:id (mt/id :people :city)}])
                                   :score      60}}
                 (update-in bound-dimensions ["Loc" :matches] (partial sort-by :id))))))))))

(deftest ^:parallel binding-functions-with-all-same-names-and-types-test
  (testing "Ensure expected behavior when multiple columns alias to the same base column and display metadata uses the
            same name for all columns."
    (mt/dataset test-data
      (let [source-query {:native   {:query "SELECT LATITUDE AS L1, LATITUDE AS L2, LATITUDE AS L3 FROM PEOPLE;"}
                          :type     :native
                          :database (mt/id)}]
        (mt/with-temp [:model/Card card (-> (mt/card-with-source-metadata-for-query source-query)
                                            (assoc :table_id nil)
                                            (update :result_metadata (fn [metadata]
                                                                       (mapv #(assoc %
                                                                                     :display_name "Frooby"
                                                                                     :semantic_type :type/Latitude)
                                                                             metadata))))]
          (let [{{:keys [entity_type]} :source :as root} (#'magic/->root card)
                base-context        (#'magic/make-base-context root)
                dimensions          [{"Loc" {:field_type [:type/Location], :score 60}}
                                     {"GenericNumber" {:field_type [:type/Number], :score 70}}
                                     {"GenericNumber" {:field_type [:entity/GenericTable :type/Number], :score 80}}
                                     {"GenericNumber" {:field_type [:entity/UserTable :type/Number], :score 85}}
                                     {"Lat" {:field_type [:type/Latitude], :score 90}}
                                     {"Lat" {:field_type [:entity/GenericTable :type/Latitude], :score 100}}
                                     {"Lat" {:field_type [:entity/UserTable :type/Latitude], :score 100}}]
                ;; These will be matched in our tests since this is a generic table entity.
                bindable-dimensions (remove
                                     #(-> % vals first :field_type first #{:entity/UserTable})
                                     dimensions)
                candidate-bindings  (#'interesting/candidate-bindings base-context dimensions)
                bound-dimensions    (#'interesting/find-dimensions base-context dimensions)]
            (testing "For a plain native query (even on a specialized table), the entity_type is :entity/GenericTable"
              (is (= :entity/GenericTable entity_type)))
            (testing "candidate bindings are a map of field identifier (id or name) to dimension matches."
              (is (= #{"L1" "L2" "L3"} (set (keys candidate-bindings)))))
            (testing "Everything except for the specialized :entity/GenericTable definitions are candidates.
                                  Note that this is a map of field id -> vector of passing candidate bindings with
                                  the keyed field added to the dimension as a `:matches` vector with just that field.

                                  Also note that the actual field names and display name are not used in candidate
                                   selection. Ultimately, the filtering was based on entity_type and semantic_type."
              (is (=?
                   (let [add-matches (fn [col-name]
                                       (map
                                        (fn [bd]
                                          (update-vals
                                           bd
                                           (fn [v]
                                             (assoc v
                                                    :matches [{:name col-name :display_name "Frooby"}]))))
                                        bindable-dimensions))]
                     {"L1" (add-matches "L1")
                      "L2" (add-matches "L2")
                      "L3" (add-matches "L3")})
                   candidate-bindings)))
            (testing "Despite binding to 5 potential dimension bindings, all 3 query fields end up binding
                                  to latitude."
              (is (= ["Lat"] (keys bound-dimensions))))
            (testing "Finally, after the candidates are scored and sorted, all 3 latitude fields end up
                                  being bound to the Lat dimension."
              (is (=? {"Lat" {:field_type [:entity/GenericTable :type/Latitude]
                              :score      100
                              :matches    [{:name "L1" :display_name "Frooby"}
                                           {:name "L2" :display_name "Frooby"}
                                           {:name "L3" :display_name "Frooby"}]}}
                      bound-dimensions)))))))))

;;; -------------------- Ensure generation of subcards via related (includes indepth, drilldown) --------------------

(deftest ^:parallel related-card-generation-test
  (testing "Ensure that the `related` function is called and the right cards are created."
    (mt/with-test-user :rasta
      (mt/dataset test-data
        (let [{table-id :id :as table} (t2/select-one :model/Table :id (mt/id :orders))
              {:keys [related]} (magic/automagic-analysis table {:show :all})]
          (is (=? {:zoom-in [{:url         (format "/auto/dashboard/field/%s" (mt/id :people :created_at))
                              :title       "Created At fields"
                              :description "How People are distributed across this time field, and if it has any seasonal patterns."}
                             {:title       "Orders over time"
                              :description "Whether or not there are any patterns to when they happen."
                              :url         (format "/auto/dashboard/table/%s/rule/TransactionTable/Seasonality" table-id)}
                             {:title       "Orders per product"
                              :description "How different products are performing."
                              :url         (format "/auto/dashboard/table/%s/rule/TransactionTable/ByProduct" table-id)}
                             {:title       "Orders per source"
                              :description "Where most traffic is coming from."
                              :url         (format "/auto/dashboard/table/%s/rule/TransactionTable/BySource" table-id)}
                             {:title       "Orders per state"
                              :description "Which US states are bringing you the most business."
                              :url         (format "/auto/dashboard/table/%s/rule/TransactionTable/ByState" table-id)}
                             {:url         (format "/auto/dashboard/field/%s" (mt/id :people :source))
                              :title       "Source fields"
                              :description "A look at People across Source fields, and how it changes over time."}]
                   :related [{:url         (format "/auto/dashboard/table/%s" (mt/id :people)),
                              :title       "People"
                              :description "An exploration of your users to get you started."}
                             {:url         (format "/auto/dashboard/table/%s" (mt/id :products))
                              :title       "Products"
                              :description "An overview of Products and how it's distributed across time, place, and categories."}]}
                  (-> related
                      (update :zoom-in (comp vec (partial sort-by :title)))
                      (update :related (comp vec (partial sort-by :title)))))))))))

(deftest ^:parallel singular-cell-dimensions-test
  (testing "Find the cell dimensions for a cell query"
    (is (= #{1 2 "TOTAL"}
           (#'magic/singular-cell-dimension-field-ids
            {:database   1
             :cell-query (automagic-dashboards.test/mbql5-cell-query
                          [:and
                           [:= [:field 1 nil] 5]
                           [:= [:field 2 nil] 6]
                           [:= [:field "TOTAL" {:base-type :type/Number}] 7]])})))))

(deftest ^:parallel adhoc-query-with-explicit-joins-14793-test
  (testing "A verification of the fix for https://github.com/metabase/metabase/issues/14793,
            X-rays fails on explicit joins, when metric is for the joined table"
    (mt/dataset test-data
      (mt/with-test-user :rasta
        (automagic-dashboards.test/with-rollback-only-transaction
          (let [query-with-joins {:database   (mt/id)
                                  :type       :query
                                  :query      {:source-table (mt/id :reviews)
                                               :joins        [{:strategy     :left-join
                                                               :alias        "Products"
                                                               :condition    [:=
                                                                              [:field (mt/id :reviews :product_id)
                                                                               {:base-type :type/Integer}]
                                                                              [:field (mt/id :products :id)
                                                                               {:base-type :type/BigInteger :join-alias "Products"}]]
                                                               :source-table (mt/id :products)}]
                                               :aggregation  [[:sum [:field (mt/id :products :price)
                                                                     {:base-type :type/Float :join-alias "Products"}]]]
                                               :breakout     [[:field (mt/id :reviews :created_at)
                                                               {:base-type :type/DateTime :temporal-unit :year}]]
                                               ;; The filter is what is added with the "Click any point and select X-Ray" stage of the bug repro
                                               :filter       [:= [:field (mt/id :reviews :created_at)
                                                                  {:base-type :type/DateTime :temporal-unit :year}]
                                                              "2018"]}
                                  :parameters []}
                q                (api.automagic-dashboards/adhoc-query-instance query-with-joins)
                section-headings (->> (magic/automagic-analysis q {:show :all})
                                      :dashcards
                                      (keep (comp :text :visualization_settings))
                                      set)
                expected-section "## How this metric is distributed across different numbers"]
            (testing "A dashboard is produced -- prior to the bug fix, this would not produce a dashboard"
              (is (some? section-headings)))
            (testing "An expectation check -- this dashboard should produce this group heading"
              (is (contains? section-headings expected-section)))))))))

(deftest ^:parallel compare-to-the-rest-25278+32557-test
  (testing "Ensure valid queries are generated for an automatic comparison dashboard (fixes 25278 & 32557)"
    (mt/dataset test-data
      (mt/with-test-user :crowberto
        (let [left                 (api.automagic-dashboards/adhoc-query-instance
                                    (mt/mbql-query orders
                                      {:joins [{:strategy     :left-join
                                                :alias        "Products"
                                                :condition    [:= $product_id &Products.products.id]
                                                :source-table $$products}]
                                       :aggregation  [[:avg $tax]]
                                       :breakout     [&Products.products.title]}))
              right                (t2/select-one :model/Table :id (mt/id :orders))
              cell-query           (automagic-dashboards.test/mbql5-cell-query
                                    [:= [:field (mt/id :products :title)
                                         {:base-type :type/Text :join-alias "Products"}]
                                     "Intelligent Granite Hat"])
              dashboard            (magic/automagic-analysis left {:show         nil
                                                                   :query-filter nil
                                                                   :comparison?  true})
              comparison-dashboard (comparison/comparison-dashboard dashboard left right {:left {:cell-query cell-query}})
              sample-card-title "Average of Tax per state"
              [{base-query :dataset_query :as card-without-cell-query}
               {filtered-query :dataset_query :as card-with-cell-query}] (->> comparison-dashboard
                                                                              :dashcards
                                                                              (filter (comp #{sample-card-title} :name :card))
                                                                              (map :card))]
          (testing "Comparison cards exist"
            (is (some? card-with-cell-query))
            (is (some? card-without-cell-query)))
          (testing "The cell-query exists in only one of the cards"
            (is (nil? (get-in base-query [:query :filter])))
            (is (=? [[:=
                      {}
                      [:field {:base-type :type/Text, :join-alias "Products"} (mt/id :products :title)]
                      "Intelligent Granite Hat"]]
                    (lib/filters filtered-query))))
          (testing "Join aliases exist in the queries"
            ;; The reason issues 25278 & 32557 would blow up is the lack of join aliases.
            (is (= ["Products"] (map :alias (lib/joins base-query))))
            (is (= ["Products"] (map :alias (lib/joins filtered-query)))))
          (testing "Card queries are both executable and produce different results"
            ;; Note that issues 25278 & 32557 would blow up on the filtered queries.
            (let [base-data           (get-in (qp/process-query base-query) [:data :rows])
                  filtered-data       (get-in (qp/process-query filtered-query) [:data :rows])]
              (is (some? base-data))
              (is (some? filtered-data))
              (is (not= base-data filtered-data)))))))))

(deftest ^:parallel compare-to-the-rest-with-expression-16680-test
  (testing "Ensure a valid comparison dashboard is generated with custom expressions (fixes 16680)"
    (mt/dataset test-data
      (mt/with-test-user :crowberto
        (let [left                 (api.automagic-dashboards/adhoc-query-instance
                                    {:database (mt/id)
                                     :type     :query
                                     :query
                                     {:source-table (mt/id :orders)
                                      :expressions  {"TestColumn" [:+ 1 1]}
                                      :aggregation  [[:count]]
                                      :breakout     [[:expression "TestColumn"]
                                                     [:field (mt/id :orders :created_at)
                                                      {:temporal-unit :month}]]}})
              right                (t2/select-one :model/Table :id (mt/id :orders))
              cell-query           (automagic-dashboards.test/mbql5-cell-query
                                    [:and
                                     [:= [:expression "TestColumn"] 2]
                                     [:= [:field (mt/id :orders :created_at)
                                          {:temporal-unit :month}]
                                      "2019-02-01T00:00:00Z"]])
              dashboard            (magic/automagic-analysis left {:show         nil
                                                                   :query-filter nil
                                                                   :comparison?  true})
              {:keys [dashcards]} (comparison/comparison-dashboard dashboard left right {:left {:cell-query cell-query}})
              ;; Select a few cards to compare -- there are many more but we're just going to sample
              distinct-values-card-label "Distinct values"
              [{base-query :dataset_query :as card-without-cell-query}
               {filtered-query :dataset_query :as card-with-cell-query}] (->> dashcards
                                                                              (filter (comp #{distinct-values-card-label} :name :card))
                                                                              (map :card))

              series-card-label    "Number of Orders per day of the week (Number of Orders where TestColumn is 2 and Created At is in February 2019)"
              {[{series-dataset-query :dataset_query}] :series
               {card-dataset-query :dataset_query}     :card
               :as                                     series-card} (some
                                                                     (fn [{{card-name :name} :card :as dashcard}]
                                                                       (when (= series-card-label card-name)
                                                                         dashcard))
                                                                     dashcards)]
          (testing "Comparisons that exist on two cards"
            (testing "Comparison cards exist"
              (is (some? card-with-cell-query))
              (is (some? card-without-cell-query)))
            (testing "The cell-query exists in only one of the cards"
              (is (empty? (lib/filters base-query)))
              (is (=? [[:and {}
                        [:= {} [:expression {} "TestColumn"] 2]
                        [:= {}
                         [:field {:temporal-unit :month} (mt/id :orders :created_at)]
                         "2019-02-01T00:00:00Z"]]]
                      (lib/filters filtered-query))))
            (testing "Expressions exist in the queries"
              (is (=? [[:+ {:lib/expression-name "TestColumn"} 1 1]] (lib/expressions base-query)))
              (is (=? [[:+ {:lib/expression-name "TestColumn"} 1 1]] (lib/expressions filtered-query))))
            (testing "Card queries are both executable and produce different results"
              (let [base-data     (get-in (qp/process-query base-query) [:data :rows])
                    filtered-data (get-in (qp/process-query filtered-query) [:data :rows])]
                (is (some? base-data))
                (is (some? filtered-data))
                (is (not= base-data filtered-data)))))
          (testing "Comparisons that exist on the same card"
            (testing "Both series (original and comparison) are present on the same chart"
              (is (= ["Number of Orders per day of the week (Number of Orders where TestColumn is 2 and Created At is in February 2019)"
                      "Number of Orders per day of the week (All Orders)"]
                     (get-in series-card [:visualization_settings :graph.series_labels]))))
            (testing "Both the series and card datasets are present and queryable"
              (is (some? series-dataset-query))
              (is (= 7 (:row_count (qp/process-query series-dataset-query))))
              (is (some? card-dataset-query))
              (is (= 7 (:row_count (qp/process-query card-dataset-query)))))))))))

(deftest ^:parallel preserve-entity-element-test
  (testing "Join preservation scenarios: merge, empty expressions, no expressions, no card"
    (is (= [[{:alias "Orders"}
             {:alias "Products"}]
            [{:alias "Products"}]
            [{:alias "Products"}]
            nil]
           (->>
            (#'magic/preserve-joins
             {:dashcards [{:card {:dataset_query (-> (lib/query meta/metadata-provider (meta/table-metadata :reviews))
                                                     (lib/join (-> (lib/join-clause (meta/table-metadata :orders))
                                                                   (lib/with-join-conditions [(lib/= (meta/field-metadata :reviews :id)
                                                                                                     (meta/field-metadata :orders :id))]))))}}
                          {:card {:dataset_query (lib/query meta/metadata-provider (meta/table-metadata :reviews))}}
                          {:card {:dataset_query (lib/query meta/metadata-provider (meta/table-metadata :reviews))}}
                          {}]}
             {:dataset_query (-> (lib/query meta/metadata-provider (meta/table-metadata :orders))
                                 (lib/join (meta/table-metadata :products)))})
            :dashcards
            (mapv (fn [dashcard]
                    (some-> dashcard :card :dataset_query not-empty lib/joins (->> (map #(select-keys % [:strategy :alias])))))))))))

(deftest ^:parallel preserve-entity-element-test-2
  (testing "Expression preservation scenarios: merge, empty expressions, no expressions, no card"
    (is (=? [[[:- {:lib/expression-name "Existing"} 1 1]
              [:+ {:lib/expression-name "TestColumn"} 1 1]]
             [[:+ {:lib/expression-name "TestColumn"} 1 1]]
             [[:+ {:lib/expression-name "TestColumn"} 1 1]]
             nil]
            (->>
             (#'magic/preserve-expressions
              {:dashcards [{:card {:dataset_query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                                                      (lib/expression "Existing" (lib/- 1 1)))}}
                           {:card {:dataset_query (lib/query meta/metadata-provider (meta/table-metadata :venues))}}
                           {:card {:dataset_query (lib/query meta/metadata-provider (meta/table-metadata :venues))}}
                           {}]}
              {:dataset_query (-> (lib/query meta/metadata-provider (meta/table-metadata :venues))
                                  (lib/expression "TestColumn" (lib/+ 1 1)))})
             :dashcards
             (mapv #(some-> % :card :dataset_query not-empty lib/expressions)))))))

(deftest ^:parallel compare-to-the-rest-15655-test
  (testing "Questions based on native questions should produce a valid dashboard. (#15655)"
    (let [native-query {:native   {:query "select * from people limit 1"}
                        :type     :native
                        :database (mt/id)}]
      (mt/with-temp
        [:model/Card {native-card-id :id :as native-card} (merge (mt/card-with-source-metadata-for-query native-query)
                                                                 {:table_id        nil
                                                                  :name            "15655"})
         ;; a wrong table_id used to be part of this repro (set by the FE, see #15655); table_id is now always
         ;; derived from the query, so this card gets table_id nil (its source is a native card)
         :model/Card card {:table_id      nil
                           :dataset_query {:query    {:source-table (format "card__%s" native-card-id)
                                                      :aggregation  [[:count]]
                                                      :breakout     [[:field "SOURCE" {:base-type :type/Text}]]}
                                           :type     :query
                                           :database (mt/id)}}]
        (let [{:keys [description dashcards] :as dashboard} (magic/automagic-analysis card {})]
          (testing "Questions based on native queries produce a dashboard"
            (is (= "A closer look at the metrics and dimensions used in this saved question."
                   description))
            (is (set/subset?
                 #{{:group-name "## The number of 15655 over time", :card-name nil}
                   {:group-name nil, :card-name "Over time"}
                   {:group-name nil, :card-name "Number of 15655 per day of the week"}
                   {:group-name "## How this metric is distributed across different categories", :card-name nil}
                   {:group-name nil, :card-name "Number of 15655 per NAME over time"}
                   {:group-name nil, :card-name "Number of 15655 per CITY over time"}}
                 (set (map (fn [dashcard]
                             {:group-name (get-in dashcard [:visualization_settings :text])
                              :card-name  (get-in dashcard [:card :name])})
                           dashcards)))))
          (let [cell-query (automagic-dashboards.test/mbql5-cell-query
                            ["=" ["field" "SOURCE" {:base-type "type/Text"}] "Affiliate"])
                {comparison-description :description
                 comparison-dashcards   :dashcards
                 transient_name         :transient_name} (comparison/comparison-dashboard
                                                          dashboard
                                                          card
                                                          native-card
                                                          {:left {:cell-query cell-query}})]
            (testing "Questions based on native queries produce a comparable dashboard"
              (is (= "Comparison of Number of 15655 where SOURCE is Affiliate and \"15655\", all 15655"
                     transient_name))
              (is (= "Automatically generated comparison dashboard comparing Number of 15655 where SOURCE is Affiliate and \"15655\", all 15655"
                     comparison-description))
              (is (= [{:group-name nil, :card-name "SOURCE by CITY"}
                      {:group-name nil, :card-name "SOURCE by CITY"}
                      {:group-name nil, :card-name "SOURCE by NAME"}
                      {:group-name nil, :card-name "SOURCE by NAME"}
                      {:group-name "### How the SOURCE fields is distributed", :card-name nil}
                      {:group-name nil, :card-name "Distinct values"}
                      {:group-name nil, :card-name "Distinct values"}
                      {:group-name nil, :card-name "How the SOURCE is distributed (Number of 15655 where SOURCE is Affiliate)"}
                      {:group-name nil, :card-name "Null values"}
                      {:group-name nil, :card-name "Null values"}]
                     (->> comparison-dashcards
                          (take 10)
                          (map (fn [dashcard]
                                 {:group-name (get-in dashcard [:visualization_settings :text])
                                  :card-name  (get-in dashcard [:card :name])})))))
              (mapv (fn [dashcard]
                      {:group-name (get-in dashcard [:visualization_settings :text])
                       :card-name  (get-in dashcard [:card :name])})
                    comparison-dashcards))))))))

;;; this is a fixed version of the test above that correctly generates the second card so that it matches the equivalent
;;; Cypress test spec.
(deftest ^:parallel compare-to-the-rest-15655-fixed-test
  (testing "Questions based on native questions should produce a valid dashboard. (#15655)"
    (mt/with-temp [:model/Card {native-card-id :id} (merge (mt/card-with-source-metadata-for-query
                                                            (lib/native-query (mt/metadata-provider) "select * from people LIMIT 100;"))
                                                           {:name "15655"})
                   :model/Card card (let [metadata-provider (mt/metadata-provider)
                                          query             (lib/query metadata-provider
                                                                       (lib.metadata/card metadata-provider native-card-id))
                                          query             (-> query
                                                                (lib/aggregate (lib/count))
                                                                (lib/breakout
                                                                 (m/find-first #(= (:name %) "SOURCE")
                                                                               (lib/breakoutable-columns query))))]
                                      (qp.test-util/card-with-source-metadata-for-query query))]
      (let [cell-query (automagic-dashboards.test/mbql5-cell-query
                        ["=" ["field" "SOURCE" {"base-type" "type/Text"}] "Affiliate"])]
        (is (= ["Over time"
                "Number of 15655 per day of the week"
                "Number of 15655 per hour of the day"
                "Number of 15655 per day of the month"
                "Number of 15655 per month of the year"
                "Number of 15655 per quarter of the year"
                "Number of 15655 per NAME, top 5"
                "Number of 15655 per CITY, top 5"
                "Number of 15655 per NAME, bottom 5"
                "Number of 15655 per CITY, bottom 5"
                "Number of 15655 per SOURCE over time"
                "Number of 15655 per SOURCE"
                "Count"
                "Null values"
                "How the SOURCE is distributed"
                "Distinct values"]
               (into []
                     (keep (comp :name :card))
                     ;; this is the equivalent of hitting `automagic-dashboards/adhoc/%s/cell/%s` with the query
                     ;; and "cell-query" base-64 encoded
                     (:dashcards (magic/automagic-analysis card {:cell-query cell-query})))))))))

(deftest ^:parallel source-fields-are-populated-for-aggregations-38618-test
  (testing "X-ray aggregates (metrics) with source fields in external tables should properly fill in `:source-field` (#38618)"
    (mt/dataset test-data
      (let [dashcard  (->> (magic/automagic-analysis (t2/select-one :model/Table :id (mt/id :reviews)) {:show :all})
                           :dashcards
                           (filter (fn [dashcard]
                                     (= "Distinct Product ID"
                                        (get-in dashcard [:card :name]))))
                           first)
            aggregate (-> dashcard
                          (get-in [:card :dataset_query])
                          lib/aggregations)]
        (testing "Fields requiring a join should have :source-field populated in the aggregate."
          (is (=? [[:distinct {}
                    [:field
                     ;; This should be present vs. nil (value before issue)
                     {:source-field (mt/id :reviews :product_id)}
                     (mt/id :products :id)]]]
                  aggregate)))))))
