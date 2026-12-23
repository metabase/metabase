(ns metabase.xrays.api.automagic-dashboards-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.xrays.api.automagic-dashboards-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.xrays.api.automagic-dashboards-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [malli.core :as mc]
   [metabase.api.macros :as api.macros]
   [metabase.collections.models.collection :as collection]
   [metabase.indexed-entities.models.model-index :as model-index]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.query-processor.test :as qp]
   [metabase.sample-data.core :as sample-data]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.xrays.api.automagic-dashboards :as api.magic]
   [metabase.xrays.automagic-dashboards.populate :as populate]
   [metabase.xrays.automagic-dashboards.schema :as ads]
   [metabase.xrays.automagic-dashboards.util :as magic.util]
   [metabase.xrays.test-util.automagic-dashboards :refer [mbql5-cell-query with-rollback-only-transaction]]
   [metabase.xrays.test-util.domain-entities :as test.de]
   [metabase.xrays.test-util.transforms :as transforms.test]
   [metabase.xrays.transforms.core :as tf]
   [metabase.xrays.transforms.materialize :as tf.materialize]
   [metabase.xrays.transforms.specs :as tf.specs]
   [toucan2.core :as t2]))

(use-fixtures :once
  (fixtures/initialize :db :web-server :test-users :test-users-personal-collections)
  ;; initialize the test data
  (fn [thunk]
    (mt/id)
    (thunk)))

(defn- segment-definition
  "A full query on `table-id` filtered by `field-id` greater than `value`."
  [table-id field-id value]
  (let [mp (mt/metadata-provider)]
    (lib/filter (lib/query mp (lib.metadata/table mp table-id))
                (lib/> (lib.metadata/field mp field-id) value))))

(defn- dashcards-schema-check
  [dashcards]
  (testing "check if all cards in dashcards contain the required fields"
    (doseq [dashcard dashcards]
      (is (malli= [:map
                   [:id                     [:or :string :int]]
                   [:dashboard_tab_id       [:maybe :int]]
                   [:row                    :int]
                   [:col                    :int]
                   [:size_x                 :int]
                   [:size_y                 :int]
                   [:parameter_mappings     {:optional true} [:maybe [:sequential [:map
                                                                                   [:parameter_id :string]
                                                                                   [:card_id :string]
                                                                                   [:target [:cat :string [:sequential :any] :map]]]]]]
                   [:visualization_settings [:maybe :map]]]
                  dashcard)))))

(defn- api-call!
  ([template args]
   (api-call! template args (constantly true)))

  ([template args revoke-fn]
   (api-call! template args revoke-fn some?))

  ([template args revoke-fn validation-fn]
   (mt/with-test-user :rasta
     (with-rollback-only-transaction
       (mt/with-full-data-perms-for-all-users!
         (let [api-endpoint (apply format (str "automagic-dashboards/" template) args)
               resp         (mt/user-http-request :rasta :get 200 api-endpoint)
               _            (dashcards-schema-check (:dashcards resp))
               result       (validation-fn resp)]
           (when (and result
                      (testing "Endpoint should return 403 if user does not have permissions"
                        (perms.test-util/with-no-data-perms-for-all-users!
                          (revoke-fn)
                          (let [result (mt/user-http-request :rasta :get 403 api-endpoint)]
                            (is (= "You don't have permissions to do that."
                                   result))))))
             result)))))))

;;; ------------------- X-ray  -------------------

(deftest table-xray-test
  (testing "GET /api/automagic-dashboards/table/:id"
    (is (some? (api-call! "table/%s" [(mt/id :venues)]))))
  (testing "GET /api/automagic-dashboards/table/:id/rule/example/indepth"
    (is (some? (api-call! "table/%s/rule/example/indepth" [(mt/id :venues)])))))

(deftest xray-dashboard-parameter-types-test
  (testing "Should set correct parameter types"
    (mt/dataset test-data
      (is (=? {:parameters [{:name      "Created At"
                             :type      "date/all-options"
                             :sectionId "date"}
                            {:name      "Category"
                             :type      "string/="
                             :sectionId "string"}]}
              (mt/user-http-request :crowberto :get 200 (format "automagic-dashboards/table/%d" (mt/id :products)))))
      (is (=? {:parameters [{:name      "Created At"
                             :type      "date/all-options"
                             :sectionId "date"}
                            {:name      "Source"
                             :type      "string/="
                             :sectionId "string"}
                            {:name      "State"
                             :type      "string/="
                             :sectionId "location"}
                            {:name      "City"
                             :type      "string/="
                             :sectionId "location"}]}
              (mt/user-http-request :crowberto :get 200 (format "automagic-dashboards/table/%d" (mt/id :people))))))))

(deftest ^:parallel save-table-xray-dashboard-test
  (testing "Should be able to save a Dashboard generated by X-Rays"
    (mt/dataset test-data
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (let [generated-dashboard (mt/user-http-request :crowberto :get 200 (format "automagic-dashboards/table/%d" (mt/id :orders)))]
          (is (=? {:description "Some metrics we found about transactions."}
                  generated-dashboard))
          (testing "Save the generated Dashboard"
            (let [saved-dashboard (mt/user-http-request :crowberto :post 200 "dashboard/save" generated-dashboard)]
              (is (=? {:name "A look at Orders"}
                      saved-dashboard))
              (testing "Fetch the saved Dashboard"
                (is (=? {:id (u/the-id saved-dashboard)}
                        (mt/user-http-request :crowberto :get 200 (format "dashboard/%d" (u/the-id saved-dashboard)))))))))))))

;;; ------------------- Required filter and default segment -------------------

(defn- orders-card-filters
  "The first-stage filters of each card of `dashboard` whose query starts from orders."
  [dashboard]
  (for [{{query :dataset_query} :card} (:dashcards dashboard)
        :let  [stage (first (:stages query))]
        :when (= (mt/id :orders) (:source-table stage))]
    (:filters stage)))

(defn- created-at-filters
  "The filters among `filters` that refer to orders.created_at."
  [filters]
  (let [created-at (mt/id :orders :created_at)]
    (filter (fn [clause]
              (some #(and (sequential? %) (= "field" (first %)) (= created-at (last %)))
                    (tree-seq sequential? seq clause)))
            filters)))

(defn- has-segment? [filters segment-id]
  (boolean (some #(= ["segment" segment-id] [(first %) (last %)]) filters)))

(def ^:private required-filter-default
  {:type "relative-date" :value -30 :unit "day"})

(defn- default-created-at-filter
  "The filter that `required-filter-default` adds on orders.created_at."
  []
  ["time-interval" {} ["field" {} (mt/id :orders :created_at)]
   (:value required-filter-default) (:unit required-filter-default)])

(defn- set-orders-rule!
  [rule]
  (mt/user-http-request :crowberto :put 200 (str "table/" (mt/id :orders)) rule))

(defn- filter-frequencies
  "How often each of `card-filters`, lists of first-stage filters, occurs without its uuids."
  [card-filters]
  (frequencies (walk/postwalk #(cond-> % (map? %) (dissoc :lib/uuid)) card-filters)))

(defn- xray-filters
  "The [[filter-frequencies]] of the orders cards of the x-ray at `path`."
  [path]
  (let [dashboard (mt/user-http-request :crowberto :get 200 (str "automagic-dashboards/" path))]
    (filter-frequencies (orders-card-filters dashboard))))

(deftest required-filter-defaults-xray-test
  (with-rollback-only-transaction
    (let [mp          (mt/metadata-provider)
          created-at  (lib.metadata/field mp (mt/id :orders :created_at))
          table-xray! #(mt/user-http-request :crowberto :get %
                                             (format "automagic-dashboards/table/%d" (mt/id :orders)))]
      (mt/with-temp [:model/Segment {segment-id :id}
                     {:definition (segment-definition (mt/id :orders) (mt/id :orders :quantity) 4)}
                     :model/Segment {quantity-segment-id :id}
                     {:definition (segment-definition (mt/id :orders) (mt/id :orders :quantity) 2)}
                     :model/Card    {card-id :id}
                     {:dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                         (lib/filter (lib/> created-at "2016-01-01"))
                                         (lib/aggregate (lib/count))
                                         (lib/breakout (lib/with-temporal-bucket created-at :month)))}
                     :model/Card    {quantity-card-id :id}
                     {:dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                         (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :quantity)) 2))
                                         (lib/aggregate (lib/count))
                                         (lib/breakout (lib/with-temporal-bucket created-at :month)))}]
        (let [question-path                 (format "question/%d" card-id)
              quantity-question-path        (format "question/%d" quantity-card-id)
              segment-path                  (format "segment/%d" quantity-segment-id)
              question-filters-with-no-rule (xray-filters question-path)
              quantity-filters-with-no-rule (xray-filters quantity-question-path)
              segment-filters-with-no-rule  (xray-filters segment-path)
              table-filters-with-no-rule    (xray-filters (format "table/%d" (mt/id :orders)))]
          (testing "a Table with no rule: cards get no default filter and no segment"
            (let [card-filters (orders-card-filters (table-xray! 200))]
              (is (some #(empty? (created-at-filters %)) card-filters))
              (is (not-any? #(has-segment? % segment-id) card-filters))))
          (set-orders-rule! {:required_filter_field_id (mt/id :orders :created_at)
                             :required_filter_default  required-filter-default
                             :default_segment_id       segment-id})
          (testing "a Table x-ray: every card on orders gets the default filter and the default segment"
            (let [dashboard    (table-xray! 200)
                  card-filters (orders-card-filters dashboard)]
              (is (seq card-filters))
              (doseq [filters card-filters]
                (is (=? [(default-created-at-filter)]
                        (created-at-filters filters)))
                (is (has-segment? filters segment-id)))
              (testing "saving the dashboard succeeds"
                (is (=? {:id pos-int?}
                        (mt/user-http-request :crowberto :post 200 "dashboard/save" dashboard))))))
          (testing "a segment x-ray of a segment on quantity: no filter or segment is added"
            (is (seq segment-filters-with-no-rule))
            (is (= segment-filters-with-no-rule (xray-filters segment-path))))
          (testing "a question x-ray of a question with a filter on created_at: no filter or segment is added"
            (is (seq question-filters-with-no-rule))
            (is (= question-filters-with-no-rule (xray-filters question-path))))
          (testing "a question x-ray of a question with a filter on quantity: no filter or segment is added"
            (is (seq quantity-filters-with-no-rule))
            (is (= quantity-filters-with-no-rule (xray-filters quantity-question-path))))
          (testing "no default value: every card on orders gets the default segment, and the x-ray succeeds"
            (set-orders-rule! {:required_filter_default nil})
            (let [card-filters (orders-card-filters (table-xray! 200))]
              (is (seq card-filters))
              (doseq [filters card-filters]
                (is (has-segment? filters segment-id)))
              (testing "and no default filter"
                (is (= table-filters-with-no-rule
                       (filter-frequencies
                        (map (fn [filters] (seq (remove #(has-segment? [%] segment-id) filters)))
                             card-filters)))))))
          (testing "no default value and no default segment: a 400 that names the Table"
            (set-orders-rule! {:default_segment_id nil})
            (is (= "Queries on Orders need a filter."
                   (table-xray! 400)))))))))

(defn- comparison-side-filters
  "The first-stage filters of each orders card of the comparison x-ray at `url`, under `:left` and `:right` by the
  side the card shows. A card that spans the grid is the left side's, and its series are the right side's."
  [url]
  (let [dashboard (mt/user-http-request :crowberto :get 200 url)
        sides     (reduce (fn [sides {:keys [col size_x card series]}]
                            (let [card-side (if (zero? col) :left :right)]
                              (-> sides
                                  (update card-side conj card)
                                  (update (if (= size_x populate/grid-width) :right card-side) into series))))
                          {:left [], :right []}
                          (filter (comp :dataset_query :card) (:dashcards dashboard)))]
    (update-vals sides #(orders-card-filters {:dashcards (for [card %] {:card card})}))))

(deftest required-filter-defaults-comparison-xray-test
  (with-rollback-only-transaction
    (let [mp             (mt/metadata-provider)
          created-at     (lib.metadata/field mp (mt/id :orders :created_at))
          orders         (lib/query mp (lib.metadata/table mp (mt/id :orders)))
          filters-of     (fn [filters] (set (map first (created-at-filters filters))))
          cell-query     (magic.util/encode-base64-json
                          (mbql5-cell-query
                           [:= [:field (mt/id :orders :created_at) {:temporal-unit :month}] "2019-03-01"]))]
      (mt/with-temp [:model/Segment {segment-id :id}
                     {:definition (segment-definition (mt/id :orders) (mt/id :orders :quantity) 4)}
                     :model/Card    {created-at-card :id}
                     {:dataset_query (-> orders
                                         (lib/filter (lib/between created-at "2019-01-01" "2019-12-31"))
                                         (lib/aggregate (lib/count))
                                         (lib/breakout (lib/with-temporal-bucket created-at :month)))}
                     :model/Card    {quantity-card :id}
                     {:dataset_query (-> orders
                                         (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :quantity)) 2))
                                         (lib/aggregate (lib/count))
                                         (lib/breakout (lib/with-temporal-bucket created-at :month)))}]
        (set-orders-rule! {:required_filter_field_id (mt/id :orders :created_at)
                           :required_filter_default  required-filter-default
                           :default_segment_id       segment-id})
        (doseq [[description url] [["a question filtered on created_at, compared with its Table"
                                    (format "automagic-dashboards/question/%d/compare/table/%d"
                                            created-at-card (mt/id :orders))]
                                   ["a cell on created_at of a question, compared with its Table"
                                    (format "automagic-dashboards/question/%d/cell/%s/compare/table/%d"
                                            quantity-card cell-query (mt/id :orders))]]]
          (testing description
            (let [{:keys [left right]} (comparison-side-filters url)]
              (testing "the question side keeps its filter on created_at and gets no default filter or segment"
                (is (seq left))
                (doseq [filters left]
                  (is (seq (filters-of filters)))
                  (is (not (contains? (filters-of filters) "time-interval")))
                  (is (not (has-segment? filters segment-id)))))
              (testing (str "the Table side gets the default segment, and the default filter on cards with no "
                            "created_at filter")
                (is (some #(= #{"time-interval"} (filters-of %)) right))
                (doseq [filters right]
                  (is (has-segment? filters segment-id)))))))))))

(deftest required-filter-no-default-query-xray-test
  (testing "no default value: an x-ray of a query with an aggregation gets the 400 that names the Table"
    (with-rollback-only-transaction
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/aggregate (lib/count))
                      (lib/breakout (lib.metadata/field mp (mt/id :orders :quantity))))]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
          (set-orders-rule! {:required_filter_field_id (mt/id :orders :created_at)})
          (doseq [[description path] [["a question"      (str "question/" card-id)]
                                      ["an ad-hoc query" (str "adhoc/" (magic.util/encode-base64-json query))]]]
            (testing description
              (is (= "Queries on Orders need a filter."
                     (mt/user-http-request :crowberto :get 400 (str "automagic-dashboards/" path)))))))))))

(deftest required-filter-default-unfiltered-query-xray-test
  (testing "an x-ray of a query with no filter"
    (with-rollback-only-transaction
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/aggregate (lib/count))
                      (lib/breakout (lib.metadata/field mp (mt/id :orders :quantity))))]
        (mt/with-temp [:model/Card    {card-id :id} {:dataset_query query}
                       :model/Segment {segment-id :id}
                       {:definition (segment-definition (mt/id :orders) (mt/id :orders :quantity) 4)}]
          (doseq [[description path] [["a question"      (str "question/" card-id)]
                                      ["an ad-hoc query" (str "adhoc/" (magic.util/encode-base64-json query))]]]
            (testing description
              (set-orders-rule! {:required_filter_field_id nil
                                 :required_filter_default  nil
                                 :default_segment_id       nil})
              (let [filters-with-no-rule (xray-filters path)]
                (set-orders-rule! {:required_filter_field_id (mt/id :orders :created_at)
                                   :required_filter_default  required-filter-default
                                   :default_segment_id       segment-id})
                (let [card-filters (orders-card-filters
                                    (mt/user-http-request :crowberto :get 200 (str "automagic-dashboards/" path)))
                      {defaulted true, own false} (group-by (comp boolean seq created-at-filters) card-filters)]
                  (testing "every card with no filter of its own gets the default filter and no segment"
                    (is (pos-int? (get filters-with-no-rule nil)))
                    (is (= (get filters-with-no-rule nil) (count defaulted)))
                    (doseq [filters defaulted]
                      (is (=? [(default-created-at-filter)] filters))))
                  (testing "a card with a filter of its own gets nothing"
                    (is (= (dissoc filters-with-no-rule nil) (filter-frequencies own)))))))))))))

(deftest segment-xray-test
  (mt/with-temp [:model/Segment {segment-id :id} {:definition (segment-definition (mt/id :venues) (mt/id :venues :price) 10)}]
    (testing "GET /api/automagic-dashboards/segment/:id"
      (is (some? (api-call! "segment/%s" [segment-id]))))
    (testing "GET /api/automagic-dashboards/segment/:id/rule/example/indepth"
      (is (some? (api-call! "segment/%s/rule/example/indepth" [segment-id]))))))

(deftest field-xray-test
  (testing "GET /api/automagic-dashboards/field/:id"
    (is (some? (api-call! "field/%s" [(mt/id :venues :price)])))))

(defn- encoded-cell-query
  "Base64-encode `legacy-filter-clause` as the MBQL 5 cell query of an X-Ray URL."
  [legacy-filter-clause]
  (magic.util/encode-base64-json (mbql5-cell-query legacy-filter-clause)))

(defn- revoke-collection-permissions!
  [collection-id]
  (perms/revoke-collection-permissions! (perms-group/all-users) collection-id))

(deftest question-xray-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (let [cell-query (encoded-cell-query [:> [:field (mt/id :venues :price) nil] 5])]
      (doseq [test-fn
              [(fn [collection-id card-id]
                 (testing "GET /api/automagic-dashboards/question/:id"
                   (is (some? (api-call! "question/%s" [card-id] #(revoke-collection-permissions! collection-id))))))
               (fn [collection-id card-id]
                 (testing "GET /api/automagic-dashboards/question/:id/cell/:cell-query"
                   (is (some? (api-call! "question/%s/cell/%s"
                                         [card-id cell-query]
                                         #(revoke-collection-permissions! collection-id))))))
               (fn [collection-id card-id]
                 (testing "GET /api/automagic-dashboards/question/:id/cell/:cell-query/rule/example/indepth"
                   (is (some? (api-call! "question/%s/cell/%s/rule/example/indepth"
                                         [card-id cell-query]
                                         #(revoke-collection-permissions! collection-id))))))]]
        (mt/with-temp [:model/Collection {collection-id :id} {}
                       :model/Card       {card-id :id}       {:table_id      (mt/id :venues)
                                                              :collection_id collection-id
                                                              :dataset_query (mt/mbql-query venues
                                                                               {:filter [:> $price 10]})}]
          (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
          (test-fn collection-id card-id))))))

(deftest model-xray-test
  (testing "The API surface of a model (dataset = true) is very much like that of a question,
  even though the underlying API will assert that dataset is true and the returned dashboard will be different."
    (mt/with-non-admin-groups-no-root-collection-perms
      (let [cell-query (encoded-cell-query [:> [:field (mt/id :venues :price) nil] 5])]
        (doseq [test-fn
                [(fn [collection-id card-id]
                   (testing "GET /api/automagic-dashboards/model/:id"
                     (is (some? (api-call! "model/%s" [card-id] #(revoke-collection-permissions! collection-id))))))
                 (fn [collection-id card-id]
                   (testing "GET /api/automagic-dashboards/model/:id/cell/:cell-query"
                     (is (some? (api-call! "model/%s/cell/%s"
                                           [card-id cell-query]
                                           #(revoke-collection-permissions! collection-id))))))
                 (fn [collection-id card-id]
                   (testing "GET /api/automagic-dashboards/model/:id/cell/:cell-query/rule/example/indepth"
                     (is (some? (api-call! "model/%s/cell/%s/rule/example/indepth"
                                           [card-id cell-query]
                                           #(revoke-collection-permissions! collection-id))))))]]
          (mt/with-temp [:model/Collection {collection-id :id} {}
                         :model/Card       {card-id :id}       {:table_id      (mt/id :venues)
                                                                :collection_id collection-id
                                                                :dataset_query (mt/mbql-query venues
                                                                                 {:filter [:> $price 10]})
                                                                :type          :model}]
            (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
            (test-fn collection-id card-id)))))))

(deftest model-joins-xray-test
  (testing "Models with joins should not result in invalid parameter targets"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {collection-id :id} {}
                     :model/Card       {card-id :id}       {:table_id      (mt/id :orders)
                                                            :collection_id collection-id
                                                            :dataset_query (mt/mbql-query orders
                                                                             {:joins        [{:source-table $$reviews
                                                                                              :alias        "Reviews"
                                                                                              :condition    [:=
                                                                                                             $product_id
                                                                                                             [:field %reviews.id {:join-alias "Reviews"}]]
                                                                                              :fields       :all}]})
                                                            :type          :model}]
        (perms/grant-collection-readwrite-permissions! (perms-group/all-users) collection-id)
        (is (some? (api-call! "model/%s" [card-id] #(revoke-collection-permissions! collection-id))))))))

(deftest adhoc-query-xray-test
  (let [query (magic.util/encode-base64-json
               (mt/mbql-query venues
                 {:filter [:> $price 10]}))
        cell-query (encoded-cell-query [:> [:field (mt/id :venues :price) nil] 5])]
    (testing "GET /api/automagic-dashboards/adhoc/:query"
      (is (some? (api-call! "adhoc/%s" [query]))))
    (testing "GET /api/automagic-dashboards/adhoc/:query/cell/:cell-query"
      (is (some? (api-call! "adhoc/%s/cell/%s" [query cell-query]))))
    (testing "GET /api/automagic-dashboards/adhoc/:query/cell/:cell-query/rule/example/indepth"
      (is (some? (api-call! "adhoc/%s/cell/%s/rule/example/indepth" [query cell-query]))))))

;;; ------------------- Comparisons -------------------

(def ^:private segment
  (delay
    {:definition (segment-definition (mt/id :venues) (mt/id :venues :price) 10)}))

(deftest comparisons-test
  (mt/with-temp [:model/Segment {segment-id :id} @segment]
    (testing "GET /api/automagic-dashboards/table/:id/compare/segment/:segment-id"
      (is (some?
           (api-call! "table/%s/compare/segment/%s"
                      [(mt/id :venues) segment-id]))))
    (testing "GET /api/automagic-dashboards/table/:id/rule/example/indepth/compare/segment/:segment-id"
      (is (some?
           (api-call! "table/%s/rule/example/indepth/compare/segment/%s"
                      [(mt/id :venues) segment-id]))))
    (testing "GET /api/automagic-dashboards/adhoc/:id/cell/:cell-query/compare/segment/:segment-id"
      (is (some?
           (api-call! "adhoc/%s/cell/%s/compare/segment/%s"
                      [(->> (mt/mbql-query venues
                              {:filter [:> $price 10]})
                            (magic.util/encode-base64-json))
                       (encoded-cell-query [:= [:field (mt/id :venues :price) nil] 15])
                       segment-id]))))))

(deftest compare-nested-query-test
  (testing "Ad-hoc X-Rays should work for queries have Card source queries (#15655)"
    (let [card-query (mt/native-query {:query "select * from people"})]
      (mt/with-model-cleanup [:model/Collection]
        (let [{collection-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
          (mt/with-temp [:model/Card {card-id :id} (merge
                                                    (mt/card-with-source-metadata-for-query card-query)
                                                    {:name            "15655_Q1"
                                                     :collection_id   collection-id})]
            (let [query      {:database (mt/id)
                              :type     :query
                              :query    {:source-table (format "card__%d" card-id)
                                         :breakout     [[:field "SOURCE" {:base-type :type/Text}]]
                                         :aggregation  [[:count]]}}
                  cell-query (mbql5-cell-query [:= [:field "SOURCE" {:base-type :type/Text}] "Affiliate"])]
              (testing "X-Ray"
                (is (some? (api-call! "adhoc/%s/cell/%s"
                                      (map magic.util/encode-base64-json [query cell-query])
                                      #(revoke-collection-permissions! collection-id)))))
              (perms/grant-collection-read-permissions! (perms-group/all-users) collection-id)
              (testing "Compare"
                (is (some? (api-call! "adhoc/%s/cell/%s/compare/table/%s"
                                      (concat (map magic.util/encode-base64-json [query cell-query])
                                              [(format "card__%d" card-id)])
                                      #(revoke-collection-permissions! collection-id)))))
              (testing "Compare with question"
                (is (some? (api-call! "adhoc/%s/cell/%s/compare/question/%s"
                                      (concat (map magic.util/encode-base64-json [query cell-query])
                                              [card-id])
                                      #(revoke-collection-permissions! collection-id))))))))))))

;;; ------------------- Transforms -------------------

(deftest transforms-test
  (testing "GET /api/automagic-dashboards/transform/:transform-name"
    (mt/with-test-user :crowberto
      (transforms.test/with-test-transform-specs
        (test.de/with-test-domain-entity-specs
          (t2/with-transaction [_conn nil {:rollback-only true}]
            (tf/apply-transform! (mt/id) "PUBLIC" (first @tf.specs/*transform-specs*))
            (is (= [[1 "Red Medicine" 4 10.065 -165.374 3 1.5 4 3 2 1]
                    [2 "Stout Burgers & Beers" 11 34.1 -118.329 2 1.1 11 2 1 1]
                    [3 "The Apple Pan" 11 34.041 -118.428 2 1.1 11 2 1 1]]
                   (mt/formatted-rows
                    [int str int 3.0 3.0 int 1.0 int int int int]
                    (api-call! "transform/%s" ["Test transform"]
                               #(revoke-collection-permissions!
                                 (tf.materialize/get-collection "Test transform"))
                               (mu/fn [dashboard :- [:map
                                                     [:dashcards
                                                      [:sequential
                                                       {:min 1}
                                                       [:map
                                                        [:card
                                                         {:optional true}
                                                         [:map
                                                          [:dataset_query :map]]]]]]]]
                                 (->> dashboard
                                      :dashcards
                                      (sort-by (juxt :row :col))
                                      last
                                      :card
                                      :dataset_query
                                      qp/process-query))))))))))))

(deftest unknown-transform-test
  (testing "GET /api/automagic-dashboards/transform/:transform-name for a transform with no collection is a 404"
    (is (= "Not found."
           (mt/user-http-request :crowberto :get 404 "automagic-dashboards/transform/No such transform")))))

;;; ------------------- Index Entities Xrays -------------------

(deftest add-source-model-link-auto-width-test
  (testing "An empty set of input cards will return a default card of width 4"
    (let [[{:keys [size_x]}] (#'api.magic/add-source-model-link {} nil)]
      (is (= 4 size_x))))
  (testing "The source model card has a width of at least 4, even if the included content is narrower"
    (let [[{:keys [size_x]}] (#'api.magic/add-source-model-link {} [{:col 1 :size_x 1}])]
      (is (= 4 size_x))))
  (testing "The source model card is as wide as the widest card in the sequence"
    (let [[{:keys [size_x]}] (#'api.magic/add-source-model-link {} [{:col 1 :size_x 1}
                                                                    {:col 10 :size_x 10}])]
      (is (= 20 size_x)))))

(defn- do-with-indexed-model!
  [{:keys [query pk-ref value-ref]} f]
  (mt/with-temp [:model/Card model {:type          :model
                                    :dataset_query query}]
    (t2/with-transaction [_conn nil {:rollback-only true}]
      (let [model-index (first (model-index/create-model-indexes! [{:model-id   (:id model)
                                                                    :pk-ref     pk-ref
                                                                    :value-ref  value-ref
                                                                    :creator-id (mt/user->id :crowberto)}]))]
        (model-index/add-values! model-index)
        (f {:model       model
            :model-index (t2/select-one :model/ModelIndex :id (:id model-index))
            :model-pk    1})))))

(defmacro with-indexed-model!
  "Creates a model based on `query-info`, which is indexed.

  `query-info` is a map with keys:
  - query: a dataset_query for the model
  - pk-ref: a field_ref for the model's pk
  - value-ref: a field_ref for the model's label."
  [[bindings query-info] & body]
  `(do-with-indexed-model! ~query-info
                           (fn [~bindings] ~@body)))

(def Tab-Id-Schema
  "Schema for tab-ids. Must be integers for the front-end, but negative so we know they do not (yet) exist in the db."
  [:fn neg-int?])

(defn- expected-filters
  [{:keys [model-pk] :as info}]
  (let [linked-tables (api.magic/linked-entities info)]
    (into #{} (map (fn [{fk-id :linked-field-id}]
                     [:= [:field fk-id nil] model-pk]))
          linked-tables)))

(defn- cards-have-filters?
  "Ensure that each of the `dashcards` which has a query includes one of the expected `filters`. Filters will be of the
  form `[:= [:field <fk-id> nil] <pk-value>]`."
  [dashcards filters]
  (doseq [dashcard dashcards
          :let [query (-> dashcard :card :dataset_query :query)]
          :when query
          :let [filter-tree (into #{} (tree-seq sequential? seq (:filter query)))]]
    (is (some filters filter-tree)
        (str "Card: " (-> dashcard :card :name)
             "\nwith filter: " (-> dashcard :card :dataset_query :query :filter)
             "\nis missing one of " filters))))

(deftest create-linked-dashboard-test-no-linked
  (testing "If there are no linked-tables, create a default view explaining the situation."
    (is (=? {:dashcards [{:visualization_settings {:virtual_card {:display "link", :archived false}
                                                   :link         {:entity {:model   "dataset"
                                                                           :display "table"}}}}
                         {:visualization_settings {:text                "# Unfortunately, there's not much else to show right now...",
                                                   :virtual_card        {:display :text},
                                                   :dashcard.background false,
                                                   :text.align_vertical :bottom}}]}
            (#'api.magic/create-linked-dashboard {:model         nil
                                                  :linked-tables ()
                                                  :model-index   nil
                                                  :model-pk      1})))))

(deftest create-linked-dashboard-test-regular-queries
  (mt/dataset test-data
    (testing "x-ray an mbql model"
      (with-indexed-model! [{:keys [model model-index model-pk]}
                            {:query     (mt/mbql-query products)
                             :pk-ref    (mt/$ids :products $id)
                             :value-ref (mt/$ids :products $title)}]
        (let [dash (#'api.magic/create-linked-dashboard
                    {:model       model
                     :model-index model-index
                     :model-pk    model-pk
                     :linked-tables     (mt/$ids [{:linked-table-id $$reviews
                                                   :linked-field-id %reviews.product_id}
                                                  {:linked-table-id $$orders
                                                   :linked-field-id %orders.product_id}])})]
          (is (=? [{:id   (mt/malli=? Tab-Id-Schema)
                    :name "A look at Reviews" :position 0}
                   {:id   (mt/malli=? Tab-Id-Schema)
                    :name "A look at Orders" :position 1}]
                  (:tabs dash)))
          (testing "The first card for each tab is a linked model card to the source model"
            (is (=? (repeat
                     (count (:tabs dash))
                     {:visualization_settings
                      {:virtual_card {:display "link", :archived false}
                       :link         {:entity {:id      (:id model)
                                               :name    (:name model)
                                               :model   "dataset"
                                               :display "table"}}}})
                    (->> (:dashcards dash)
                         (group-by :dashboard_tab_id)
                         vals
                         (map first)))))
          (testing "Without an indexed value the dashboard is named after the model and the pk"
            (is (str/includes? (:name dash) (:name model)))
            (is (str/includes? (:name dash) (str model-pk)))
            (is (str/includes? (:description dash) (:name model))))
          (testing "All query cards have the correct filters"
            (let [pk-filters (expected-filters {:model       model
                                                :model-index model-index
                                                :model-pk    model-pk})]
              (cards-have-filters? (:dashcards dash) pk-filters))))))
    (testing "X-ray a native model"
      (letfn [(lower [x] (u/lower-case-en x))
              (by-id [cols col-name] (or (some (fn [col]
                                                 (when (= (lower (:name col)) (lower col-name))
                                                   col))
                                               cols)
                                         (throw (ex-info (str "could not find column " col-name)
                                                         {:name    col-name
                                                          :present (map :name cols)}))))
              (annotating [cols ref f]
                (map (fn [{:keys [field_ref] :as col}]
                       (if (= ref field_ref) (f col) col))
                     cols))]
        (let [results-meta    (-> (mt/native-query {:query "select * from products"})
                                  mt/card-with-source-metadata-for-query
                                  :result_metadata)
              id-field-ref    (:field_ref (by-id results-meta "id"))
              title-field-ref (:field_ref (by-id results-meta "title"))
              id-field-id     (mt/id :products :id)]
          (with-indexed-model! [{:keys [model model-index model-pk]}
                                {:query     (mt/native-query {:query "select * from products"})
                                 :pk-ref    id-field-ref
                                 :value-ref title-field-ref}]
            ;; need user metadata edits to find linked tables to an otherwise opaque native query
            (t2/update! :model/Card :id (:id model)
                        {:result_metadata (annotating results-meta id-field-ref
                                                      #(assoc % :id id-field-id))})
            (assert (= (-> (t2/select-one-fn :result_metadata :model/Card
                                             :id (:id model))
                           (by-id "id") :id)
                       id-field-id)
                    "Metadata not updated with the mapping to the database column")
            (let [model (t2/select-one 'Card :id (:id model))
                  dash  (#'api.magic/create-linked-dashboard
                         {:model       model
                          :model-index model-index
                          :model-pk    model-pk
                          :linked-tables     (mt/$ids [{:linked-table-id $$reviews
                                                        :linked-field-id %reviews.product_id}
                                                       {:linked-table-id $$orders
                                                        :linked-field-id %orders.product_id}])})]
              (is (=? [{:id   (mt/malli=? Tab-Id-Schema)
                        :name "A look at Reviews" :position 0}
                       {:id   (mt/malli=? Tab-Id-Schema)
                        :name "A look at Orders" :position 1}]
                      (:tabs dash)))
              (testing "All query cards have the correct filters"
                (let [pk-filters (expected-filters {:model       model
                                                    :model-index model-index
                                                    :model-pk    model-pk})]
                  (cards-have-filters? (:dashcards dash) pk-filters))))))))))

(deftest create-linked-dashboard-test-single-link
  (mt/dataset test-data
    (testing "with only single linked table"
      (with-indexed-model! [{:keys [model model-index model-pk]}
                            {:query     (mt/mbql-query people)
                             :pk-ref    (mt/$ids :people $id)
                             :value-ref (mt/$ids :people $email)}]
        (let [dash (#'api.magic/create-linked-dashboard
                    {:model       model
                     :model-index model-index
                     :model-pk    model-pk
                     :linked-tables     (mt/$ids [{:linked-table-id $$orders
                                                   :linked-field-id %orders.user_id}])})]
          ;; FE has a bug where it doesn't fire off queries for cards if there's only a single tab. So we hack around
          ;; that by not creating tabs if there would only be one.
          (testing "Has no tabs"
            (is (empty? (:tabs dash))))
          (testing "The first card for each tab is a linked model card to the source model"
            (is (=? {:visualization_settings
                     {:virtual_card {:display "link", :archived false}
                      :link         {:entity {:id      (:id model)
                                              :name    (:name model)
                                              :model   "dataset"
                                              :display "table"}}}}
                    (->> dash :dashcards first))))
          (testing "Without an indexed value the dashboard is named after the model and the pk"
            (is (str/includes? (:name dash) (:name model)))
            (is (str/includes? (:name dash) (str model-pk)))
            (is (str/includes? (:description dash) (:name model))))
          (testing "All query cards have the correct filters"
            (let [pk-filters (expected-filters {:model       model
                                                :model-index model-index
                                                :model-pk    model-pk})]
              (cards-have-filters? (:dashcards dash) pk-filters))))))))

(deftest required-filter-defaults-linked-dashboard-test
  (with-rollback-only-transaction
    (mt/with-temp [:model/Card    {model-id :id}
                   (mt/card-with-metadata {:type :model, :dataset_query (mt/mbql-query products)})
                   :model/Segment {segment-id :id}
                   {:definition (segment-definition (mt/id :orders) (mt/id :orders :quantity) 4)}]
      (let [model-index       (first (model-index/create-model-indexes! [{:model-id   model-id
                                                                          :pk-ref     (mt/$ids :products $id)
                                                                          :value-ref  (mt/$ids :products $title)
                                                                          :creator-id (mt/user->id :crowberto)}]))
            linked-dashboard! #(mt/user-http-request :crowberto :get %
                                                     (format "automagic-dashboards/model_index/%d/primary_key/1"
                                                             (:id model-index)))
            filters-with-no-rule (filter-frequencies (orders-card-filters (linked-dashboard! 200)))]
        (set-orders-rule! {:required_filter_field_id (mt/id :orders :created_at)
                           :required_filter_default  required-filter-default
                           :default_segment_id       segment-id})
        (testing (str "every card on orders gets the filter on the record, and neither the default filter nor the "
                      "default segment")
          (let [card-filters (orders-card-filters (linked-dashboard! 200))]
            (is (seq card-filters))
            (doseq [filters card-filters]
              (is (=? [["=" {} ["field" {} (mt/id :orders :product_id)] 1]]
                      (filter #(= "=" (first %)) filters))))
            (is (= filters-with-no-rule (filter-frequencies card-filters)))))
        (testing "no default value and no default segment: the filter on the record satisfies the rule"
          (set-orders-rule! {:required_filter_default nil
                             :default_segment_id      nil})
          (is (seq (orders-card-filters (linked-dashboard! 200)))))))))

(defn- linked-pk-filter-values
  "For every query card in `dashcards` (MBQL 5 over the wire), the value its `=` filter on one of `fk-field-ids`
  compares against, or nil when it has no such filter."
  [dashcards fk-field-ids]
  (for [{:keys [card]} dashcards
        :let [query (:dataset_query card)]
        :when query]
    (some (fn [[op _opts [_ _ field-id] value]]
            (when (and (= "=" op) (contains? fk-field-ids field-id))
              value))
          (-> query :stages first :filters))))

(deftest model-index-primary-key-endpoint-does-not-expose-indexed-values-test
  (testing "GET /api/automagic-dashboards/model_index/:model-index-id/primary_key/:pk-id"
    (mt/dataset test-data
      (mt/with-temp [:model/Card model (mt/card-with-metadata {:type          :model
                                                               :table_id      (mt/id :products)
                                                               :dataset_query (mt/mbql-query products)})]
        (mt/with-model-cleanup [:model/ModelIndex]
          (let [model-index  (first (model-index/create-model-indexes! [{:model-id   (:id model)
                                                                         :pk-ref     (mt/$ids :products $id)
                                                                         :value-ref  (mt/$ids :products $title)
                                                                         :creator-id (mt/user->id :crowberto)}]))
                ;; a value no warehouse row carries, so its presence anywhere in a response is unambiguous
                sentinel     "SENTINEL-INDEXED-VALUE-7f3a"
                url          (format "automagic-dashboards/model_index/%d/primary_key/1" (:id model-index))
                fk-field-ids (mt/$ids #{%orders.product_id %reviews.product_id})]
            (model-index/add-values! model-index)
            (t2/update! :model/ModelIndexValue {:model_index_id (:id model-index) :model_pk 1} {:name sentinel})
            (testing "an admin gets a dashboard filtered on the pk from the URL, titled with the record's value as
                      read through the QP -- never the cached one"
              (let [dash       (mt/user-http-request :crowberto :get 200 url)
                    pk-filters (linked-pk-filter-values (:dashcards dash) fk-field-ids)
                    title      (-> (mt/run-mbql-query products {:filter [:= $id 1] :fields [$title]}) mt/rows ffirst)]
                (is (not (str/includes? (json/encode dash) sentinel)))
                (is (= (format "Here's a look at \"%s\" from \"%s\"" title (:name model)) (:name dash)))
                (is (str/includes? (:description dash) title))
                (is (seq pk-filters))
                (is (every? #{1} pk-filters))))
            (testing "a user with read access to the model but no data permissions gets neither value: the title
                      falls back to the pk"
              (mt/with-no-data-perms-for-all-users!
                (let [dash (mt/user-http-request :rasta :get 200 url)]
                  (is (not (str/includes? (json/encode dash) sentinel)))
                  (is (= (format "Here's a look at \"%s\" #1" (:name model)) (:name dash))))))
            (testing "a pk with no indexed value still yields a dashboard, so existence is not confirmed either"
              (is (map? (mt/user-http-request :crowberto :get 200
                                              (format "automagic-dashboards/model_index/%d/primary_key/999999"
                                                      (:id model-index))))))))))))

;; ------------------------------------------------ `show` limit test  -------------------------------------------------
;; Historically, the used params are `nil` and "all", so this tests the integer case.

(defn- card-count-check
  "Create a dashboard via API twice, once with a limit and once without, and return the results."
  [limit template args]
  (mt/with-test-user :crowberto
    (with-rollback-only-transaction
      (let [api-endpoint  (apply format (str "automagic-dashboards/" template) args)
            resp          (mt/user-http-request :crowberto :get 200 api-endpoint)
            slimmed       (mt/user-http-request :crowberto :get 200 api-endpoint :show limit)
            card-count-fn (fn [dashboard] (count (keep :card (:dashcards dashboard))))]
        {:base-count (card-count-fn resp)
         :show-count (card-count-fn slimmed)}))))

(deftest ^:parallel table-show-param-test
  (testing "x-ray of a table with show set reduces the number of returned cards"
    (let [show-limit 1
          {:keys [base-count show-count]} (card-count-check show-limit "table/%s" [(mt/id :venues)])]
      (testing "The non-slimmed dashboard isn't already at \"limit\" cards"
        (is (< show-count base-count)))
      (testing "Only \"limit\" cards are produced"
        (is (= show-limit show-count))))))

(deftest ^:parallel segment-xray-show-param-test
  (testing "x-ray of a segment with show set reduces the number of returned cards"
    (mt/with-temp [:model/Segment {segment-id :id} {:definition (segment-definition (mt/id :venues) (mt/id :venues :price) 10)}]
      (let [show-limit 1
            {:keys [base-count show-count]} (card-count-check show-limit "segment/%s" [segment-id])]
        (testing "The non-slimmed dashboard isn't already at \"limit\" cards"
          (is (< show-count base-count)))
        (testing "Only \"limit\" cards are produced"
          (is (= show-limit show-count)))))))

(deftest ^:parallel field-xray-show-param-test
  (testing "x-ray of a field with show set reduces the number of returned cards"
    (let [show-limit 1
          {:keys [base-count show-count]} (card-count-check show-limit "field/%s" [(mt/id :venues :price)])]
      (testing "The non-slimmed dashboard isn't already at \"limit\" cards"
        (is (< show-count base-count)))
      (testing "Only \"limit\" cards are produced"
        (is (= show-limit show-count))))))

(deftest ^:parallel cell-query-xray-show-param-test
  (testing "x-ray of a cell-query with show set reduces the number of returned cards"
    (mt/with-temp [:model/Card {card-id :id} {:table_id      (mt/id :venues)
                                              :dataset_query (mt/mbql-query venues
                                                               {:filter [:> $price 10]})}]
      (let [cell-query (encoded-cell-query [:> [:field (mt/id :venues :price) nil] 5])
            show-limit 2
            {:keys [base-count show-count]} (card-count-check show-limit "question/%s/cell/%s" [card-id cell-query])]
        (testing "The non-slimmed dashboard isn't already at \"limit\" cards"
          (is (< show-count base-count)))
        (testing "Only \"limit\" cards are produced"
          (is (= show-limit show-count)))))))

(deftest ^:parallel comparison-xray-show-param-test
  (testing "x-ray of a comparison with show set reduces the number of returned cards"
    (mt/with-temp [:model/Segment {segment-id :id} @segment]
      (let [show-limit 1
            {:keys [base-count show-count]} (card-count-check show-limit
                                                              "adhoc/%s/cell/%s/compare/segment/%s"
                                                              [(->> (mt/mbql-query venues
                                                                      {:filter [:> $price 10]})
                                                                    (magic.util/encode-base64-json))
                                                               (encoded-cell-query [:= [:field (mt/id :venues :price) nil] 15])
                                                               segment-id])]
        (testing "The slimmed dashboard produces less than the base dashboard"
          ;;NOTE - Comparisons produce multiple dashboards and merge the results, so you don't get exactly `show-limit` cards
          (is (< show-count base-count)))))))

(deftest ^:parallel query-metadata-test
  (is (=?
       {:tables (sort-by :id [{:id (mt/id :venues)}
                              {:id (mt/id :categories)}])}
       (mt/user-http-request :crowberto :get 200 (str "automagic-dashboards/table/" (mt/id :venues) "/query_metadata")))))

(deftest ^:parallel allow-equals-in-base-64-encoding-for-now-test
  (testing "Allow `=` in the route part of X-Rays API requests... for now"
    (doseq [schema [::api.magic/entity-id-or-query]]
      (testing schema
        (let [pattern (:api/regex (mc/properties (mr/resolve-schema schema)))]
          (assert (instance? java.util.regex.Pattern pattern))
          (is (re-matches pattern "0IjoieWVhciJ9XV19LCJkYXRhYmFzZSI6MX0=")))))))

(deftest ^:parallel cell-query-decode-strips-extra-properties-test
  (testing "the ::cell-query schema decodes a base64 JSON filter clause, validates it, and strips undeclared properties"
    (let [encoded (u/encode-base64 (json/encode [">" {:a 1 :a/b 2} ["field" {} 1] 10]))
          result  (api.macros/decode-and-validate-params :query ::api.magic/cell-query encoded)]
      (is (mr/validate ::ads/root.cell-query result)
          "decoded cell query is a valid filter clause")
      (is (= :> (first result)))
      (let [opts (second result)]
        (is (map? opts))
        (is (not (contains? opts :a)))
        (is (not (contains? opts :a/b)))))))

(deftest ^:parallel mbql5-cell-query-test
  (testing "X-Ray endpoints take the cell query the FE sends: an MBQL 5 filter clause as JSON, base64-encoded"
    (let [mp            (mt/metadata-provider)
          adhoc-query   (magic.util/encode-base64-json (lib/query mp (lib.metadata/table mp (mt/id :venues))))
          filter-clause ["=" {"lib/uuid" (str (random-uuid))}
                         ["field" {"lib/uuid" (str (random-uuid)), "base-type" "type/Integer"} (mt/id :venues :price)]
                         2]]
      (testing "the ::cell-query schema"
        (is (=? [:= {:lib/uuid string?} [:field {:lib/uuid string?, :base-type :type/Integer} (mt/id :venues :price)] 2]
                (api.macros/decode-and-validate-params
                 :query ::api.magic/cell-query (u/encode-base64 (json/encode filter-clause))))))
      (doseq [template ["adhoc/%s/cell/%s"
                        "adhoc/%s/cell/%s/rule/example/indepth"
                        (str "adhoc/%s/cell/%s/compare/table/" (mt/id :venues))
                        (str "adhoc/%s/cell/%s/rule/example/indepth/compare/table/" (mt/id :venues))]]
        (testing template
          (let [url (format (str "automagic-dashboards/" template)
                            adhoc-query
                            (magic.util/encode-base64-json filter-clause))]
            (is (=? {:dashcards seq}
                    (mt/user-http-request :crowberto :get 200 url)))))))))

(deftest ^:parallel cell-comparison-applies-cell-query-test
  (testing "Comparing a cell with the rest compares the rows the cell query selects against all rows"
    (let [mp           (mt/metadata-provider)
          source-field (lib.metadata/field mp (mt/id :people :source))
          adhoc-query  (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                           (lib/aggregate (lib/count))
                           (lib/breakout source-field))
          cell-query   (first (lib/filters (lib/filter adhoc-query (lib/= source-field "Affiliate"))))]
      (doseq [template [(str "adhoc/%s/cell/%s/compare/table/" (mt/id :people))
                        (str "adhoc/%s/cell/%s/rule/example/indepth/compare/table/" (mt/id :people))]]
        (testing template
          (let [dashboard (mt/user-http-request :crowberto :get 200
                                                (format (str "automagic-dashboards/" template)
                                                        (magic.util/encode-base64-json adhoc-query)
                                                        (magic.util/encode-base64-json cell-query)))]
            (testing "the dashboard is named after the cell"
              (is (= "Comparison of Number of People where Source is Affiliate and All People"
                     (:name dashboard))))
            (testing "the cards on the cell's side are filtered by the cell query"
              (is (some (fn [dashcard]
                          (let [[[tag _opts _field value]] (-> dashcard :card :dataset_query :stages first :filters)]
                            (= ["=" "Affiliate"] [tag value])))
                        (:dashcards dashboard))))))))))

(deftest adhoc-query-decode-strips-extra-keys-test
  (testing "adhoc queries are validated and stripped of the query processor's internal keys"
    ;; `:qp/stage-had-source-card` is a key the QP adds to a stage while a query runs and that permissions later read,
    ;; so a client must never be able to send it in through an x-ray's adhoc query.
    (mt/with-test-user :rasta
      (let [q      {:database (mt/id)
                    :type     "query"
                    :query    {:source-table             (mt/id :venues)
                               :qp/stage-had-source-card 1}}
            dq     (:dataset_query (#'api.magic/adhoc-query-instance q))]
        (is (mr/validate ::ads/query dq)
            "decoded adhoc query is a valid MBQL query")
        (is (every? (fn [stage] (not (contains? stage :qp/stage-had-source-card))) (:stages dq))
            "internal keys are stripped from every stage")))))

(deftest sample-database-number-field-xray-cards-run-test
  (testing "cards of x-ray for numeric field of sample database only use aggregations its driver supports (#78686)"
    (mt/with-sample-h2-app-db!
      (sample-data/extract-and-sync-sample-database!)
      (mt/with-temp [:model/User {user-id :id} {:is_superuser true}]
        (mt/with-current-user user-id
          (let [table-id (t2/select-one-pk :model/Table :name "ANALYTIC_EVENTS")
                field-id (t2/select-one-pk :model/Field :table_id table-id :name "ID")
                result   (api.magic/get-automagic-dashboard :field (str field-id) nil)]
            (is (seq (:dashcards result)))
            (doseq [dashcard (:dashcards result)
                    :let     [query (get-in dashcard [:card :dataset_query])]
                    :when    query]
              (is (not= :failed (:status (qp/process-query (assoc-in query [:info :context] :ad-hoc))))
                  (str "card failed: " (get-in dashcard [:card :name]))))))))))
