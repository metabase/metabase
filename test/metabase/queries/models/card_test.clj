(ns metabase.queries.models.card-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.queries.models.card-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.actions.models :as actions.models]
   [metabase.api.common :as api]
   [metabase.audit-app.impl :as audit]
   [metabase.collections.models.collection :as collection]
   [metabase.config.core :as config]
   [metabase.dashboards.models.dashboard :as dashboard]
   [metabase.events.core :as events]
   [metabase.events.test-util :as events.tu]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.dimension.jvm :as lib-metric.dimension.jvm]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util.notebook-helpers :as notebook-helpers]
   [metabase.metrics.core :as metrics]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.models.interface :as mi]
   [metabase.notification.api.notification-test :as api.notification-test]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.queries.db :as queries.db]
   [metabase.queries.models.card :as card]
   [metabase.queries.models.parameter-card :as parameter-card]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor :as qp]
   [metabase.query-processor.card :as qp.card]
   [metabase.query-processor.card-test :as qp.card-test]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.test-util :as search.tu]
   [metabase.serialization.core :as serialization]
   [metabase.stale-test :as stale-test]
   [metabase.staleness.core :as staleness]
   [metabase.test :as mt]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest dashboard-count-test
  (testing "Check that the :dashboard_count delay returns the correct count of Dashboards a Card is in"
    (mt/with-temp [:model/Card      {card-id :id} {}
                   :model/Dashboard dash-1        {}
                   :model/Dashboard dash-2        {}]
      (letfn [(add-card-to-dash! [dash]
                (t2/insert! :model/DashboardCard
                            {:card_id      card-id
                             :dashboard_id (u/the-id dash)
                             :row          0
                             :col          0
                             :size_x       4
                             :size_y       4}))
              (get-dashboard-count []
                (-> (t2/select-one :model/Card :id card-id)
                    (t2/hydrate :dashboard_count)
                    :dashboard_count))]
        (is (= 0
               (get-dashboard-count)))
        (testing "add to a Dashboard"
          (add-card-to-dash! dash-1)
          (is (= 1
                 (get-dashboard-count))))
        (testing "add to a second Dashboard"
          (add-card-to-dash! dash-2)
          (is (= 2
                 (get-dashboard-count))))
        (testing "a series placement on another card's dashcard counts too"
          (mt/with-temp [:model/Card                {other-card-id :id} {}
                         :model/DashboardCard       {dashcard-id :id}   {:card_id      other-card-id
                                                                         :dashboard_id (u/the-id dash-1)}
                         :model/DashboardCardSeries _                   {:dashboardcard_id dashcard-id
                                                                         :card_id          card-id
                                                                         :position         0}]
            (is (= 3
                   (get-dashboard-count)))))))))

(deftest dropdown-widget-values-usage-count-test
  (let [hydrated-count (fn [card] (-> card
                                      (t2/hydrate :parameter_usage_count)
                                      :parameter_usage_count))
        default-params {:name       "Category Name"
                        :slug       "category_name"
                        :id         "_CATEGORY_NAME_"
                        :type       :category}
        card-params    (fn [card-id] (merge default-params {:values_source_type :card
                                                            :values_source_config {:card_id card-id}}))]
    (testing "With no associated cards"
      (mt/with-temp [:model/Card card]
        (is (zero? (hydrated-count card)))))
    (testing "With one"
      (mt/with-temp [:model/Card      {card-id :id :as card} {}]
        (mt/with-model-cleanup [:model/Dashboard]
          (let [_ (first (dashboard/create-dashboards!
                          [{:name (mt/random-name)
                            :creator_id (mt/user->id :rasta)
                            :parameters [(card-params card-id)]}]))]
            (is (= 1 (hydrated-count card)))))))
    (testing "With several"
      (mt/with-temp [:model/Card      {card-id :id :as card} {}]
        (mt/with-model-cleanup [:model/Dashboard]
          (let [_ (first (dashboard/create-dashboards!
                          [{:name (mt/random-name)
                            :creator_id (mt/user->id :rasta)
                            :parameters [(card-params card-id)]}]))
                _ (first (dashboard/create-dashboards!
                          [{:name (mt/random-name)
                            :creator_id (mt/user->id :rasta)
                            :parameters [(card-params card-id)]}]))
                _ (first (dashboard/create-dashboards!
                          [{:name (mt/random-name)
                            :creator_id (mt/user->id :rasta)
                            :parameters [(card-params card-id)]}]))]
            (is (= 3 (hydrated-count card)))))))))

(deftest public-sharing-test
  (testing "test that a Card's :public_uuid comes back if public sharing is enabled..."
    (tu/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Card card {:public_uuid (str (random-uuid))}]
        (is (=? u/uuid-regex
                (:public_uuid card)))))))

(deftest public-sharing-test-2
  (testing "test that a Card's :public_uuid comes back if public sharing is enabled..."
    (testing "...but if public sharing is *disabled* it should come back as `nil`"
      (tu/with-temporary-setting-values [enable-public-sharing false]
        (mt/with-temp [:model/Card card {:public_uuid (str (random-uuid))}]
          (is (= nil
                 (:public_uuid card))))))))

(defn- dummy-dataset-query
  "A dummy dataset query for testing things that don't need a real one"
  [database-id]
  {:database database-id
   :type :query
   :query {:source-table (mt/id :venues)}})

(deftest database-id-test
  (mt/with-temp [:model/Card {:keys [id]} {:name          "some name"
                                           :dataset_query (dummy-dataset-query (mt/id))
                                           :database_id   (mt/id)}]
    (testing "before update"
      (is (= {:name "some name", :database_id (mt/id)}
             (into {} (t2/select-one [:model/Card :name :database_id] :id id)))))
    (t2/update! :model/Card :id id {:name          "another name"
                                    :dataset_query (dummy-dataset-query (mt/id))})
    (testing "after update"
      (is (= {:name "another name" :database_id (mt/id)}
             (into {} (t2/select-one [:model/Card :name :database_id] :id id)))))))

(defn- table-query
  "A query of all rows of the table named `table-key` of the test data."
  [table-key]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/table mp (mt/id table-key)))))

(defn- venues-query
  "A query of all venues."
  []
  (table-query :venues))

(deftest disable-implicit-actions-if-needed-test
  (mt/with-actions-enabled
    (testing "when updating a model to include any clauses will disable implicit actions if they exist\n"
      (testing "happy paths\n"
        (let [mp   (mt/metadata-provider)
              base (lib/query
                    mp
                    (mt/mbql-query users))]
          (doseq [[f & args] [[#'lib/limit 1]
                              [#'lib/expression "id + 1" (lib/+ (lib.metadata/field mp (mt/id :users :id)) 1)]
                              [#'lib/filter (lib/> (lib.metadata/field mp (mt/id :users :id)) 2)]
                              [#'lib/breakout (-> (lib.metadata/field mp (mt/id :users :last_login))
                                                  (lib/with-temporal-bucket :month))]
                              [#'lib/aggregate (lib/count)]
                              [#'lib/join (-> (lib/join-clause (lib.metadata/table mp (mt/id :checkins)))
                                              (lib/with-join-fields :all)
                                              (lib/with-join-alias "People"))]
                              [#'lib/order-by (lib.metadata/field mp (mt/id :users :id))]
                              [#'lib/with-fields [(lib.metadata/field mp (mt/id :users :id))]]]]
            (testing (format "when applying %s to the query" (pr-str f))
              (mt/with-actions [{model-id :id
                                 query    :dataset_query}   {:type :model, :dataset_query base}
                                {action-id-1 :action-id} {:type :implicit
                                                          :kind "row/create"}
                                {action-id-2 :action-id} {:type :implicit
                                                          :kind "row/update"}]
                ;; make sure we have thing exists to start with
                (is (= 2 (t2/count :model/Action :id [:in [action-id-1 action-id-2]])))
                (is (nil? (card/update-cards! [{:id model-id :dataset_query (apply f query args)}])))
                ;; should be gone by now
                (is (= 0 (t2/count :model/Action :id [:in [action-id-1 action-id-2]])))
                (is (= 0 (t2/count :model/ImplicitAction :action_id [:in [action-id-1 action-id-2]])))
                ;; call it twice to make we don't get delete error if no actions are found Returns either zero or one
                ;; depending on the change because the query will possibly have different UUIDs
                (is (nil? (card/update-cards! [{:id model-id :dataset_query (apply f query args)}])))))))))))

(deftest disable-implicit-actions-if-needed-test-2
  (mt/with-actions-enabled
    (testing "unhappy paths\n"
      (testing "should not attempt to delete if it's not a model"
        (mt/with-temp [:model/Card {id :id} {:type          :question
                                             :dataset_query (table-query :users)}]
          (mt/with-dynamic-fn-redefs [queries.db/implicit-action-ids-for-models (fn [& _args]
                                                                                  (throw (ex-info "Should not be called" {})))]
            (is (nil? (card/update-cards! [{:id id :dataset_query (lib/limit (table-query :users) 1)}])))))))))

(deftest disable-implicit-actions-if-needed-test-3
  (mt/with-actions-enabled
    (testing "unhappy paths\n"
      (testing "only disable implicit actions, not query"
        (mt/with-actions [{model-id :id}           {:type :model, :dataset_query (table-query :users)}
                          {implicit-id :action-id} {:type :implicit}
                          {query-id :action-id}    {:type :query}]
          ;; make sure we have thing exists to start with
          (is (= 2 (t2/count :model/Action :id [:in [implicit-id query-id]])))
          (card/update-cards! [{:id model-id :dataset_query (lib/limit (table-query :users) 1)}])
          (is (not (t2/exists? :model/Action :id implicit-id)))
          (is (t2/exists? :model/Action :id query-id)))))))

(deftest disable-implicit-actions-if-needed-test-4
  (mt/with-actions-enabled
    (testing "unhappy paths\n"
      (testing "should not disable if change source table"
        (mt/with-actions [{model-id :id}           {:type :model, :dataset_query (table-query :users)}
                          {action-id-1 :action-id} {:type :implicit
                                                    :kind "row/create"}
                          {action-id-2 :action-id} {:type :implicit
                                                    :kind "row/update"}]
          ;; make sure we have thing exists to start with
          (is (= 2 (t2/count :model/Action :id [:in [action-id-1 action-id-2]])))
          ;; change source from users to categories
          (card/update-cards! [{:id model-id :dataset_query (table-query :categories)}])
          ;; actions still exists
          (is (= 2 (t2/count :model/Action :id [:in [action-id-1 action-id-2]])))
          (is (= 2 (t2/count :model/ImplicitAction :action_id [:in [action-id-1 action-id-2]]))))))))

(deftest revert-with-unchanged-native-query-keeps-result-metadata-test
  (let [query    (lib/native-query (mt/metadata-provider) "SELECT 1 AS ONE")
        metadata [{:name         "ONE"
                   :display_name "ONE"
                   :base_type    :type/Integer
                   :field_ref    [:field "ONE" {:base-type :type/Integer}]}]]
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query query :result_metadata metadata}]
      (testing "a write of the stored query without metadata keeps the stored metadata"
        (card/update-cards! [{:id card-id :name "Reverted" :dataset_query query}] {:writer :revert})
        (is (= ["ONE"] (mapv :name (t2/select-one-fn :result_metadata :model/Card :id card-id)))))
      (testing "a write of another query without metadata does not keep the stored metadata"
        (card/update-cards! [{:id card-id :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 2 AS TWO")}]
                            {:writer :revert})
        (is (not= ["ONE"] (mapv :name (t2/select-one-fn :result_metadata :model/Card :id card-id))))))))

(deftest validate-collection-namespace-test
  (mt/with-temp [:model/Collection {collection-id :id} {:namespace "currency"}]
    (testing "Shouldn't be able to create a Card in a non-normal Collection"
      (mt/with-model-cleanup [:model/Card]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"A Card can only go in Collections in the \"default\"(?: or :[a-z\-]+)+ namespace."
             (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:collection_id collection-id})]))))))))

(deftest validate-collection-namespace-test-2
  (mt/with-temp [:model/Collection {collection-id :id} {:namespace "currency"}]
    (testing "Shouldn't be able to move a Card to a non-normal Collection"
      (mt/with-temp [:model/Card {card-id :id}]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"A Card can only go in Collections in the \"default\"(?: or :[a-z\-]+)+ namespace."
             (card/update-cards! [{:id card-id :collection_id collection-id}])))))))

(deftest ^:parallel normalize-result-metadata-test
  (testing "Should normalize result metadata keys when fetching a Card from the DB"
    (let [metadata (qp.preprocess/query->expected-cols (mt/mbql-query venues))]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query   (mt/mbql-query venues)
                                                :result_metadata metadata}]
        (is (= metadata
               (t2/select-one-fn :result_metadata :model/Card :id card-id)))))))

(deftest populate-result-metadata-if-needed-test
  (doseq [[creating-or-updating f]
          {"creating" (fn [properties f]
                        (mt/with-model-cleanup [:model/Card]
                          (let [[{card-id :id}] (card/create-cards! [(merge (mt/with-temp-defaults :model/Card)
                                                                            (update properties :dataset_query #(lib/query (mt/metadata-provider) %)))]
                                                                    {:writer :sync})]
                            (f (t2/select-one-fn :result_metadata :model/Card :id card-id)))))
           "updating" (fn [changes f]
                        (mt/with-temp [:model/Card {card-id :id} {:dataset_query   (mt/mbql-query checkins)
                                                                  :result_metadata (qp.preprocess/query->expected-cols (mt/mbql-query checkins))}]
                          (card/update-cards! [(assoc (update changes :dataset_query #(lib/query (mt/metadata-provider) %)) :id card-id)] {:writer :sync})
                          (f (t2/select-one-fn :result_metadata :model/Card :id card-id))))}]
    (testing (format "When %s a Card\n" creating-or-updating)
      (testing "If result_metadata is empty, we should attempt to populate it"
        (f {:dataset_query (mt/mbql-query venues)}
           (fn [metadata]
             (is (= (map :name (qp.preprocess/query->expected-cols (mt/mbql-query venues)))
                    (map :name metadata))))))
      (testing "Don't overwrite result_metadata that was passed in"
        (let [metadata (take 1 (qp.preprocess/query->expected-cols (mt/mbql-query venues)))]
          (f {:dataset_query   (mt/mbql-query venues)
              :result_metadata metadata}
             (fn [new-metadata]
               (is (= (mt/derecordize metadata)
                      (mt/derecordize new-metadata)))))))
      (testing "Shouldn't barf if query can't be run (e.g. if query is a SQL query); set metadata to nil"
        (f {:dataset_query (mt/native-query {:query "SELECT * FROM VENUES"})}
           (fn [metadata]
             (is (= nil
                    metadata)))))
      (testing "Shouldn't remove verified result metadata from native queries (#37009)"
        (let [card-eid (u/generate-nano-id)
              metadata (-> (mt/mbql-query checkins)
                           qp.preprocess/query->expected-cols
                           mt/metadata->native-form)]
          (f (cond-> {:dataset_query   (mt/native-query {:query "SELECT * FROM CHECKINS"})
                      :result_metadata metadata
                      :entity_id       card-eid}
               (= creating-or-updating "updating")
               (assoc :verified-result-metadata? true))
             (fn [new-metadata]
               (is (= (mt/derecordize metadata)
                      (mt/derecordize new-metadata))))))))))

(defn- test-visualization-settings-normalization-1 [f]
  (testing "visualization settings should get normalized to use modern MBQL syntax"
    (testing "Field references in column settings"
      (doseq [[original expected] {[:ref [:field-literal "foo" :type/Float]]
                                   [:ref [:field "foo" {:base-type :type/Float}]]

                                   [:ref [:field-id 1]]
                                   [:ref [:field 1 nil]]

                                   [:ref [:expression "wow"]]
                                   [:ref [:expression "wow"]]}
              ;; also check that normalization of already-normalized refs is idempotent
              original [original expected]
              ;; frontend uses JSON-serialized versions of the MBQL clauses as keys
              :let     [original (json/encode original)
                        expected (json/encode expected)]]
        (testing (format "Viz settings field ref key %s should get normalized to %s"
                         (pr-str original)
                         (pr-str expected))
          (f
           {:column_settings {original {:currency "BTC"}}}
           {:column_settings {expected {:currency "BTC"}}}))))))

(defn- test-visualization-settings-normalization-2 [f]
  (testing "visualization settings should get normalized to use modern MBQL syntax"
    (testing "Other MBQL field clauses"
      (let [original {:map.type                 "region"
                      :map.region               "us_states"
                      :pivot_table.column_split {:rows    [["datetime-field" ["field-id" 807] "year"]]
                                                 :columns [["fk->" ["field-id" 805] ["field-id" 808]]]
                                                 :values  [["aggregation" 0]]}}
            expected {:map.type                 "region"
                      :map.region               "us_states"
                      :pivot_table.column_split {:rows    [[:field 807 {:temporal-unit :year}]]
                                                 :columns [[:field 808 {:source-field 805}]]
                                                 :values  [[:aggregation 0]]}}]
        (f original expected)))))

(defn- test-visualization-settings-normalization-3 [f]
  (testing "visualization settings should get normalized to use modern MBQL syntax"
    (testing "Don't normalize non-MBQL arrays"
      (let [original {:graph.show_goal  true
                      :graph.goal_value 5.9
                      :graph.dimensions ["the_day"]
                      :graph.metrics    ["total_per_day"]}]
        (f original original)))))

(defn- test-visualization-settings-normalization-4 [f]
  (testing "visualization settings should get normalized to use modern MBQL syntax"
    (testing "Don't normalize key-value pairs in maps that could be interpreted as MBQL clauses"
      (let [original {:field-id 1}]
        (f original original)))))

(defn- test-visualization-settings-normalization-5 [f]
  (testing "visualization settings should get normalized to use modern MBQL syntax"
    (testing "Don't normalize array in graph.metrics that could be interpreted as MBQL clauses"
      (let [original {:graph.metrics ["expression" "sum" "count"]}]
        (f original original)))))

(defn test-visualization-settings-normalization [f]
  (testing "visualization settings should get normalized to use modern MBQL syntax"
    (doseq [varr [#'test-visualization-settings-normalization-1
                  #'test-visualization-settings-normalization-2
                  #'test-visualization-settings-normalization-3
                  #'test-visualization-settings-normalization-4
                  #'test-visualization-settings-normalization-5]]
      (testing varr
        (varr f)))))

(deftest normalize-visualization-settings-test
  (test-visualization-settings-normalization
   (fn [original expected]
     (mt/with-temp [:model/Card {card-id :id} {:visualization_settings original}]
       (is (= expected
              (t2/select-one-fn :visualization_settings :model/Card :id card-id)))))))

(deftest ^:parallel template-tag-parameters-test
  (testing "Card with a Field filter parameter"
    (mt/with-temp [:model/Card card {:dataset_query (qp.card-test/field-filter-query)}]
      (is (= [{:id "_DATE_"
               :type :date/all-options
               :target [:dimension [:template-tag "date"]]
               :name "Check-In Date"
               :slug "date"
               :default nil
               :required false}]
             (qp.card/template-tag-parameters card))))))

(deftest ^:parallel template-tag-parameters-test-2
  (testing "Card with a non-Field-filter parameter"
    (mt/with-temp [:model/Card card {:dataset_query (qp.card-test/non-field-filter-query)}]
      (is (= [{:id "_ID_"
               :type :number/=
               :target [:variable [:template-tag "id"]]
               :name "Order ID"
               :slug "id"
               :default "1"
               :required true}]
             (qp.card/template-tag-parameters card))))))

(deftest ^:parallel template-tag-parameters-test-3
  (testing "Should ignore native query snippets and source card IDs"
    (mt/with-temp [:model/Card card {:dataset_query (qp.card-test/non-parameter-template-tag-query)}]
      (is (= [{:id "_ID_"
               :type :number/=
               :target [:variable [:template-tag "id"]]
               :name "Order ID"
               :slug "id"
               :default "1"
               :required true}]
             (qp.card/template-tag-parameters card))))))

(defn- native-query-card
  "Build a card map with a native query containing the given template tags.
  Uses lib to construct a properly normalized MBQL 5 query."
  [sql template-tags]
  {:dataset_query (lib/with-template-tags
                    (lib/native-query meta/metadata-provider sql)
                    template-tags)})

(deftest ^:parallel template-tag-parameters-text-tag-test
  (testing ":text template tag without widget-type produces :string/= parameter type (QUE2-326)"
    (let [card (native-query-card
                "SELECT * FROM PEOPLE WHERE NAME = {{name}}"
                {"name" {:id           "_NAME_"
                         :name         "name"
                         :display-name "Name"
                         :type         :text
                         :required     false
                         :default      "Alice"}})]
      (is (= [{:id       "_NAME_"
               :type     :string/=
               :target   [:variable [:template-tag "name"]]
               :name     "Name"
               :slug     "name"
               :default  "Alice"
               :required false}]
             (qp.card/template-tag-parameters card))))))

(deftest ^:parallel template-tag-parameters-boolean-tag-test
  (testing ":boolean template tag without widget-type produces :boolean/= parameter type (QUE2-326)"
    (let [card (native-query-card
                "SELECT 1 WHERE 1 = {{active}}"
                {"active" {:id           "_ACTIVE_"
                           :name         "active"
                           :display-name "Is Active"
                           :type         :boolean
                           :required     false}})]
      (is (= [{:id       "_ACTIVE_"
               :type     :boolean/=
               :target   [:variable [:template-tag "active"]]
               :name     "Is Active"
               :slug     "active"
               :default  nil
               :required false}]
             (qp.card/template-tag-parameters card))))))

(deftest ^:parallel template-tag-parameters-dimension-category-widget-test
  (testing ":dimension template tag with :category widget-type passes through widget-type (QUE2-326)"
    (let [card (native-query-card
                "SELECT * FROM PRODUCTS WHERE {{cat}}"
                {"cat" {:id           "_CAT_"
                        :name         "cat"
                        :display-name "Category"
                        :type         :dimension
                        :field-id     (meta/id :products :category)
                        :widget-type  :category}})]
      (is (= [{:id       "_CAT_"
               :type     :category
               :target   [:dimension [:template-tag "cat"]]
               :name     "Category"
               :slug     "cat"
               :default  nil
               :required false}]
             (qp.card/template-tag-parameters card))))))

(deftest validate-template-tag-field-ids-test
  (testing "Disallow saving a Card with native query Field filter template tags referencing a different Database (#14145)"
    (let [test-data-db-id   (mt/id)
          bird-counts-db-id (mt/dataset daily-bird-counts (mt/id))
          bird-counts-mp    (mt/dataset daily-bird-counts (mt/metadata-provider))
          card-data         (fn [database-id mp]
                              {:database_id   database-id
                               :dataset_query (-> (lib/native-query mp "SELECT COUNT(*) FROM PRODUCTS WHERE {{FILTER}}")
                                                  (lib/with-template-tags {"FILTER" {:id           "_FILTER_"
                                                                                     :name         "FILTER"
                                                                                     :display-name "Filter"
                                                                                     :type         :dimension
                                                                                     :field-id     (mt/id :venues :name)
                                                                                     :widget-type  :string/=
                                                                                     :default      nil}}))})
          good-card-data  (card-data test-data-db-id (mt/metadata-provider))
          bad-card-data   (card-data bird-counts-db-id bird-counts-mp)]
      (testing "Should not be able to create new Card with a filter with the wrong Database ID"
        (mt/with-model-cleanup [:model/Card]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Invalid Field Filter: Field \d+ \"VENUES\"\.\"NAME\" belongs to Database \d+ \"test-data \(h2\)\", but the query is against Database \d+ \"daily-bird-counts \(h2\)\""
               (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} bad-card-data)]))))))
      (testing "Should not be able to update a Card to have a filter with the wrong Database ID"
        (mt/with-temp [:model/Card {card-id :id} good-card-data]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"Invalid Field Filter: Field \d+ \"VENUES\"\.\"NAME\" belongs to Database \d+ \"test-data \(h2\)\", but the query is against Database \d+ \"daily-bird-counts \(h2\)\""
               (card/update-cards! [(assoc bad-card-data :id card-id)]))))))))

(deftest normalize-parameters-test
  (testing ":parameters should get normalized when coming out of the DB"
    (doseq [[target expected] {[:dimension [:field-id 1000]] [:dimension [:field 1000 nil]]
                               [:field-id 1000]              [:field 1000 nil]}]
      (testing (format "target = %s" (pr-str target))
        (mt/with-temp [:model/Card {card-id :id} {:parameter_mappings [{:parameter_id     "_CATEGORY_NAME_"
                                                                        :target target}]}]
          (is (= [{:parameter_id     "_CATEGORY_NAME_"
                   :target expected}]
                 (t2/select-one-fn :parameter_mappings :model/Card :id card-id))))))))

(deftest ^:parallel normalize-parameter-mappings-test
  (testing ":parameter_mappings should get normalized when coming out of the DB"
    (mt/with-temp [:model/Card {card-id :id} {:parameter_mappings [{:parameter_id "22486e00"
                                                                    :card_id      1
                                                                    :target       [:dimension [:field-id 1]]}]}]
      (is (= [{:parameter_id "22486e00"
               :card_id      1
               :target       [:dimension [:field 1 nil]]}]
             (t2/select-one-fn :parameter_mappings :model/Card :id card-id))))))

(deftest parameter-card-test
  (let [default-params {:name       "Category Name"
                        :slug       "category_name"
                        :id         "_CATEGORY_NAME_"
                        :type       :category}]
    (testing "parameter with source is card create ParameterCard"
      (mt/with-temp [:model/Card  {source-card-id-1 :id} {}
                     :model/Card  {source-card-id-2 :id} {}]
        (mt/with-model-cleanup [:model/Card]
          (let [{card-id :id} (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:parameters [(merge default-params
                                                                                                                                                                                                                                                                                                                              {:values_source_type    :card
                                                                                                                                                                                                                                                                                                                               :values_source_config {:card_id source-card-id-1}})]})]))]
            (is (=? [{:card_id                   source-card-id-1
                      :parameterized_object_type :card
                      :parameterized_object_id   card-id
                      :parameter_id              "_CATEGORY_NAME_"}]
                    (t2/select :model/ParameterCard :parameterized_object_type "card" :parameterized_object_id card-id)))
            (testing "update values_source_config.card_id will update ParameterCard"
              (card/update-cards! [{:id card-id :parameters [(merge default-params
                                                                    {:values_source_type    :card
                                                                     :values_source_config {:card_id source-card-id-2}})]}])
              (is (=? [{:card_id                   source-card-id-2
                        :parameterized_object_type :card
                        :parameterized_object_id   card-id
                        :parameter_id              "_CATEGORY_NAME_"}]
                      (t2/select :model/ParameterCard :parameterized_object_type "card" :parameterized_object_id card-id))))
            (testing "delete the card will delete ParameterCard"
              (card/delete-cards! [card-id])
              (is (= []
                     (t2/select :model/ParameterCard :parameterized_object_type "card" :parameterized_object_id card-id))))))))))

(deftest parameter-card-test-2
  (let [default-params {:name       "Category Name"
                        :slug       "category_name"
                        :id         "_CATEGORY_NAME_"
                        :type       :category}]
    (testing "Delete a card will delete any ParameterCard that linked to it"
      (mt/with-temp [:model/Card  {source-card-id :id} {}]
        (mt/with-model-cleanup [:model/Card]
          (let [source-params [(merge default-params
                                      {:values_source_type    :card
                                       :values_source_config {:card_id source-card-id}})]
                [{card-id-1 :id} {card-id-2 :id}] (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:parameters source-params})
                                                                       (merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:parameters source-params})])]
            ;; makes sure we have ParameterCard to start with
            (is (=? [{:card_id                   source-card-id
                      :parameterized_object_type :card
                      :parameterized_object_id   card-id-1
                      :parameter_id              "_CATEGORY_NAME_"}
                     {:card_id                   source-card-id
                      :parameterized_object_type :card
                      :parameterized_object_id   card-id-2
                      :parameter_id              "_CATEGORY_NAME_"}]
                    (t2/select :model/ParameterCard :card_id source-card-id {:order-by [[:parameterized_object_id :asc]]})))
            (card/delete-cards! [source-card-id])
            (is (= []
                   (t2/select :model/ParameterCard :card_id source-card-id)))))))))

(deftest delete-card-resets-parameters-sourced-from-it-test
  (testing "deleting Card resets parameters of Dashboards and Cards that take their values from it"
    (mt/with-temp [:model/Card {source-card-id :id} {}]
      (mt/with-model-cleanup [:model/Card :model/Dashboard]
        (let [parameter {:name                 "Category"
                         :slug                 "category"
                         :id                   "category"
                         :type                 :category
                         :values_source_type   :card
                         :values_source_config {:card_id source-card-id}}
              [{card-id :id}] (card/create-cards! [{:creator_id    (mt/user->id :rasta)
                                                    :database_id   (mt/id)
                                                    :dataset_query (table-query :venues)
                                                    :display       :table
                                                    :name          "Parameterized"
                                                    :visualization_settings {}
                                                    :parameters    [parameter]}])
              [{dashboard-id :id}] (dashboard/create-dashboards! [{:name       "Dashboard"
                                                                   :creator_id (mt/user->id :rasta)
                                                                   :parameters [parameter]}])]
          (card/delete-cards! [source-card-id])
          (is (= [[nil nil]]
                 (map (juxt :values_source_type :values_source_config)
                      (t2/select-one-fn :parameters :model/Card :id card-id))))
          (is (= [[nil nil]]
                 (map (juxt :values_source_type :values_source_config)
                      (t2/select-one-fn :parameters :model/Dashboard :id dashboard-id)))))))))

(deftest do-not-update-parameter-card-if-it-doesn't-change-test
  (testing "Do not update ParameterCard if updating a Dashboard doesn't change the parameters"
    (mt/with-temp [:model/Card  {source-card-id :id} {}
                   :model/Card  {card-id-1 :id}      {:parameters [{:name       "Category Name"
                                                                    :slug       "category_name"
                                                                    :id         "_CATEGORY_NAME_"
                                                                    :type       :category
                                                                    :values_source_type    :card
                                                                    :values_source_config {:card_id source-card-id}}]}]
      (mt/with-dynamic-fn-redefs [parameter-card/sync-parameter-cards! (fn [& _] (throw (ex-info "Should not be called" {})))]
        (t2/update! :model/Card :id card-id-1 {:name "new name"})))))

(deftest cleanup-parameter-on-card-changes-test
  (mt/dataset test-data
    (mt/with-temp
      [:model/Card        {source-card-id :id} (merge (mt/card-with-source-metadata-for-query
                                                       (mt/mbql-query products {:fields [(mt/$ids $products.title)
                                                                                         (mt/$ids $products.category)]
                                                                                :limit 5}))
                                                      {:database_id (mt/id)
                                                       :table_id    (mt/id :products)})]
      (mt/with-model-cleanup [:model/Dashboard]
        (let [dashboard (first (dashboard/create-dashboards!
                                [{:name (mt/random-name)
                                  :creator_id (mt/user->id :rasta)
                                  :parameters [{:name       "Param 2"
                                                :id         "param_2"
                                                :type       :category
                                                :values_source_type    :card
                                                :values_source_config {:card_id source-card-id
                                                                       :value_field (mt/$ids $products.category)}}]}]))]
          (mt/with-model-cleanup [:model/Card]
            (let [card (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:parameters [{:name                  "Param 1"
                                                                                                                                                                                                                                                                                                                 :id                    "param_1"
                                                                                                                                                                                                                                                                                                                 :type                  :category
                                                                                                                                                                                                                                                                                                                 :values_source_type    :card
                                                                                                                                                                                                                                                                                                                 :values_source_config {:card_id source-card-id
                                                                                                                                                                                                                                                                                                                                        :value_field (mt/$ids $products.title)}}]})]))]
              ;; check if we had parametercard to starts with
              (is (=? [{:card_id                   source-card-id
                        :parameter_id              "param_1"
                        :parameterized_object_type :card
                        :parameterized_object_id   (:id card)}
                       {:card_id                   source-card-id
                        :parameter_id              "param_2"
                        :parameterized_object_type :dashboard
                        :parameterized_object_id   (:id dashboard)}]
                      (t2/select :model/ParameterCard :card_id source-card-id {:order-by [[:parameter_id :asc]]})))
              ;; update card with removing the products.category
              (testing "on update result_metadata"
                (card/update-cards! [(assoc (mt/card-with-source-metadata-for-query
                                             (-> (table-query :products)
                                                 (lib/with-fields [(lib.metadata/field (mt/metadata-provider) (mt/id :products :title))])
                                                 (lib/limit 5))) :id source-card-id)])
                (testing "ParameterCard for dashboard is removed"
                  (is (=? [{:card_id                   source-card-id
                            :parameter_id              "param_1"
                            :parameterized_object_type :card
                            :parameterized_object_id   (:id card)}]
                          (t2/select :model/ParameterCard :card_id source-card-id))))
                (testing "update the dashboard parameter and remove values_config of dashboard"
                  (is (=? [{:id   "param_2"
                            :name "Param 2"
                            :type :category}]
                          (t2/select-one-fn :parameters :model/Dashboard :id (:id dashboard))))
                  (testing "but no changes with parameter on card"
                    (is (=? [{:name                 "Param 1"
                              :id                   "param_1"
                              :type                 :category
                              :values_source_type   :card
                              :values_source_config {:card_id     source-card-id
                                                     :value_field (mt/$ids $products.title)}}]
                            (t2/select-one-fn :parameters :model/Card :id (:id card)))))))
              (testing "on archive card"
                (card/update-cards! [{:id source-card-id :archived true}])
                (testing "ParameterCard for card is removed"
                  (is (=? [] (t2/select :model/ParameterCard :card_id source-card-id))))
                (testing "update the dashboard parameter and remove values_config of card"
                  (is (=? [{:id   "param_1"
                            :name "Param 1"
                            :type :category}]
                          (t2/select-one-fn :parameters :model/Card :id (:id card)))))))))))))

(deftest cleanup-parameter-join-aliased-value-field-test
  (let [mp                (mt/metadata-provider)
        venue-table       (lib.metadata/table mp (mt/id :venues))
        categories-table  (lib.metadata/table mp (mt/id :categories))
        venue-category-id (lib.metadata/field mp (mt/id :venues :category_id))
        categories-id     (lib.metadata/field mp (mt/id :categories :id))
        categories-name   (lib.metadata/field mp (mt/id :categories :name))
        venues-query      (lib/query mp venue-table)
        source-query-1    (lib/join venues-query
                                    (lib/join-clause categories-table
                                                     [(lib/= venue-category-id categories-id)]))
        source-query-2    (lib/join venues-query
                                    (-> (lib/join-clause categories-table
                                                         [(lib/= venue-category-id categories-id)])
                                        (lib/with-join-fields [categories-name])))]
    (mt/with-temp
      [:model/Card {source-card-id :id} (mt/card-with-source-metadata-for-query source-query-1)]
      (mt/with-model-cleanup [:model/Card]
        (let [{param-card-id :id
               param-card-params :parameters} (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} {:parameters [{:name                 "Category name"
                                                                                                                                                                                                                                                                                                                                        :slug                 "category_name"
                                                                                                                                                                                                                                                                                                                                        :id                   "category_name_param"
                                                                                                                                                                                                                                                                                                                                        :type                 :string/=
                                                                                                                                                                                                                                                                                                                                        :values_query_type    :list
                                                                                                                                                                                                                                                                                                                                        :values_source_type   :card
                                                                                                                                                                                                                                                                                                                                        :values_source_config {:card_id     source-card-id
                                                                                                                                                                                                                                                                                                                                                               :value_field [:field "Categories__NAME" {:base-type :type/Text}]}}]})]))]
          (testing "saving the source card with different columns that still include the value_field keeps the parameter config"
            (card/update-cards! [(assoc (mt/card-with-source-metadata-for-query source-query-2) :id source-card-id)])
            (is (= param-card-params
                   (t2/select-one-fn :parameters :model/Card :id param-card-id))))
          (testing "removing the join from the source card removes the parameter config"
            (card/update-cards! [(assoc (mt/card-with-source-metadata-for-query venues-query) :id source-card-id)])
            (is (= [{:name "Category name",
                     :slug "category_name",
                     :id "category_name_param",
                     :type :string/=,
                     :values_query_type :list,
                     :values_source_type nil}]
                   (t2/select-one-fn :parameters :model/Card :id param-card-id)))))))))

(defn- content-dependencies [card]
  (into #{}
        (remove (comp #{:model/Database :model/Table :model/Field} first))
        (first (serialization/export-dependencies :model/Card [(t2/select-one :model/Card :id (:id card))]))))

(deftest ^:parallel export-dependencies-test
  (testing "regular cards don't depend on any content"
    (mt/with-temp [:model/Card card {:name "some card"}]
      (is (empty? (content-dependencies card))))))

(deftest ^:parallel export-dependencies-test-2
  (testing "cards which have another card as the source depend on that card"
    (mt/with-temp [:model/Card card1 {:name "base card"}
                   :model/Card card2 {:name "derived card"
                                      :dataset_query {:database (mt/id)
                                                      :type     :query
                                                      :query    {:source-table (str "card__" (:id card1))}}}]
      (is (empty? (content-dependencies card1)))
      (is (= #{[:model/Card (:id card1)]}
             (content-dependencies card2))))))

(deftest ^:parallel export-dependencies-test-3
  (testing "cards that has a native template tag"
    (mt/with-temp [:model/NativeQuerySnippet snippet {:name "category" :content "category = 'Gizmo'"}
                   :model/Card               card
                   {:name          "Business Card"
                    :dataset_query {:database (mt/id)
                                    :type     :native
                                    :native   {:template-tags {:snippet {:name         "snippet"
                                                                         :display-name "Snippet"
                                                                         :type         :snippet
                                                                         :snippet-name "snippet"
                                                                         :snippet-id   (:id snippet)}}
                                               :query         "select * from products where {{snippet}}"}}}]
      (is (= #{[:model/NativeQuerySnippet (:id snippet)]}
             (content-dependencies card))))))

(deftest ^:parallel excluded-only-timeline-events-deps-test
  (testing "card that only excludes events loads after timeline owning them"
    (mt/with-temp [:model/Timeline      timeline         {}
                   :model/TimelineEvent {event-id :id}   {:timeline_id (:id timeline)}
                   :model/Card          card {:visualization_settings {:timeline.excluded_timeline_event_ids [event-id]}}]
      (let [exported (concat (serialization/export-batch :model/Timeline [timeline])
                             (serialization/export-batch :model/Card [card]))
            by-key   (into {} (map (juxt serialization/key-of identity)) exported)
            order    (serialization/load-order (keys by-key) (partial mapv by-key))]
        (is (= [:model/Timeline :model/Card] (map :model order)))))))

(deftest ^:parallel export-dependencies-test-4
  (testing "cards which have parameter's source is another card"
    (mt/with-temp [:model/Card card1 {:name "base card"}
                   :model/Card card2 {:name       "derived card"
                                      :parameters [{:id                   "valid-id"
                                                    :type                 :id
                                                    :values_source_type   :card
                                                    :values_source_config {:card_id (:id card1)}}]}]
      (is (= #{[:model/Card (:id card1)]}
             (content-dependencies card2))))))

(defn- action-events-during!
  "The set of `[topic action-id archived?]` for the action events `thunk` publishes."
  [thunk]
  (let [published (atom #{})]
    (with-redefs [events/publish-event! (fn [topic {:keys [changes]}]
                                          (when (#{:event/action-create :event/action-update :event/action-delete} topic)
                                            (doseq [{:keys [object previous-object]} changes
                                                    :let [action (or object previous-object)]]
                                              (swap! published conj [topic (:id action) (boolean (:archived action))]))))]
      (thunk))
    @published))

(defn- action-event-users-during!
  "The set of `:user-id`s of the action events `thunk` publishes."
  [thunk]
  (let [users (atom #{})]
    (with-redefs [events/publish-event! (fn [topic {:keys [user-id]}]
                                          (when (#{:event/action-create :event/action-update :event/action-delete} topic)
                                            (swap! users conj user-id)))]
      (thunk))
    @users))

(defn- do-with-model-actions!
  "Runs `f` with `{:model-id :implicit :query :archived}`: a model with an implicit action, a query action, and an
  already-archived query action."
  [f]
  (mt/with-temp [:model/Card   {model-id :id} {:type :model :dataset_query (mt/mbql-query venues)}
                 :model/Action {implicit :id} {:type :implicit :name "Create" :model_id model-id}
                 :model/Action {query :id}    {:type :query :name "Rename" :model_id model-id}
                 :model/Action {archived :id} {:type :query :name "Old" :model_id model-id :archived true
                                               :archived_directly true}]
    ;; the implicit_action row is what marks an action implicit to the queries that retire them
    (t2/insert! :model/ImplicitAction {:action_id implicit :kind "row/create"})
    (f {:model-id model-id :implicit implicit :query query :archived archived})))

(defn- update-model!
  "Updates the model Card with `model-id` through [[card/update-cards!]]."
  [model-id changes]
  (mt/with-test-user :crowberto
    (card/update-cards! [(assoc changes :id model-id)])))

(defn- filtered-venues-query
  "A venues query with a filter, which does not support implicit actions."
  []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/filter (lib/> (lib.metadata/field mp (mt/id :venues :price)) 1)))))

(deftest model-becoming-question-publishes-action-events-test
  (testing "update-cards! announces the actions it deletes when a model becomes a question"
    (do-with-model-actions!
     (fn [{:keys [model-id implicit query archived]}]
       (is (= #{[:event/action-delete implicit false]
                [:event/action-delete query false]
                [:event/action-delete archived true]}
              (action-events-during! #(update-model! model-id {:type :question}))))))))

(deftest model-query-without-implicit-support-publishes-action-events-test
  (testing "GHY-4722: update-cards! announces the implicit actions it deletes when a model query no longer supports them"
    (do-with-model-actions!
     (fn [{:keys [model-id implicit]}]
       (is (= #{[:event/action-delete implicit false]}
              (action-events-during! #(update-model! model-id {:dataset_query (filtered-venues-query)}))))))))

(deftest model-move-publishes-action-events-test
  (testing "update-cards! announces the unarchived actions that move with a model to another collection"
    (mt/with-temp [:model/Collection {coll-id :id} {}]
      (do-with-model-actions!
       (fn [{:keys [model-id implicit query archived]}]
         (is (= #{[:event/action-update implicit false]
                  [:event/action-update query false]
                  [:event/action-update archived true]}
                (action-events-during! #(update-model! model-id {:collection_id coll-id})))))))))

(deftest question-move-publishes-action-events-test
  (testing "update-cards! announces the actions that move with a question"
    (mt/with-temp [:model/Collection {coll-id :id}     {}
                   :model/Card       {question-id :id} {:type :question :dataset_query (mt/mbql-query venues)}
                   :model/Action     {action-id :id}   {:type :query :name "On a question" :model_id question-id}]
      (is (= #{[:event/action-update action-id false]}
             (action-events-during! #(update-model! question-id {:collection_id coll-id})))))))

(deftest model-archive-deletes-actions-test
  (testing "archiving a model deletes its actions, and unarchiving it brings none back"
    (do-with-model-actions!
     (fn [{:keys [model-id implicit query archived]}]
       (is (= #{[:event/action-delete implicit false]
                [:event/action-delete query false]
                [:event/action-delete archived true]}
              (action-events-during! #(update-model! model-id {:archived true}))))
       (is (not (t2/exists? :model/Action :model_id model-id)))
       (update-model! model-id {:archived false})
       (is (not (t2/exists? :model/Action :model_id model-id)))))))

(deftest model-actions-follow-model-collection-test
  (testing "the actions of a model are kept in the model's collection"
    (mt/with-temp [:model/Collection {coll-1 :id} {}
                   :model/Collection {coll-2 :id} {}
                   :model/Card       {model-id :id} {:type :model :collection_id coll-1 :dataset_query (mt/mbql-query venues)}
                   :model/Action     {action-id :id} {:type :query :name "Rename" :model_id model-id :collection_id coll-1}]
      (let [action-collection #(t2/select-one-fn :collection_id :model/Action :id action-id)]
        (testing "an inserted action takes its model's collection"
          (is (= coll-1 (action-collection))))
        (testing "moving the model moves its actions"
          (card/update-cards! [{:id model-id :collection_id coll-2}])
          (is (= coll-2 (action-collection)))
          (card/update-cards! [{:id model-id :collection_id nil}])
          (is (nil? (action-collection))))))))

(deftest model-changes-outside-update-card-publish-no-user-action-events-test
  (testing "GHY-4722: a serdes load writes models with t2 directly, and the action events it makes name no user, so nothing records them"
    (testing "a model becoming a question"
      (do-with-model-actions!
       (fn [{:keys [model-id]}]
         (is (= #{nil} (action-event-users-during! #(card/update-cards! [{:id model-id :type :question}])))))))
    (testing "a model query that no longer supports implicit actions"
      (do-with-model-actions!
       (fn [{:keys [model-id]}]
         (is (= #{nil} (action-event-users-during! #(card/update-cards! [{:id model-id :dataset_query (filtered-venues-query)}])))))))
    (testing "a deleted model"
      (do-with-model-actions!
       (fn [{:keys [model-id]}]
         (is (= #{nil} (action-event-users-during! #(card/delete-cards! [model-id])))))))))

(deftest ^:parallel extract-result-metadata-non-model-test
  (testing "non-model Card extraction drops :result_metadata entirely"
    (let [metadata (qp.preprocess/query->expected-cols (mt/mbql-query venues))
          query    (mt/mbql-query venues)]
      (doseq [card-type [:question :metric]]
        (testing (str "Card with :type " card-type)
          (mt/with-temp [:model/Card {card-id :id} {:type            card-type
                                                    :dataset_query   query
                                                    :result_metadata metadata}]
            (let [extracted (first (serialization/export-batch :model/Card [(t2/select-one :model/Card :id card-id)]))]
              (is (not (contains? extracted :result_metadata))))))))))

(deftest ^:parallel extract-result-metadata-model-test
  (testing "model Card extraction keeps :name + snake-cased model-preserved-keys only"
    (let [base     (qp.preprocess/query->expected-cols (mt/mbql-query venues))
          metadata (mapv #(assoc %
                                 :display_name             "Custom!"
                                 :semantic_type            :type/Category
                                 :visibility_type          :normal
                                 :description              "desc"
                                 :fingerprint              {:global {:distinct-count 100}}
                                 :lib/desired-column-alias "bloat"
                                 :qp/internal-flag         true)
                         base)
          query    (mt/mbql-query venues)]
      (mt/with-temp [:model/Card {card-id :id} {:type            :model
                                                :dataset_query   query
                                                :result_metadata metadata}]
        (let [extracted (first (serialization/export-batch :model/Card [(t2/select-one :model/Card :id card-id)]))
              cols      (:result_metadata extracted)
              ;; mirror the export's transformation exactly so this test stays in sync with
              ;; production if (lib/model-preserved-keys false) ever changes
              allowed   (into #{:name} (map u/->snake_case_en) (lib/model-preserved-keys false))
              leaked    (into #{} (mapcat #(remove allowed (keys %))) cols)]
          (is (seq cols))
          (is (= #{} leaked)
              "no key outside the allowed set leaks through (including bloat keys deliberately seeded)")
          (is (every? #(= "Custom!" (:display_name %)) cols)
              "user-set :display_name survives"))))))

(deftest ^:parallel extract-result-metadata-native-model-test
  (testing "native model Card extraction preserves :id (as a field FK) and structural column types"
    ;; Native model columns can't be re-derived from the query at import time without executing the
    ;; SQL, so their :base_type/:effective_type must survive extract (GHY-4043). Unlike MBQL models,
    ;; native models serialize through the native-card whitelist, not model-preserved-keys.
    (mt/with-temp [:model/Card {card-id :id}
                   {:type            :model
                    :dataset_query   (mt/native-query {:query "SELECT ID FROM VENUES"})
                    :result_metadata [{:name          "ID"
                                       :id            (mt/id :venues :id)
                                       :display_name  "Venue ID"
                                       :semantic_type :type/PK
                                       :base_type     :type/BigInteger}]}]
      (let [extracted (first (serialization/export-batch :model/Card [(t2/select-one :model/Card :id card-id)]))
            col      (first (:result_metadata extracted))]
        (is (= #{:name :id :display_name :semantic_type :base_type}
               (set (keys col)))
            "exact set of keys preserved for this fixture (one col with these inputs)")
        (is (= "Venue ID" (:display_name col)))
        (is (= :type/BigInteger (:base_type col))
            "native model keeps structural type info the target can't re-derive")
        ;; :id should be portablized to a Field FK path: [db-name schema table-name field-name]
        (is (=? [string? "PUBLIC" "VENUES" "ID"] (:id col)))))))

(deftest ^:parallel native-model-load-keeps-exported-metadata-test
  (testing "a native model whose metadata can't be inferred keeps the exported columns with the changed overrides"
    (let [query    (lib/native-query (mt/metadata-provider) "SELECT 1 AS ONE")
          exported [{:name         "ONE"
                     :display_name "New name"
                     :base_type    :type/Integer
                     :field_ref    [:field "ONE" {:base-type :type/Integer}]}]
          [item]   (serialization/before-load :model/Card
                                              [{:row   {:type            :model
                                                        :dataset_query   query
                                                        :result_metadata exported}
                                                :local {:result_metadata [(assoc (first exported)
                                                                                 :display_name "Old name")]}}])]
      (is (= exported (get-in item [:row :result_metadata]))))))

(deftest load-metric-with-both-dimension-list-formats-keeps-curated-list-test
  (testing "a metric whose file holds a curated list and a list in the earlier format loads the curated list, and
            does not write the earlier one"
    (let [mp       (mt/metadata-provider)
          query    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                       (lib/aggregate (lib/count)))
          tax-id   "00000000-0000-4000-8000-000000000001"
          total-id "00000000-0000-4000-8000-000000000002"
          total-field (mt/id :orders :total)
          curated  [{:id tax-id, :name "TAX", :column "TAX"}]
          [item]   (serialization/before-load :model/Card
                                              [{:row {:type               :metric
                                                      :dataset_query      query
                                                      :curated_dimensions curated
                                                      :dimensions_for_downgrade
                                                      [{:id total-id, :name "TOTAL"}]
                                                      :dimension_mappings_for_downgrade
                                                      [{:type         :table
                                                        :table-id     (mt/id :orders)
                                                        :dimension-id total-id
                                                        :target       [:field {} total-field]}]}}])]
      (is (= {:curated_dimensions curated}
             (select-keys (:row item) [:curated_dimensions :dimensions_for_downgrade
                                       :dimension_mappings_for_downgrade :dimensions :dimension_mappings]))))))

(deftest serdes-load-legacy-query-integer-literals-test
  (testing "a Card loaded from a legacy-MBQL export keeps integer literals in comparisons and runs"
    (let [db-name  (t2/select-one-fn :name :model/Database :id (mt/id))
          price-id (mt/id :venues :price)]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
        (let [extracted (first (serialization/export-batch :model/Card [(t2/select-one :model/Card :id card-id)]))
              ;; `price-id` is the Field ID of VENUES.PRICE, so coercing it would silently filter on that column
              legacy    {:database db-name
                         :type     "query"
                         :query    {:source-table [db-name "PUBLIC" "VENUES"]
                                    :aggregation  [["count"]]
                                    :filter       ["=" price-id price-id]
                                    :joins        [{:source-table [db-name "PUBLIC" "CATEGORIES"]
                                                    :alias        "C"
                                                    :strategy     "left-join"
                                                    :condition    ["=" 1 1]}]}}]
          (serialization/load :model/Card [(assoc extracted :dataset_query legacy)])
          (let [query (t2/select-one-fn :dataset_query :model/Card :id card-id)]
            (is (=? {:stages [{:filters [[:= {} price-id price-id]]
                               :joins   [{:conditions [[:= {} 1 1]]}]}]}
                    query))
            (is (= [[(* 100 75)]]
                   (mt/rows (qp/process-query query))))))))))

(deftest funnel-rows-with-numeric-keys-survive-save-test
  (testing "funnel rows keyed by numbers keep their keys and names on insert, select and update"
    (let [rows [{:key 2 :name 2 :enabled true}
                {:key 1 :name 1 :enabled false}]]
      (mt/with-temp [:model/Card {card-id :id} {:display                :funnel
                                                :visualization_settings {:funnel.dimension "STEP"
                                                                         :funnel.metric    "count"
                                                                         :funnel.rows      rows}}]
        (is (= rows
               (:funnel.rows (t2/select-one-fn :visualization_settings :model/Card :id card-id))))
        (t2/update! :model/Card :id card-id {:name "Funnel Steps"})
        (is (= rows
               (:funnel.rows (t2/select-one-fn :visualization_settings :model/Card :id card-id))))))))

(deftest ^:parallel pie-percent-visibility-normalized-on-select-test
  (testing "the deprecated pie legend settings are normalized to the percent visibility on select"
    (mt/with-temp [:model/Card {card-id :id} {:visualization_settings {:pie.show_legend true}}]
      (is (= {:pie.show_legend        true
              :pie.percent_visibility "inside"}
             (t2/select-one-fn :visualization_settings :model/Card :id card-id))))))

(deftest pie-percent-visibility-normalized-on-update-test
  (testing "the deprecated pie legend settings are normalized to the percent visibility and persisted on update"
    (mt/with-temp [:model/Card {card-id :id} {:visualization_settings {:pie.show_legend true}}]
      (t2/update! :model/Card :id card-id {:name "Favorite Toucan Foods"})
      (is (= {:pie.show_legend        true
              :pie.percent_visibility "inside"}
             (-> (t2/select-one (t2/table-name :model/Card) {:where [:= :id card-id]})
                 :visualization_settings
                 json/decode+kw))))))

(deftest select-reads-no-column-kept-for-downgrade-test
  (testing "a Card read with every column holds none of the columns kept only for a downgrade"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (t2/query-one {:update (t2/table-name :model/Card)
                     :set    {:dimensions_for_downgrade         "[]"
                              :dimension_mappings_for_downgrade "[]"}
                     :where  [:= :id card-id]})
      (is (not-any? #{:dimensions_for_downgrade :dimension_mappings_for_downgrade :card_schema_for_downgrade
                      :card_schema}
                    (keys (t2/select-one :model/Card :id card-id))))
      (testing "and a new Card gets the card_schema a downgrade reads as current, which the model does not write"
        (is (= 24 (t2/select-one-fn :card_schema_for_downgrade (t2/table-name :model/Card) :id card-id)))))))

(deftest storing-metabase-version
  (testing "Newly created Card should know a Metabase version used to create it"
    (mt/with-temp [:model/Card card {}]
      (is (= config/mb-version-string (:metabase_version card)))
      (with-redefs [config/mb-version-string "blablabla"]
        (t2/update! :model/Card :id (:id card) {:description "test"}))
      ;; we store version of metabase which created the card
      (is (= config/mb-version-string
             (t2/select-one-fn :metabase_version :model/Card :id (:id card)))))))

(deftest ^:parallel changed?-test
  (let [changed? (fn [a b] (#'card/changed? a b))]
    (is (changed? {:a "a"} {:a "b"}))
    (is (not (changed? {:a "a" :b "b"} {:b "b"})))
    (is (not (changed? {:a "a"} {})))
    (is (not (changed? {} {})))
    (is (thrown? clojure.lang.ExceptionInfo (changed? {:a "a"} {:b "b"})))
    (is (thrown? clojure.lang.ExceptionInfo (changed? {:a "a"} {:a "a" :b "b"})))))

(deftest hydrate-dashboard-count-test
  (testing "cards associated with more than 1 dashboard"
    (mt/with-temp [:model/Card {card-id :id} {}
                   :model/Dashboard {dashboard-id-1 :id} {}
                   :model/Dashboard {dashboard-id-2 :id} {}
                   :model/DashboardCard _ {:dashboard_id dashboard-id-1 :card_id card-id}
                   :model/DashboardCard _ {:dashboard_id dashboard-id-2 :card_id card-id}]
      (let [card-with-dashboard-count (t2/hydrate (t2/select-one :model/Card :id card-id) :dashboard_count)]
        (testing "dashboard_count is equal to 2"
          (is (= 2 (:dashboard_count card-with-dashboard-count)))))))
  (testing "cards with no associated dashboard"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [card-with-dashboard-count (t2/hydrate (t2/select-one :model/Card :id card-id) :dashboard_count)]
        (testing "dashboard_count is 0"
          (is (= 0 (:dashboard_count card-with-dashboard-count))))))))

(deftest hydrate-parameter-usage-count-test
  (testing "cards used as parameter sources by multiple dashboards"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (mt/with-model-cleanup [:model/Dashboard]
        (let [_ (first (dashboard/create-dashboards!
                        [{:name (mt/random-name)
                          :creator_id (mt/user->id :rasta)
                          :parameters [{:id "param-1"
                                        :type :category
                                        :values_source_type :card
                                        :values_source_config {:card_id card-id}}]}]))
              _ (first (dashboard/create-dashboards!
                        [{:name (mt/random-name)
                          :creator_id (mt/user->id :rasta)
                          :parameters [{:id "param-2"
                                        :type :category
                                        :values_source_type :card
                                        :values_source_config {:card_id card-id}}]}]))
              card-with-usage-count (t2/hydrate (t2/select-one :model/Card :id card-id) :parameter_usage_count)]
          (testing "parameter_usage_count is equal to 2"
            (is (= 2 (:parameter_usage_count card-with-usage-count))))))))
  (testing "cards not used as parameter sources"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [card-with-usage-count (t2/hydrate (t2/select-one :model/Card :id card-id) :parameter_usage_count)]
        (testing "parameter_usage_count is 0"
          (is (= 0 (:parameter_usage_count card-with-usage-count))))))))

(deftest ^:parallel average-query-time-and-last-query-started-test
  (let [now       (t/offset-date-time)
        yesterday (t/minus now (t/days 1))]
    (mt/with-temp
      [:model/Card           card {}
       :model/QueryExecution _qe1 {:card_id      (:id card)
                                   :started_at   now
                                   :cache_hit    false
                                   :running_time 50}
       :model/QueryExecution _qe2 {:card_id      (:id card)
                                   :started_at   yesterday
                                   :cache_hit    false
                                   :running_time 100}]
      (is (= 75 (-> card (t2/hydrate :average_query_time) :average_query_time int)))
      ;; the DB might save last_query_start with a different level of precision than the JVM does, on my machine
      ;; `offset-date-time` returns nanosecond precision (9 decimal places) but `last_query_start` is coming back with
      ;; microsecond precision (6 decimal places). We don't care about such a small difference, just strip it off of the
      ;; times we're comparing.
      (is (= (.withNano now 0)
             (-> (-> card (t2/hydrate :last_query_start) :last_query_start)
                 t/offset-date-time
                 (.withNano 0)))))))

(deftest ^:parallel average-query-time-and-last-query-started-ignore-dynamic-goal-runs-test
  (testing "a dynamic goal's runs of a card aren't the card's own runs"
    (let [now       (t/offset-date-time)
          yesterday (t/minus now (t/days 1))]
      (mt/with-temp
        [:model/Card           card {}
         :model/QueryExecution _qe1 {:card_id      (:id card)
                                     :started_at   yesterday
                                     :cache_hit    false
                                     :running_time 50}
         :model/QueryExecution _qe2 {:card_id      (:id card)
                                     :context      :dynamic-goal
                                     :started_at   now
                                     :cache_hit    false
                                     :running_time 950}]
        (is (= 50 (-> card (t2/hydrate :average_query_time) :average_query_time int)))
        (is (= (.withNano ^java.time.OffsetDateTime yesterday 0)
               (-> (-> card (t2/hydrate :last_query_start) :last_query_start)
                   t/offset-date-time
                   (.withNano 0))))))))

(deftest save-mbql5-card-test
  (testing "App DB CRUD should work for a Card with an MBQL 5 query (#39024)"
    (let [metadata-provider (mt/metadata-provider)
          venues            (lib.metadata/table metadata-provider (mt/id :venues))
          query             (lib/query metadata-provider venues)]
      (mt/with-temp [:model/Card card {:dataset_query query}]
        (testing "Save to app DB: table_id and database_id should get populated"
          (is (=? {:dataset_query {:lib/type     :mbql/query
                                   :database     (mt/id)
                                   :stages       [{:lib/type :mbql.stage/mbql, :source-table (mt/id :venues)}]
                                   :lib/metadata metadata-provider}
                   :table_id      (mt/id :venues)
                   :database_id   (mt/id)}
                  card)))
        (testing "Save to app DB: Check MBQL 5 query was serialized to app DB in a sane way. Metadata provider should be removed"
          (is (= {"lib/type" "mbql/query"
                  "database" (mt/id)
                  "stages"   [{"lib/type"     "mbql.stage/mbql"
                               "source-table" (mt/id :venues)}]}
                 (json/decode (t2/select-one-fn :dataset_query (t2/table-name :model/Card) :id (u/the-id card))))))
        (testing "fetch from app DB"
          (is (=? {:dataset_query {:lib/type     :mbql/query
                                   :database     (mt/id)
                                   :stages       [{:lib/type :mbql.stage/mbql, :source-table (mt/id :venues)}]
                                   :lib/metadata (mt/metadata-provider)}
                   :query_type    :query
                   :table_id      (mt/id :venues)
                   :database_id   (mt/id)}
                  (t2/select-one :model/Card :id (u/the-id card)))))
        (testing "Update query: change table to ORDERS; query and table_id should reflect that"
          (let [orders (lib.metadata/table metadata-provider (mt/id :orders))]
            (is (= 1
                   (t2/update! :model/Card :id (u/the-id card)
                               {:dataset_query (lib/query metadata-provider orders)})))
            (is (=? {:dataset_query {:lib/type     :mbql/query
                                     :database     (mt/id)
                                     :stages       [{:lib/type :mbql.stage/mbql, :source-table (mt/id :orders)}]
                                     :lib/metadata (mt/metadata-provider)}
                     :query_type    :query
                     :table_id      (mt/id :orders)
                     :database_id   (mt/id)}
                    (t2/select-one :model/Card :id (u/the-id card))))))))))

(deftest audit-card-permissions-test
  (testing "Cards in audit collections are not readable or writable on OSS, even if they exist (#42645)"
    ;; Here we're testing the specific scenario where an EE instance is downgraded to OSS, but still has the audit
    ;; collections and cards installed. Since we can't load audit content on OSS, let's just redef the audit collection
    ;; to a temp collection and ensure permission checks work properly.
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Collection collection {}
                     :model/Card       card       {:collection_id (:id collection)}]
        (mt/with-dynamic-fn-redefs [audit/audit-collection-ids (constantly {:audit-collection-id (:id collection)})]
          (mt/with-test-user :rasta
            (is (false? (mi/can-read? (t2/hydrate card :can_read))))
            (is (false? (mi/can-write? (t2/hydrate card :can_write)))))
          (mt/with-test-user :crowberto
            (is (false? (mi/can-read? (t2/hydrate card :can_read))))
            (is (false? (mi/can-write? (t2/hydrate card :can_write))))))))))

(deftest card-in-a-data-apps-collection-is-admin-only-test
  (testing "Only administrators write a card in a collection of the data apps namespace"
    (mt/with-temp [:model/Collection {collection-id :id} {:namespace "data-apps"}
                   :model/Card       card                {:collection_id collection-id
                                                          :dataset_query (mt/mbql-query venues)}]
      (mt/with-test-user :crowberto
        (is (true? (mi/can-write? (t2/hydrate card :can_write))))
        (is (true? (mi/can-write? (t2/hydrate (t2/select-one :model/Card :id (:id card)) :can_write))))
        (is (true? (mi/can-write? (t2/hydrate card :can_write))))
        (is (true? (mi/can-create? :model/Card {:collection_id collection-id}))))
      (mt/with-test-user :rasta
        (is (false? (mi/can-write? (t2/hydrate card :can_write))))
        (is (false? (mi/can-create? :model/Card {:collection_id collection-id})))))))

(deftest card-in-a-data-apps-collection-holds-query-on-database-test
  (when config/ee-available?
    (mt/with-temp [:model/Collection {collection-id :id} {:namespace "data-apps"}
                   :model/Card       {card-id :id}       {:name "Empty" :dataset_query {}}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must hold a query on a database"
                            (card/update-cards! [{:id card-id :collection_id collection-id}]))))))

(deftest card-in-a-data-apps-collection-is-plain-question-test
  (testing "a card in a collection of the data apps namespace is a question in no dashboard or document, not archived,
            public or embedded, however it gets there"
    (when config/ee-available?
      (mt/with-temporary-setting-values [enable-public-sharing   true
                                         enable-embedding-static true]
        (mt/with-temp [:model/Collection {collection-id :id} {:namespace "data-apps"}
                       :model/Card       {card-id :id}       {:collection_id collection-id :dataset_query (venues-query)}
                       :model/Document   {document-id :id}   {:name "Notes"}]
          (doseq [[label changes] [["archived" {:archived true}]
                                   ["a model" {:type :model}]
                                   ["public" {:public_uuid (str (random-uuid)) :made_public_by_id (mt/user->id :crowberto)}]
                                   ["embedded" {:enable_embedding true}]
                                   ["with embedding parameters" {:embedding_params {}}]
                                   ["in a document" {:document_id document-id}]]]
            (testing label
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be a question, in no dashboard or document|can hold only questions"
                                    (card/update-cards! [(assoc changes :id card-id)])))
              (testing "moved in from elsewhere"
                (mt/with-temp [:model/Card {other-id :id} (merge {:dataset_query (venues-query)} changes)]
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be a question|can hold only questions"
                                        (card/update-cards! [{:id other-id :collection_id collection-id}])))
                  (is (nil? (t2/select-one-fn :collection_id :model/Card :id other-id)))))))
          (is (=? {:archived false :public_uuid nil :type :question :document_id nil}
                  (t2/select-one :model/Card :id card-id))))))))

(deftest card-in-a-data-apps-collection-has-no-parameters-test
  (when config/ee-available?
    (mt/with-temp [:model/Collection {collection-id :id} {:namespace "data-apps"}
                   :model/Card       {card-id :id}       {:collection_id collection-id :dataset_query (venues-query)}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't have parameters"
                            (card/update-cards! [{:id card-id :parameters [{:id   "venue"
                                                                            :slug "venue"
                                                                            :name "Venue"
                                                                            :type :string/=}]}])))
      (testing "an empty list is no parameters"
        (mt/with-temp [:model/Card {other-id :id} {:collection_id collection-id :dataset_query (venues-query) :parameters []}]
          (is (= [] (t2/select-one-fn :parameters :model/Card :id other-id))))))))

(deftest card-in-a-data-apps-collection-reads-table-in-single-stage-test
  (testing "a card in a collection of the data apps namespace reads a table in a single MBQL stage, without explicit
            joins or custom columns, whether it is saved or changed"
    (when config/ee-available?
      (let [mp         (mt/metadata-provider)
            venues     (venues-query)
            categories (lib.metadata/table mp (mt/id :categories))]
        (mt/with-temp [:model/Collection {collection-id :id} {:namespace "data-apps"}
                       :model/Card       {card-id :id}       {:collection_id collection-id :dataset_query venues}
                       :model/Card       {same-id :id}       {:collection_id collection-id :dataset_query venues}
                       :model/Card       {other-id :id}      {:dataset_query venues}]
          (doseq [[label query message]
                  [["SQL" (lib/native-query mp "SELECT * FROM venues") #"must be built with the query builder"]
                   ["two stages" (lib/append-stage (lib/aggregate venues (lib/count))) #"single stage"]
                   ["a card as the source, even one in the same collection"
                    (lib/query mp (lib.metadata/card mp same-id)) #"must read a table, not a card"]
                   ["another card as the source" (lib/query mp (lib.metadata/card mp other-id)) #"must read a table, not a card"]
                   ["an explicit join"
                    (lib/join venues (lib/join-clause categories [(lib/= (lib.metadata/field mp (mt/id :venues :category_id))
                                                                         (lib.metadata/field mp (mt/id :categories :id)))]))
                    #"can't join tables explicitly"]
                   ["a custom column"
                    (lib/expression venues "Double price" (lib/* (lib.metadata/field mp (mt/id :venues :price)) 2))
                    #"can't have custom columns"]]]
            (testing label
              (is (thrown-with-msg? clojure.lang.ExceptionInfo message
                                    (mt/with-model-cleanup [:model/Card]
                                      (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :display :table :name (mt/random-name) :visualization_settings {}} {:collection_id collection-id :dataset_query query})])))))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo message
                                    (card/update-cards! [{:id card-id :dataset_query query}])))
              (is (= (mt/id :venues) (t2/select-one-fn :table_id :model/Card :id card-id))))))))))

(deftest card-in-a-data-apps-collection-reads-any-table-test
  (testing "the hook reads only the card, so the tables, metrics, segments and measures its query names may be any"
    (when config/ee-available?
      (let [venues   (venues-query)
            category (some #(when (= (mt/id :categories :name) (:id %)) %) (lib/filterable-columns venues))]
        (mt/with-temp [:model/Collection {collection-id :id} {:namespace "data-apps"}
                       :model/Card       {card-id :id}       {:collection_id collection-id :dataset_query venues}
                       :model/Card       {metric-id :id}     {:type :metric :dataset_query (lib/aggregate venues (lib/count))}
                       :model/Segment    {segment-id :id}    {:name       "Bars"
                                                              :definition (lib/filter venues (lib/= category "Bar"))}
                       :model/Measure    {measure-id :id}    {:name       "Categories"
                                                              :definition (lib/aggregate venues (lib/distinct category))}]
          (let [mp (mt/metadata-provider)]
            (doseq [[label query] [["another table" (lib/query mp (lib.metadata/table mp (mt/id :users)))]
                                   ["an implicit join" (lib/breakout venues category)]
                                   ["a metric" (lib/aggregate venues (lib.metadata/metric mp metric-id))]
                                   ["a segment" (lib/filter venues (lib.metadata/segment mp segment-id))]
                                   ["a measure" (lib/aggregate venues (lib.metadata/measure mp measure-id))]]]
              (testing label
                (is (nil? (card/update-cards! [{:id card-id :dataset_query query}])))))))))))

(deftest ^:parallel breakouts->identifier->action-fn-test
  (are [b1 b2 expected-identifier->action] (=? expected-identifier->action
                                               (#'card/breakouts->identifier->action
                                                (map lib/normalize b1)
                                                (map lib/normalize b2)))
    [[:field {:temporal-unit :day} 10]]
    nil
    nil

    [[:expression {:temporal-unit :day} "x"]]
    nil
    nil

    [[:expression {:temporal-unit :day} "x"]]
    [[:expression {:temporal-unit :month} "x"]]
    {[:expression "x"] [:update [:expression {:temporal-unit :month} "x"]]}

    [[:expression {:temporal-unit :day} "x"]]
    [[:expression {:temporal-unit :day} "x"]]
    nil

    [[:field {:temporal-unit :day} 10]
     [:expression {:temporal-unit :day} "x"]]
    [[:expression {:temporal-unit :day} "x"]
     [:field {:temporal-unit :month} 10]]
    {[:field 10] [:update [:field {:temporal-unit :month} 10]]}

    [[:field {:temporal-unit :year} 10]
     [:field {:temporal-unit :day-of-week} 10]]
    [[:field {:temporal-unit :year} 10]]
    nil))

(deftest ^:parallel update-for-dashcard-fn-test
  (are [indetifier->action quasi-dashcards expected-quasi-dashcards]
       (= expected-quasi-dashcards
          (#'card/updates-for-dashcards indetifier->action quasi-dashcards))

    {[:field 10] [:update [:field {:temporal-unit :month, :lib/uuid "00000000-0000-0000-0000-000000000000"} 10]]}
    [{:parameter_mappings []}]
    nil

    {[:field 10] [:update [:field {:temporal-unit :month, :lib/uuid "00000000-0000-0000-0000-000000000000"} 10]]}
    [{:id 1 :parameter_mappings [{:target [:dimension [:field 10 nil]]}]}]
    [[1 {:parameter_mappings [{:target [:dimension [:field 10 {:temporal-unit :month}]]}]}]]

    {[:field 10] [:noop]}
    [{:id 1 :parameter_mappings [{:target [:dimension [:field 10 nil]]}]}]
    nil

    {[:field 10] [:update [:field {:temporal-unit :month, :lib/uuid "00000000-0000-0000-0000-000000000000"} 10]]}
    [{:id 1 :parameter_mappings [{:target [:dimension [:field 10 {:temporal-unit :year}]]}
                                 {:target [:dimension [:field 33 {:temporal-unit :month}]]}
                                 {:target [:dimension [:field 10 {:temporal-unit :day}]]}]}]
    [[1 {:parameter_mappings [{:target [:dimension [:field 10 {:temporal-unit :month}]]}
                              {:target [:dimension [:field 33 {:temporal-unit :month}]]}
                              {:target [:dimension [:field 10 {:temporal-unit :month}]]}]}]]))

(deftest we-cannot-insert-invalid-dashboard-internal-cards
  (mt/with-temp [:model/Collection {coll-id :id} {}
                 :model/Collection {other-coll-id :id} {}
                 :model/Dashboard {dash-id :id} {:collection_id coll-id}]
    (mt/with-model-cleanup [:model/Card]
      (testing "You can't insert a card with a collection_id different than its dashboard's collection_id"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid dashboard-internal card"
                              (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} (assoc {}
                                                                                                                                                                                                                                                                                                                :dashboard_id dash-id
                                                                                                                                                                                                                                                                                                                :collection_id other-coll-id))]))))
        (testing "including if it's `nil`"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid dashboard-internal card"
                                (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} (assoc {}
                                                                                                                                                                                                                                                                                                                  :dashboard_id dash-id
                                                                                                                                                                                                                                                                                                                  :collection_id nil))])))))
        (testing "But you can insert a card with the *same* collection_id"
          (is (=? {:dashboard_id dash-id, :collection_id coll-id}
                  (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} (assoc {}
                                                                                                                                                                                                                                                                                                    :dashboard_id dash-id
                                                                                                                                                                                                                                                                                                    :collection_id coll-id))])))))
        (testing "... or no collection_id"
          (is (=? {:dashboard_id dash-id, :collection_id coll-id}
                  (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} (assoc {}
                                                                                                                                                                                                                                                                                                    :dashboard_id dash-id))]))))))
      (testing "You can't insert a card with a type other than `:question` as a dashboard-internal card"
        (testing "invalid"
          (doseq [invalid-type (disj queries.schema/card-types :question)]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid dashboard-internal card"
                                  (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} (assoc {}
                                                                                                                                                                                                                                                                                                                    :dashboard_id dash-id
                                                                                                                                                                                                                                                                                                                    :type invalid-type))]))))))
        (testing "these are valid"
          (doseq [valid-type [:question]]
            (is (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} (assoc {}
                                                                                                                                                                                                                                                                                                  :dashboard_id dash-id
                                                                                                                                                                                                                                                                                                  :type valid-type))]))))))
      (testing "You can't insert a dashboard-internal card with a collection_position"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid dashboard-internal card"
                              (first (card/create-cards! [(merge {:creator_id (mt/user->id :rasta) :database_id (mt/id) :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues))) :display :table :name (mt/random-name) :visualization_settings {}} (assoc {}
                                                                                                                                                                                                                                                                                                                :dashboard_id dash-id
                                                                                                                                                                                                                                                                                                                :collection_position 5))]))))))))

(deftest no-updating-dashboard-internal-cards-with-invalid-data
  (mt/with-temp [:model/Collection {coll-id :id} {}
                 :model/Collection {other-coll-id :id} {}
                 :model/Dashboard {dash-id :id} {:collection_id coll-id}
                 :model/Card card {:dashboard_id  dash-id
                                   :collection_id coll-id
                                   :dataset_query (mt/mbql-query venues)}]
    (mt/with-test-user :rasta
      (testing "Can't update the collection_id"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot manually set `collection_id` on a Dashboard Question"
                              (card/place-updated-dashboard-question! card {:collection_id other-coll-id} false))))
      (testing "CAN 'update' the collection_id"
        (is (some? (card/place-updated-dashboard-question! card {:collection_id coll-id} false))))
      (testing "Can't update the collection_position"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot set `collection_position` on a Dashboard Question"
                              (card/place-updated-dashboard-question! card {:collection_position 5} false))))
      (testing "CAN 'update' the collection_position"
        (is (some? (card/place-updated-dashboard-question! card {:collection_position nil} false))))
      (testing "Can't update the type"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot set `type` on a Dashboard Question"
                              (card/place-updated-dashboard-question! card {:type :model} false))))
      (testing "CAN 'update' the type"
        (is (some? (card/place-updated-dashboard-question! card {:type :question} false)))))))

(deftest updating-dashboard-internal-card-used-on-other-dashboards-test
  ;; #82237
  (mt/with-temp [:model/Dashboard     {home-dash-id :id}  {}
                 :model/Dashboard     {other-dash-id :id} {}
                 :model/Dashboard     {third-dash-id :id} {}
                 :model/Card          card                {:dashboard_id home-dash-id}
                 :model/DashboardCard _                   {:card_id (:id card) :dashboard_id other-dash-id}]
    (mt/with-test-user :rasta
      (testing "re-sending the unchanged dashboard_id alongside an edit succeeds"
        (card/place-updated-dashboard-question! card {:name "edited" :dashboard_id home-dash-id} false)
        (card/update-cards! [{:id (:id card) :name "edited" :dashboard_id home-dash-id}])
        (is (= "edited" (t2/select-one-fn :name :model/Card :id (:id card)))))
      (testing "moving it into a different dashboard is still rejected"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Can't move question into dashboard"
                              (card/place-updated-dashboard-question! card {:dashboard_id third-dash-id} false)))))))

(deftest moving-collection-card-into-dashboard-while-on-other-dashboards-test
  ;; Model-level guard for the narrowed check above; the API layer covers the same moves in
  ;; `metabase.queries-rest.api.card-test`.
  (mt/with-temp [:model/Dashboard     {dash-id :id}       {}
                 :model/Dashboard     {other-dash-id :id} {}
                 :model/Card          card                {}
                 :model/DashboardCard _                   {:card_id (:id card) :dashboard_id other-dash-id}]
    (mt/with-test-user :rasta
      (testing "without delete-old-dashcards? the move is rejected"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Can't move question into dashboard"
                              (card/place-updated-dashboard-question! card {:dashboard_id dash-id} false))))
      (testing "with delete-old-dashcards? the other dashcards are removed and the move succeeds"
        (t2/with-transaction [_conn]
          (card/place-updated-dashboard-question! card {:dashboard_id dash-id} true)
          (card/update-cards! [{:id (:id card) :dashboard_id dash-id}]))
        (is (= dash-id (t2/select-one-fn :dashboard_id :model/Card :id (:id card))))
        (is (not (t2/exists? :model/DashboardCard :card_id (:id card) :dashboard_id other-dash-id)))))))

(deftest update-does-not-break
  ;; There's currently a footgun in Toucan2 - if 1) the result of `before-update` doesn't have an ID, 2) part of your
  ;; `update` would change a subset of selected rows, and 3) part of your `update` would change *every* selected row
  ;; (in this case, that's the `updated_at` we automatically set), then it emits an update without a `WHERE` clause.
  ;;
  ;;This can be removed after https://github.com/camsaul/toucan2/pull/196 is merged.
  (mt/with-temp [:model/Card {card-1-id :id} {:name "Flippy"}
                 :model/Card {card-2-id :id} {:name "Dog Man"}
                 :model/Card {card-3-id :id} {:name "Petey"}]
    (testing "only the two cards specified get updated"
      (card/update-cards! (mapv (fn [id] {:id id :name "Flippy"}) [card-1-id card-2-id]))
      (is (= "Petey" (t2/select-one-fn :name :model/Card :id card-3-id))))))

(deftest ^:parallel query-description-in-metric-cards-test
  (testing "Metric cards contain query_description key (#51303)"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp
        [:model/Card
         {id :id}
         {:name "My metric"
          :type :metric
          :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                             (lib/aggregate (lib/count)))}]
        (is (= "Orders, Count"
               (:query_description (t2/select-one :model/Card :id id))))))))

(deftest ^:parallel query-description-skipped-for-metadata-provider-fetches-test
  (testing "metadata-provider fetches of metric cards do not compute a query description (#74954)"
    ;; Pins `metadata-provider-fetch?`'s coupling to the `:metadata/*` model namespace: if those models stopped
    ;; being recognized, the after-select would compute the description during a provider fetch (re-entering the
    ;; metric recursion), and the skip assertions below would fail.
    (let [mp (mt/metadata-provider)]
      (mt/with-temp
        [:model/Card
         {id :id}
         {:name "My metric"
          :type :metric
          :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                             (lib/aggregate (lib/count)))}]
        (testing "provider fetches skip it"
          (is (not (contains? (t2/select-one :metadata/metric :id id) :query-description)))
          (is (not (contains? (t2/select-one :metadata/card :id id) :query-description))))
        (testing "a real :model/Card fetch still computes it"
          (is (= "Orders, Count"
                 (:query_description (t2/select-one :model/Card :id id)))))))))

(defn- do-with-metric-cycle
  "Build two metric cards whose `:metric` refs form a cycle A → B → A and call `f` with their ids."
  [f]
  (letfn [(metric-query [metric-id]
            {:database (mt/id)
             :type     :query
             :query    {:source-table (mt/id :orders)
                        :aggregation  [["metric" metric-id]]}})]
    (let [count-query (let [mp (mt/metadata-provider)]
                        (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                            (lib/aggregate (lib/count))))]
      ;; the cyclic cards must stay out of the shared search queue that concurrent tests drain
      (binding [search.ingestion/*disable-updates* true]
        (mt/with-temp
          [:model/Card {a-id :id} {:name "Metric A", :type :metric, :dataset_query count-query}
           :model/Card {b-id :id} {:name "Metric B", :type :metric, :dataset_query (metric-query a-id)}
           :model/Card {c-id :id} {:name "Metric C", :type :metric, :dataset_query (metric-query b-id)}]
          ;; close the cycle with a raw update -- the Card hooks reject cyclic saves, so this is how a cycle saved
          ;; before they did reaches the DB
          (t2/update! (t2/table-name :model/Card) :id a-id {:dataset_query (t2/select-one-fn :dataset_query (t2/table-name :model/Card) :id c-id)})
          (f a-id b-id))))))

(deftest query-description-metric-reference-cycle-test
  (testing "selecting a metric card whose :metric references form a cycle completes with a :query_description (#74954)"
    (do-with-metric-cycle
     (fn [a-id b-id]
       (is (= "Orders, Metric B"
              (:query_description (t2/select-one :model/Card :id a-id))))
       (is (= "Orders, Metric A"
              (:query_description (t2/select-one :model/Card :id b-id))))))))

(deftest before-update-dashboard-question-updates-test
  (testing "apply-dashboard-question-updates is called"
    (mt/with-temp [:model/Collection {coll-id :id} {}
                   :model/Dashboard {dash-id :id} {:collection_id coll-id}
                   :model/Card {card-id :id} {}]
      (card/update-cards! [{:id card-id :dashboard_id dash-id}])
      (is (= coll-id
             (t2/select-one-fn :collection_id :model/Card :id card-id))))))

(deftest before-update-query-normalization-test
  (testing "maybe-normalize-query is called"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      ;; Update with a query that needs normalization
      (let [unnormalized-query {:database (mt/id)
                                :type     :query
                                :query    {:source-table (mt/id :venues)
                                           :filter       [:= [:field-id (mt/id :venues :name)] "Test"]}}]
        (t2/update! :model/Card :id card-id {:dataset_query unnormalized-query})
        ;; Verify the query was normalized (field-id -> field)
        (let [updated-query (t2/select-one-fn :dataset_query :model/Card :id card-id)]
          (is (=? [:= {} [:field {} (mt/id :venues :name)] "Test"]
                  (get-in updated-query [:stages 0 :filters 0]))))))))

(deftest before-update-query-fields-population-test
  (testing "populate-query-fields is called"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [new-query (mt/mbql-query venues)]
        (t2/update! :model/Card :id card-id {:dataset_query new-query})
        (let [updated-card (t2/select-one :model/Card :id card-id)]
          (is (= (mt/id) (:database_id updated-card)))
          (is (= (mt/id :venues) (:table_id updated-card)))
          (is (= :query (:query_type updated-card))))))))

(deftest source-card-id-cleared-on-conversion-to-native-test
  (testing "source_card_id should be set to nil when a model-based question is converted to native SQL (#68080)"
    (mt/with-temp [:model/Card {model-id :id} {:name          "Test Model"
                                               :type          :model
                                               :dataset_query (mt/mbql-query venues)}
                   :model/Card {question-id :id} {:name          "Test Question"
                                                  :dataset_query {:database (mt/id)
                                                                  :type     :query
                                                                  :query    {:source-table (str "card__" model-id)}}}]
      (testing "source_card_id is cleared when converting to native SQL"
        (t2/update! :model/Card :id question-id
                    {:dataset_query {:database (mt/id)
                                     :type     :native
                                     :native   {:query "SELECT * FROM venues"}}})
        (is (nil? (:source_card_id (t2/select-one :model/Card :id question-id)))))))
  (testing "deleting a model should not cascade delete questions that were converted to native SQL"
    (mt/with-temp [:model/Card {model-id :id} {:name          "Test Model"
                                               :type          :model
                                               :dataset_query (mt/mbql-query venues)}
                   :model/Card {question-id :id} {:name          "Test Question"
                                                  :dataset_query {:database (mt/id)
                                                                  :type     :query
                                                                  :query    {:source-table (str "card__" model-id)}}}]
      (t2/update! :model/Card :id question-id
                  {:dataset_query {:database (mt/id)
                                   :type     :native
                                   :native   {:query "SELECT * FROM venues"}}})
      (t2/delete! :model/Card :id model-id)
      (testing "model should be deleted"
        (is (not (t2/exists? :model/Card :id model-id))))
      (testing "converted question should survive"
        (is (t2/exists? :model/Card :id question-id))))))

(deftest table-id-cleared-on-conversion-to-native-test
  (testing "table_id should be set to nil when a question is converted to native SQL"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (is (= (mt/id :venues) (t2/select-one-fn :table_id :model/Card :id card-id)))
      (t2/update! :model/Card :id card-id
                  {:dataset_query (mt/native-query {:query "SELECT * FROM venues"})})
      (is (nil? (t2/select-one-fn :table_id :model/Card :id card-id)))))
  (testing "table_id should be set to nil when the source becomes a native model with no table"
    (mt/with-temp [:model/Card {model-id :id} {:type          :model
                                               :dataset_query (mt/native-query {:query "SELECT 1"})}
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      (card/update-cards! [{:id card-id :dataset_query (lib/query (mt/metadata-provider) (lib.metadata/card (mt/metadata-provider) model-id))}])
      (let [card (t2/select-one :model/Card :id card-id)]
        (is (= model-id (:source_card_id card)))
        (is (nil? (:table_id card))))))
  (testing "table_id should be preserved on updates that don't touch the query, even when it can no longer be derived"
    (mt/with-temp [:model/Card {model-id :id} {:type          :model
                                               :dataset_query (mt/mbql-query venues)}
                   :model/Card {card-id :id} {:dataset_query {:database (mt/id)
                                                              :type     :query
                                                              :query    {:source-table (str "card__" model-id)}}
                                              :table_id      (mt/id :venues)}]
      (is (= (mt/id :venues) (t2/select-one-fn :table_id :model/Card :id card-id)))
      ;; hard-delete the source card so the table can no longer be derived from the query
      (t2/delete! :model/Card :id model-id)
      (t2/update! :model/Card :id card-id {:name "Renamed, query untouched"})
      (is (= (mt/id :venues) (t2/select-one-fn :table_id :model/Card :id card-id))))))

(deftest native-query-has-no-source-card-test
  (testing "a native query derives no source Card, whatever the row gives"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query  (mt/native-query {:query "SELECT 1"})
                                              :source_card_id 999}]
      (is (=? {:source_card_id nil, :query_type :native}
              (t2/select-one :model/Card :id card-id))))))

(deftest update-cards-embedding-timestamp-test
  (testing "enabling embedding sets initially_published_at"
    (mt/with-temp [:model/Card {card-id :id} {:enable_embedding false}]
      (card/update-cards! [{:id card-id :enable_embedding true}])
      (let [updated-card (t2/select-one :model/Card :id card-id)]
        (is (some? (:initially_published_at updated-card)))))))

(deftest before-update-flag-removal-test
  (testing "verified-result-metadata? flag is removed from final changes"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)}]
      ;; This should not cause an error even though verified-result-metadata? is not a valid column
      (t2/update! :model/Card :id card-id {:name "Updated"
                                           :verified-result-metadata? true})
      (is (= "Updated" (t2/select-one-fn :name :model/Card :id card-id))))))

(defn- malformed-native-dataset-query
  "See [[metabase.queries-rest.api.card-test/malformed-native-dataset-query]]."
  []
  {:type     :native
   :database (mt/id)
   :native   {:query         "SELECT COUNT(*) FROM ORDERS WHERE {{df}}"
              :template-tags {"df" {:id           (str (random-uuid))
                                    :name         "df"
                                    :display-name "DF"
                                    :type         :dimension
                                    :widget-type  :date/range
                                    :field-id     "created_at"}}}})

(deftest create-cards-with-malformed-dataset-query-throws-test
  (testing "queries.card/create-cards! with structurally malformed :dataset_query throws a normalization error, not a SQL constraint error (#74615)"
    (mt/with-model-cleanup [:model/Card]
      (is (thrown-with-msg?
           Throwable
           #"(?i)normaliz|MBQL|legacy query"
           (first (card/create-cards! [(assoc {:name                   "Bad card"
                                               :display                :table
                                               :visualization_settings {}
                                               :dataset_query          (malformed-native-dataset-query)} :creator_id (mt/user->id :rasta))])))))))

(deftest native-query-search-indexing-test
  (testing "native queries should have only query text indexed for search, not the full JSON structure (#64121)"
    (mt/with-temp [:model/Card {card-id :id} {:name          "Test Native Card"
                                              :dataset_query (dummy-dataset-query (mt/id))
                                              :database_id   (mt/id)}]
      (let [search-docs (->> (#'search.ingestion/spec-index-reducible "card" [:= :this.id card-id])
                             (#'search.ingestion/query->documents)
                             (into []))]
        (is (= 1 (count search-docs)))
        (let [doc (first search-docs)]
          (testing "native-query field contains only the SQL text"
            (is (= (-> (dummy-dataset-query (mt/id)) :native :query)
                   (:native_query doc))))))))
  (testing "non-native queries should have nil native-query field"
    (mt/with-temp [:model/Card {card-id :id} {:name "Test MBQL Card"
                                              :dataset_query (mt/mbql-query venues)}]
      (let [search-docs (->> (#'search.ingestion/spec-index-reducible "card" [:= :this.id card-id])
                             (#'search.ingestion/query->documents)
                             (into []))]
        (is (= 1 (count search-docs)))
        (let [doc (first search-docs)]
          (testing "native-query field is nil for non-native queries"
            (is (nil? (:native_query doc)))))))))

(deftest normalize-card-on-update-test
  (mt/with-temp [:model/Card card {:name "some card", :type "model"}]
    (let [card' (assoc card :type "question")]
      (t2/save! card')
      (is (= :question
             (t2/select-one-fn :type :model/Card :id (:id card)))))))

(deftest create-card-remaps-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Dimension _ {:field_id                (mt/id :orders :user_id)
                                       :name                    "User ID"
                                       :human_readable_field_id (mt/id :people :name)
                                       :type                    :external}
                   :model/Dimension _ {:field_id                (mt/id :orders :product_id)
                                       :name                    "Product ID"
                                       :human_readable_field_id (mt/id :products :title)
                                       :type                    :external}]
      (let [mp (mt/metadata-provider)
            query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
            card (first (card/create-cards! [(assoc {:database_id (mt/id),
                                                     :display :table,
                                                     :visualization_settings {},
                                                     :type :model
                                                     :name "orders model"
                                                     :dataset_query query} :creator_id api/*current-user-id*)]))]
        (try
          (testing "a created card stores the remapped columns of a run"
            (is (= 2 (count (filter :remapped_from (:result_metadata card))))))
          (finally
            (t2/delete! :model/Card :id (:id card))))))))

(deftest create-native-model-external-remap-query-test
  (testing "External remapping (FK) should work when querying through a native SQL model (#35842)"
    (mt/with-temp [:model/Dimension _ {:field_id                (mt/id :orders :user_id)
                                       :name                    "User ID"
                                       :human_readable_field_id (mt/id :people :name)
                                       :type                    :external}]
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-model-cleanup [:model/Card]
          (let [metadata    (qp.preprocess/query->expected-cols (mt/mbql-query orders))
                card        (first (card/create-cards! [(assoc {:database_id            (mt/id)
                                                                :display                :table
                                                                :visualization_settings {}
                                                                :type                   :model
                                                                :name                   "Native Orders Model for external remap test"
                                                                :dataset_query          (lib/native-query (mt/metadata-provider) "SELECT * FROM ORDERS")
                                                                :result_metadata        metadata} :creator_id api/*current-user-id*)]))
                mp          (mt/metadata-provider)
                model-query (-> (lib/query mp (lib.metadata/card mp (:id card)))
                                (lib/aggregate (lib/count))
                                (notebook-helpers/add-breakout "User ID")
                                (lib/limit 5))
                result      (mt/user-http-request :crowberto :post 202 "dataset" model-query)
                cols        (get-in result [:data :cols])
                remap-col   (first (filter :remapped_from cols))
                user-col    (first (filter #(= (:name %) (:remapped_from remap-col)) cols))]
            (testing "remap column exists with :remapped_from pointing to original column"
              (is (some? remap-col))
              (is (= (:name user-col) (:remapped_from remap-col))))
            (testing "original column has :remapped_to pointing to remap column"
              (is (= (:name remap-col) (:remapped_to user-col))))
            (testing "result rows contain remapped user names"
              (let [col-names (mapv :name cols)
                    remap-idx (.indexOf ^java.util.List col-names (:name remap-col))]
                (is (every? string? (map #(nth % remap-idx) (get-in result [:data :rows]))))))))))))

(deftest create-model-internal-remap-query-test
  (testing "Internal remapping (custom values) should work when querying through a model (#57978)"
    (mt/with-column-remappings [orders.quantity {0 "Zero" 1 "A" 2 "B" 3 "C" 4 "D"}]
      (mt/with-current-user (mt/user->id :crowberto)
        (mt/with-model-cleanup [:model/Card]
          (let [mp    (mt/metadata-provider)
                query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                card  (first (card/create-cards! [(assoc {:database_id            (mt/id)
                                                          :display                :table
                                                          :visualization_settings {}
                                                          :type                   :model
                                                          :name                   "Orders Model for remap test"
                                                          :dataset_query          query} :creator_id api/*current-user-id*)]))]
            (testing "model result_metadata includes the remap column of a run, marked as remapped"
              (is (=? [{:remapped_from "QUANTITY"}]
                      (filter #(re-find #"(?i)remap" (:name %)) (:result_metadata card)))))
            (let [mp          (mt/metadata-provider)
                  model-query (-> (lib/query mp (lib.metadata/card mp (:id card)))
                                  (lib/aggregate (lib/count))
                                  (notebook-helpers/add-breakout "Quantity")
                                  (lib/limit 5))
                  result      (mt/user-http-request :crowberto :post 202 "dataset" model-query)
                  cols        (get-in result [:data :cols])
                  rows        (get-in result [:data :rows])
                  qty-col     (first (filter #(= (:display_name %) "Quantity") cols))
                  remap-col   (first (filter :remapped_from cols))]
              (testing "original column has :remapped_to pointing to remap column"
                (is (some? (:remapped_to qty-col)))
                (is (= (:name remap-col) (:remapped_to qty-col))))
              (testing "remap column has :remapped_from pointing to original column"
                (is (some? (:remapped_from remap-col)))
                (is (= (:name qty-col) (:remapped_from remap-col))))
              (testing "remapped values appear correctly"
                (is (= ["Zero" "A" "B" "C" "D"]
                       (map last rows)))))))))))

(defn- dependent-card [db-id source-card]
  {:database_id   db-id
   :dataset_query {:lib/type :mbql/query
                   :database db-id
                   :stages   [{:lib/type    :mbql.stage/mbql
                               :source-card (:id source-card)}]}})

(deftest cascade-database-change-to-transitive-dependents-test
  (testing "Recursive cascade through chains of dependent cards (#74561)"
    (mt/with-temp [:model/Database {db1-id :id} {:name "db1" :engine :h2}
                   :model/Database {db2-id :id} {:name "db2" :engine :h2}
                   :model/Card     model        {:type          :model
                                                 :database_id   db1-id
                                                 :dataset_query {:lib/type :mbql/query
                                                                 :database db1-id
                                                                 :stages   [{:lib/type :mbql.stage/native
                                                                             :native   "SELECT 1"}]}}
                   :model/Card     question1    (dependent-card db1-id model)
                   :model/Card     question2    (dependent-card db1-id model)
                   :model/Card     question3    (dependent-card db1-id question1)
                   :model/Card     question4    (dependent-card db1-id question2)
                   :model/Card     question5    (dependent-card db1-id question4)]
      ;; H2 returns these rows source-first. Reverse them to cover a valid result order from PostgreSQL.
      (mt/with-dynamic-fn-redefs [queries.db/cards-queries-info
                                  (comp reverse (mt/original-fn #'queries.db/cards-queries-info))]
        (mt/with-test-user :crowberto
          (card/update-cards! [{:id (:id model) :dataset_query {:lib/type :mbql/query
                                                                :database db2-id
                                                                :stages   [{:lib/type :mbql.stage/native
                                                                            :native   "SELECT 1"}]}}])))
      (doseq [question [question1 question2 question3 question4 question5]]
        (is (=? {:database_id   db2-id
                 :dataset_query {:database db2-id}}
                (t2/select-one :model/Card :id (:id question))))))))

(deftest stale-candidates-test
  (testing "the Card staleness spec selects stale cards and applies the model's own exclusions"
    (mt/with-temp [:model/Collection {col-id :id} {}
                   :model/Card {stale-id :id}    (stale-test/stale-card {:name "stale" :collection_id col-id})
                   :model/Card {fresh-id :id}    {:name "fresh" :collection_id col-id
                                                  :last_used_at (stale-test/datetime-months-ago 1)}
                   :model/Card {archived-id :id} (stale-test/stale-card {:name "archived" :collection_id col-id
                                                                         :archived true})]
      (let [stale-ids (fn [] (set (map :id (t2/query ((staleness/candidates-fn :model/Card)
                                                      {:collection-ids #{col-id}
                                                       :cutoff-date    (stale-test/date-months-ago 6)})))))]
        (testing "a stale, unarchived card is returned; recent and archived cards are not"
          (let [ids (stale-ids)]
            (is (contains? ids stale-id))
            (is (not (contains? ids fresh-id)))
            (is (not (contains? ids archived-id)))))
        (testing "a publicly shared card is excluded only when public sharing is enabled"
          (mt/with-temp [:model/Card {public-id :id} (stale-test/stale-card
                                                      {:name "public" :collection_id col-id
                                                       :public_uuid (str (random-uuid))})]
            (tu/with-temporary-setting-values [enable-public-sharing false]
              (is (contains? (stale-ids) public-id)))
            (tu/with-temporary-setting-values [enable-public-sharing true]
              (is (not (contains? (stale-ids) public-id))))))))))
(deftest editing-clears-metabot-origin-test
  (testing "editing a card's content severs its link back to the Metabot chart it came from"
    (doseq [[change-desc changes] {"query"        {:dataset_query (mt/mbql-query checkins)}
                                   "display"      {:display :line}
                                   "viz settings" {:visualization_settings {"graph.goal_value" 10}}}]
      (testing (str "changing the " change-desc " clears the link")
        (mt/with-temp [:model/MetabotConversation {convo-id :id} {:user_id (mt/user->id :rasta)}
                       :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)
                                                  :metabot_conversation_id convo-id
                                                  :metabot_chart_id "chart-1"}]
          (t2/update! :model/Card :id card-id changes)
          (is (= {:metabot_conversation_id nil :metabot_chart_id nil}
                 (t2/select-one [:model/Card :metabot_conversation_id :metabot_chart_id]
                                :id card-id)))))))
  (testing "renaming or moving a card keeps the link"
    (mt/with-temp [:model/MetabotConversation {convo-id :id} {:user_id (mt/user->id :rasta)}
                   :model/Collection {coll-id :id} {}
                   :model/Card {card-id :id} {:dataset_query (mt/mbql-query venues)
                                              :metabot_conversation_id convo-id
                                              :metabot_chart_id "chart-1"}]
      (t2/update! :model/Card :id card-id {:name "Renamed" :collection_id coll-id})
      (is (= {:metabot_conversation_id convo-id :metabot_chart_id "chart-1"}
             (t2/select-one [:model/Card :metabot_conversation_id :metabot_chart_id]
                            :id card-id))))))

(deftest exploration-summary-cards-are-never-writable-test
  (testing "a Summary card is writable by nobody, superusers included"
    (mt/with-model-cleanup [:model/Collection]
      (let [{coll-id :id} (first (collection/create-collections! [{:name (mt/random-name) :location "/"}]))]
        (mt/with-temp [:model/Exploration {expl-id :id} {:name "Explo" :creator_id (mt/user->id :rasta)}
                       :model/Document {summary-id :id} {:name           "Summary"
                                                         :creator_id     (mt/user->id :rasta)
                                                         :collection_id  coll-id
                                                         :exploration_id expl-id}
                       :model/Document {plain-doc :id} {:name "Plain doc" :creator_id (mt/user->id :rasta)
                                                        :collection_id coll-id}
                       :model/Card {doc-card :id} {:collection_id coll-id :document_id plain-doc
                                                   :creator_id (mt/user->id :rasta)}
                       :model/Card {summary-card :id} {:collection_id coll-id :document_id summary-id
                                                       :creator_id (mt/user->id :rasta)}]
          (doseq [user-kw [:rasta :crowberto]]
            (testing user-kw
              (testing "control: a card in an ordinary document in the same collection is writable"
                (is (true? (mt/with-current-user (mt/user->id user-kw)
                             (mi/can-write? (t2/hydrate (t2/select-one :model/Card :id doc-card) :can_write))))))
              (testing "through mi/can-write?"
                (is (false? (mt/with-current-user (mt/user->id user-kw)
                              (mi/can-write? (t2/hydrate (t2/select-one :model/Card :id summary-card) :can_write))))))
              (testing "through PUT /api/card/:id"
                (mt/user-http-request user-kw :put 403 (str "card/" summary-card) {:name "Renamed"})
                (is (not= "Renamed" (t2/select-one-fn :name :model/Card :id summary-card)))))))))))

(deftest query-edit-of-old-metric-stores-no-dimensions-test
  (testing "a query edit to a metric from before v64 that stores no dimensions stores none, and its default dimensions
            come from the new query: the columns of its own table"
    (doseq [[writer update!] {"t2/update!"    (fn [card-id changes] (t2/update! :model/Card :id card-id changes))
                              "update-cards!" (fn [card-id changes]
                                                (card/update-cards! [(assoc changes :id card-id)]))}]
      (testing writer
        (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                  :database_id   (mt/id)
                                                  :table_id      (mt/id :venues)
                                                  :dataset_query (metrics.tu/count-metric-query :venues)}]
          (metrics.tu/make-old-metric! card-id)
          (update! card-id {:dataset_query (metrics.tu/count-metric-query :orders)})
          (is (=? {:dimensions_for_downgrade         nil
                   :dimension_mappings_for_downgrade nil}
                  (metrics.tu/stored-dimension-list card-id)))
          (is (= #{(mt/id :orders)}
                 (into #{}
                       (map :table-id)
                       (:dimension_mappings
                        (first (metrics/with-dimensions [(t2/select-one :model/Card :id card-id)])))))))))
    (testing "a query edit leaves the renamed card_schema of an old metric as it is, for a downgrade"
      (mt/with-temp [:model/Card {card-id :id} {:type          :metric
                                                :database_id   (mt/id)
                                                :table_id      (mt/id :venues)
                                                :dataset_query (metrics.tu/count-metric-query :venues)}]
        (metrics.tu/make-old-metric! card-id)
        (card/update-cards! [{:id card-id :dataset_query (metrics.tu/count-metric-query :orders)}])
        (is (= 23 (t2/select-one-fn :card_schema_for_downgrade (t2/table-name :model/Card) :id card-id)))))))

(defn- update-checked!
  "Updates Card `card-id` with `changes` after the update permission check of the current user, which throws when it
  refuses."
  [card-id changes]
  (api/update-check (t2/select-one :model/Card :id card-id) changes)
  (t2/update! :model/Card :id card-id changes))

(defn- set-raw-visualization-settings!
  "Stores `settings` as the visualization settings of Card `card-id` without the Card hooks, as a Card saved before the
  timeline settings were validated holds them."
  [card-id settings]
  (t2/update! (t2/table-name :model/Card) :id card-id {:visualization_settings (json/encode settings)}))

(deftest new-card-timeline-selection-permissions-test
  (mt/with-temp [:model/Collection collection {}
                 :model/Timeline timeline {:collection_id (:id collection)}]
    (let [card {:visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) collection)
      (mt/with-test-user :rasta
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions"
                              (api/create-check :model/Card card))))
      (perms/grant-collection-read-permissions! (perms-group/all-users) collection)
      (mt/with-test-user :rasta
        (is (true? (api/create-check :model/Card card)))))))

(deftest with-copy-source-card-timeline-selection-permissions-test
  (mt/with-temp [:model/Collection collection {}
                 :model/Timeline timeline-a {:collection_id (:id collection)}
                 :model/Timeline timeline-b {:collection_id (:id collection)}]
    (perms/revoke-collection-permissions! (perms-group/all-users) collection)
    (testing "a copy inheriting the exact source selection does not need a fresh read check"
      (mt/with-temp [:model/Card source {:visualization_settings {:timeline.selected_timeline_ids [(:id timeline-a)]}}]
        (mt/with-test-user :rasta
          (card/with-copy-source-card source
            (is (true? (api/create-check :model/Card {:visualization_settings
                                                      {:timeline.selected_timeline_ids [(:id timeline-a)]}})))))))
    (testing "a copy whose selection differs from the source is still permission-checked"
      (mt/with-temp [:model/Card source {:visualization_settings {:timeline.selected_timeline_ids [(:id timeline-a)]}}]
        (mt/with-test-user :rasta
          (card/with-copy-source-card source
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo #"You don't have permissions"
                 (api/create-check :model/Card {:visualization_settings
                                                {:timeline.selected_timeline_ids [(:id timeline-a) (:id timeline-b)]}})))))))))

(deftest card-timeline-visibility-update-permissions-test
  (mt/with-temp [:model/Collection collection {}
                 :model/Timeline timeline {:collection_id (:id collection)}
                 :model/TimelineEvent excluded {:timeline_id (:id timeline)}]
    (perms/revoke-collection-permissions! (perms-group/all-users) collection)
    (doseq [[description before after]
            [["revealing an excluded event"
              {:timeline.selected_timeline_ids [(:id timeline)]
               :timeline.excluded_timeline_event_ids [(:id excluded)]}
              {:timeline.selected_timeline_ids [(:id timeline)]
               :timeline.excluded_timeline_event_ids []}]
             ["re-enabling an inaccessible timeline"
              {:timeline.selected_timeline_ids [(:id timeline)] :timeline_events.enabled false}
              {:timeline.selected_timeline_ids [(:id timeline)] :timeline_events.enabled true}]]]
      (testing description
        (mt/with-temp [:model/Card card {:display :line :visualization_settings before}]
          (mt/with-test-user :rasta
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions"
                                  (update-checked! (:id card) {:visualization_settings after}))))
          (is (= before (t2/select-one-fn :visualization_settings :model/Card :id (:id card)))))))))

(deftest card-timeline-visibility-on-a-display-without-events-test
  (testing "a display that cannot draw events shows nothing, so its visibility settings need no timeline access"
    (mt/with-temp [:model/Collection collection {}
                   :model/Timeline timeline {:collection_id (:id collection)}
                   :model/Card card {:display                :table
                                     :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]
                                                              :timeline_events.enabled        false}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) collection)
      (mt/with-test-user :rasta
        (let [settings {:timeline.selected_timeline_ids [(:id timeline)] :timeline_events.enabled true}]
          (update-checked! (:id card) {:visualization_settings settings})
          (is (= settings (t2/select-one-fn :visualization_settings :model/Card :id (:id card)))))
        (testing "switching to a display that draws them is still checked"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions"
                                (update-checked! (:id card) {:display :line}))))))))

(deftest partially-readable-card-timeline-selection-test
  (testing "on a card that also selects a timeline the user cannot read"
    (mt/with-temp [:model/Collection restricted {}
                   :model/Timeline private-timeline {:collection_id (:id restricted)}
                   :model/TimelineEvent private-event {:timeline_id (:id private-timeline)}
                   :model/Timeline readable-timeline {}
                   :model/TimelineEvent readable-event {:timeline_id (:id readable-timeline)}
                   :model/Card card {:display :line
                                     :visualization_settings
                                     {:timeline.selected_timeline_ids       [(:id readable-timeline) (:id private-timeline)]
                                      :timeline.excluded_timeline_event_ids []}}]
      (perms/revoke-collection-permissions! (perms-group/all-users) restricted)
      (let [settings         (fn [& {:as overrides}]
                               (merge {:timeline.selected_timeline_ids       [(:id readable-timeline) (:id private-timeline)]
                                       :timeline.excluded_timeline_event_ids []}
                                      overrides))
            ;; no bound user, so this restores the starting point without a permission check
            restore!         #(t2/update! :model/Card :id (:id card) {:visualization_settings (settings)})
            update-settings! (fn [settings]
                               (mt/with-test-user :rasta
                                 (update-checked! (:id card) {:visualization_settings settings}))
                               (t2/select-one-fn :visualization_settings :model/Card :id (:id card)))]
        (testing "an event of the readable timeline can be hidden and shown again"
          (restore!)
          (let [hidden (settings :timeline.excluded_timeline_event_ids [(:id readable-event)])]
            (is (= hidden (update-settings! hidden)))
            (is (= (settings) (update-settings! (settings))))))
        (testing "an event of the unreadable timeline can be hidden but not shown again"
          (restore!)
          (let [hidden (settings :timeline.excluded_timeline_event_ids [(:id private-event)])]
            (is (= hidden (update-settings! hidden)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions"
                                  (update-settings! (settings))))
            (is (= hidden (t2/select-one-fn :visualization_settings :model/Card :id (:id card))))))
        (testing "the readable timeline can be deselected and selected again"
          (restore!)
          (let [deselected (settings :timeline.selected_timeline_ids [(:id private-timeline)])]
            (is (= deselected (update-settings! deselected)))
            (is (= (settings) (update-settings! (settings))))))
        (testing "another unreadable timeline cannot be selected"
          (restore!)
          (mt/with-temp [:model/Timeline other-private {:collection_id (:id restricted)}]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions"
                                  (update-settings!
                                   (settings :timeline.selected_timeline_ids
                                             [(:id readable-timeline) (:id private-timeline) (:id other-private)]))))))))))

(deftest unchanged-or-cleared-card-timeline-selection-test
  (mt/with-temp [:model/Collection collection {}
                 :model/Timeline timeline {:collection_id (:id collection)}
                 :model/Card card {:visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}]
    (perms/revoke-collection-permissions! (perms-group/all-users) collection)
    (mt/with-test-user :rasta
      (testing "unrelated visualization edits preserve inaccessible saved selections"
        (let [settings (assoc (:visualization_settings card) :graph.show_values true)]
          (update-checked! (:id card) {:visualization_settings settings})
          (is (= settings (t2/select-one-fn :visualization_settings :model/Card :id (:id card)))))
        (testing "an explicit empty selection can hide all events"
          (update-checked! (:id card) {:visualization_settings {:timeline.selected_timeline_ids []}})
          (is (= [] (get-in (t2/select-one :model/Card :id (:id card))
                            [:visualization_settings :timeline.selected_timeline_ids]))))))))

(deftest card-timeline-malformed-saved-selection-test
  (testing "a malformed selection saved before it was validated can still be repaired"
    (mt/with-temp [:model/Timeline timeline {}
                   :model/Card card {:display :line}]
      (doseq [repaired [[(:id timeline)] []]]
        (set-raw-visualization-settings! (:id card) {:timeline.selected_timeline_ids 7})
        (mt/with-test-user :rasta
          (update-checked! (:id card) {:visualization_settings {:timeline.selected_timeline_ids repaired}}))
        (is (= repaired
               (get-in (t2/select-one :model/Card :id (:id card))
                       [:visualization_settings :timeline.selected_timeline_ids])))))))

(deftest card-timeline-malformed-saved-exclusions-test
  (testing "a malformed excluded-event list saved before it was validated does not block later edits"
    (mt/with-temp [:model/Timeline timeline {}
                   :model/Card card {:display :line}]
      (set-raw-visualization-settings! (:id card) {:timeline.selected_timeline_ids       [(:id timeline)]
                                                   :timeline.excluded_timeline_event_ids 5})
      (mt/with-test-user :rasta
        (update-checked! (:id card)
                         {:visualization_settings {:timeline.selected_timeline_ids       [(:id timeline)]
                                                   :timeline.excluded_timeline_event_ids []}})
        (is (= [] (get-in (t2/select-one :model/Card :id (:id card))
                          [:visualization_settings :timeline.excluded_timeline_event_ids])))))))

(deftest card-timeline-selection-deleted-timeline-test
  (testing "a selection pointing at a deleted timeline still saves, so the card is not stuck"
    (mt/with-temp [:model/Timeline timeline {}
                   :model/Card card {:visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}]
      (t2/delete! :model/Timeline :id (:id timeline))
      (mt/with-test-user :rasta
        (update-checked! (:id card) {:display :line})
        (is (= :line (t2/select-one-fn :display :model/Card :id (:id card))))))))

(deftest card-timeline-selection-without-user-context-test
  (mt/with-temp [:model/Timeline timeline {}]
    (t2/delete! :model/Timeline :id (:id timeline))
    (mt/with-current-user nil
      (mt/with-temp [:model/Card card {:visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}}]
        (t2/update! :model/Card :id (:id card) {:visualization_settings {:timeline.selected_timeline_ids []}})
        (is (= [] (get-in (t2/select-one :model/Card :id (:id card))
                          [:visualization_settings :timeline.selected_timeline_ids])))))))

(deftest select-computes-no-dimensions-test
  (testing "selecting a metric that stores no dimensions computes none: a reader that wants them asks (#83937)"
    (mt/with-temp [:model/Card {old-metric :id} {:type          :metric
                                                 :database_id   (mt/id)
                                                 :table_id      (mt/id :venues)
                                                 :dataset_query (metrics.tu/count-metric-query :venues)}
                   :model/Card {new-metric :id} {:type          :metric
                                                 :database_id   (mt/id)
                                                 :table_id      (mt/id :venues)
                                                 :dataset_query (metrics.tu/count-metric-query :venues)}]
      ;; A metric from before v64: schema 23 and no stored dimensions.
      (metrics.tu/make-old-metric! old-metric)
      ;; Count the computations rather than throw from them: a reader that catches exceptions would hide a throw.
      (let [computations (atom 0)]
        (mt/with-dynamic-fn-redefs [lib-metric.dimension.jvm/compute-dimension-pairs
                                    (fn [& _] (swap! computations inc) [])]
          (doseq [card-id [old-metric new-metric]]
            (let [card (t2/select-one :model/Card :id card-id)]
              (is (nil? (:dimensions card)))
              (is (nil? (:dimension_mappings card)))))
          (is (zero? @computations)))
        (testing ":dataset_query is still normalized to current MBQL"
          (is (=? {:lib/type :mbql/query} (:dataset_query (t2/select-one :model/Card :id old-metric))))))
      (testing "the card_schema kept for a downgrade is untouched by any of this"
        (is (= 23 (t2/select-one-fn :card_schema_for_downgrade (t2/table-name :model/Card) :id old-metric)))))))

(deftest select-drops-stored-idents-test
  (testing "a read drops the abandoned `:ident` and `:model/inner_ident` that a stored result metadata column still
            holds, which the removed `card_schema` upgrade to 22 used to strip, and keeps the column"
    (mt/with-temp [:model/Card {card-id :id} {}]
      ;; Written by table name, as a row that an earlier release stored.
      (t2/query-one {:update (t2/table-name :model/Card)
                     :set    {:result_metadata (json/encode [{:name              "count"
                                                              :ident             "abandoned-ident"
                                                              :model/inner_ident "abandoned-inner-ident"
                                                              :base_type         "type/Integer"}])}
                     :where  [:= :id card-id]})
      (doseq [[read-description columns] {"every column"                         []
                                          "`:id` and `:result_metadata`"         [:id :result_metadata]
                                          "`:result_metadata` without the `:id`" [:result_metadata]}]
        (testing (str "a read of " read-description)
          (is (=? [{:name              "count"
                    :ident             (symbol "nil #_\"key is not present.\"")
                    :model/inner_ident (symbol "nil #_\"key is not present.\"")}]
                  (:result_metadata (t2/select-one (into [:model/Card] columns) :id card-id)))))))))

(deftest select-drops-stored-idents-from-lib-shaped-columns-test
  (testing "a read drops `:ident` and `:model/inner_ident` from a stored Lib-shaped (`:lib/type`) result metadata
            column too, and keeps the column"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (t2/query-one {:update (t2/table-name :model/Card)
                     :set    {:result_metadata (json/encode [{:lib/type          "metadata/column"
                                                              :name              "count"
                                                              :display-name      "count"
                                                              :base-type         "type/Integer"
                                                              :lib/source        "source/native"
                                                              :ident             "abandoned-ident"
                                                              :model/inner_ident "abandoned-inner-ident"}])}
                     :where  [:= :id card-id]})
      (doseq [[read-description columns] {"every column"                         []
                                          "`:id` and `:result_metadata`"         [:id :result_metadata]
                                          "`:result_metadata` without the `:id`" [:result_metadata]}]
        (testing (str "a read of " read-description)
          (is (=? [{:lib/type          :metadata/column
                    :name              "count"
                    :ident             (symbol "nil #_\"key is not present.\"")
                    :model/inner_ident (symbol "nil #_\"key is not present.\"")}]
                  (:result_metadata (t2/select-one (into [:model/Card] columns) :id card-id)))))))))

(deftest select-of-invalid-stored-card-throws-in-dev-test
  (testing "in dev and tests, a read of a stored Card that the Card schema rejects throws"
    (mt/with-temp [:model/Card {valid-id :id} {}
                   :model/Card {invalid-id :id} {}]
      (t2/query-one {:update (t2/table-name :model/Card) :set {:type "bogus-type"} :where [:= :id invalid-id]})
      (testing "a valid Card reads"
        (is (=? {:id valid-id :type :question}
                (t2/select-one :model/Card :id valid-id))))
      (testing "a Card with an unknown `type`"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?s)Invalid (input|output).*bogus-type"
                              (t2/select-one :model/Card :id invalid-id)))))))

(deftest select-repairs-stale-stored-legacy-result-metadata-test
  (testing "a read keeps stored legacy result metadata that normalization repairs: a retired `was_binned` key and Lib
            keys stored snake_cased"
    (mt/with-temp [:model/Card {card-id :id} {}]
      ;; Written by table name, as rows that earlier releases stored.
      (t2/query-one {:update (t2/table-name :model/Card)
                     :set    {:result_metadata
                              (json/encode [{:name           "total"
                                             :display_name   "Total"
                                             :base_type      "type/Float"
                                             :effective_type "type/Float"
                                             :database_type  "float8"
                                             :semantic_type  nil
                                             :field_ref      ["field" "total" {"base-type" "type/Float"
                                                                             "binning"   {"strategy"  "num-bins"
                                                                                          "num-bins"  8
                                                                                          "bin-width" 10
                                                                                          "min-value" 20
                                                                                          "max-value" 90}}]
                                             :was_binned     true}
                                            {:name                     "sum"
                                             :display_name             "Cumulative sum of Bug Count"
                                             :base_type                "type/Integer"
                                             :effective_type           "type/Integer"
                                             :source                   "aggregation"
                                             :field_ref                ["aggregation" 0]
                                             :lib/source               "source/aggregations"
                                             :lib/source_column_alias  "sum"
                                             :lib/desired_column_alias "sum"
                                             :lib/original_name        "sum"
                                             :lib/deduplicated_name    "sum"
                                             :lib/hack_original_name   "sum"}])}
                     :where  [:= :id card-id]})
      (is (=? [{:name         "total"
                :display_name "Total"
                :base_type    :type/Float
                :was_binned   (symbol "nil #_\"key is not present.\"")}
               {:name                     "sum"
                :display_name             "Cumulative sum of Bug Count"
                :lib/source               :source/aggregations
                :lib/source-column-alias  "sum"
                :lib/desired-column-alias "sum"
                :lib/source_column_alias  (symbol "nil #_\"key is not present.\"")
                :lib/hack-original-name   (symbol "nil #_\"key is not present.\"")}]
              (:result_metadata (t2/select-one :model/Card :id card-id)))))))

(deftest select-of-unrepairable-stored-result-metadata-test
  (testing "a read of stored result metadata that normalization cannot repair drops the metadata, in dev and tests as in
            production, rather than throwing"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (t2/query-one {:update (t2/table-name :model/Card)
                     :set    {:result_metadata (json/encode [{:name          "count"
                                                              :display_name  "Count"
                                                              :base_type     "type/Integer"
                                                              :not_a_key_yet true}])}
                     :where  [:= :id card-id]})
      (is (=? {:id card-id, :result_metadata nil}
              (t2/select-one :model/Card :id card-id))))))

;;; ------------------------------------------- Rules every writer holds --------------------------------------------

(defn- count-query
  "A query on VENUES that can be saved as a metric."
  []
  (mt/mbql-query venues {:aggregation [[:count]]}))

(deftest card-query-must-not-depend-on-itself-test
  (testing "a Card whose query reads itself, directly or through other Cards, cannot be saved"
    (mt/with-temp [:model/Card {a-id :id} {:dataset_query (mt/mbql-query venues)}
                   :model/Card {b-id :id} {:dataset_query (mt/mbql-query venues)}]
      (let [mp (mt/metadata-provider)]
        (testing "directly"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot save card with cycles"
                                (card/update-cards! [{:id a-id :dataset_query (lib/query mp (lib.metadata/card mp a-id))}]))))
        (testing "through another Card"
          (card/update-cards! [{:id b-id :dataset_query (lib/query mp (lib.metadata/card mp a-id))}])
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Cannot save card with cycles"
                                (card/update-cards! [{:id a-id :dataset_query (lib/query mp (lib.metadata/card mp b-id))}])))
          (is (= (mt/id :venues) (t2/select-one-fn :table_id :model/Card :id a-id))))
        (testing "a new Card reading another Card is no cycle"
          (mt/with-temp [:model/Card {c-id :id} {:dataset_query (lib/query mp (lib.metadata/card mp a-id))}]
            (is (some? c-id))))))))

(deftest model-display-is-table-test
  (testing "a model displays as a table, unless it displays as a list"
    (testing "on insert"
      (mt/with-temp [:model/Card {bar-id :id}  {:type :model :display :bar :dataset_query (mt/mbql-query venues)}
                     :model/Card {list-id :id} {:type :model :display :list :dataset_query (mt/mbql-query venues)}
                     :model/Card {question-id :id} {:type :question :display :bar :dataset_query (mt/mbql-query venues)}]
        (is (= :table (t2/select-one-fn :display :model/Card :id bar-id)))
        (is (= :list (t2/select-one-fn :display :model/Card :id list-id)))
        (is (= :bar (t2/select-one-fn :display :model/Card :id question-id)))
        (testing "when a question becomes a model"
          (t2/update! :model/Card :id question-id {:type :model})
          (is (= :table (t2/select-one-fn :display :model/Card :id question-id))))
        (testing "a model keeps a display it is given later"
          (t2/update! :model/Card :id question-id {:display :line})
          (is (= :line (t2/select-one-fn :display :model/Card :id question-id))))))))

(deftest library-placement-is-checked-when-type-changes-test
  (testing "a Card in a Library Metrics collection stays a metric, however its type is changed"
    (mt/with-temp [:model/Collection {collection-id :id} {:type "library-metrics"}
                   :model/Card       {card-id :id}       {:type          :metric
                                                          :collection_id collection-id
                                                          :dataset_query (count-query)}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Can only add metrics"
                            (card/update-cards! [{:id card-id :type :question}])))
      (is (= :metric (t2/select-one-fn :type :model/Card :id card-id))))))

(deftest alerts-are-deleted-when-card-change-breaks-them-test
  (testing "an alert is deleted by any writer when the display of its Card changes to one it does not fit"
    (notification.tu/with-card-notification
      [notification {:card {:display :line}}]
      (let [card-id (-> notification :payload :card_id)]
        (testing "a change it still fits keeps the alert"
          (card/update-cards! [{:id card-id :display :bar}])
          (is (t2/exists? :model/Notification :id (:id notification))))
        (testing "a change it does not fit deletes the alert"
          (card/update-cards! [{:id card-id :display :table}])
          (is (not (t2/exists? :model/Notification :id (:id notification)))))))))

(deftest alerts-are-deleted-when-card-is-archived-test
  (testing "an alert is deleted when its Card is archived"
    (notification.tu/with-card-notification
      [notification {:card {:display :line}}]
      (let [card-id (-> notification :payload :card_id)]
        (card/update-cards! [{:id card-id :archived true}])
        (is (not (t2/exists? :model/Notification :id (:id notification))))))))

(deftest can-update-embedding-and-public-link-need-admin-test
  (testing "making a Card embedded or public takes an admin, and making it private again takes the settings permission"
    (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query venues)}]
      (let [card (t2/select-one :model/Card :id (:id card))]
        (doseq [[description changes] [["embedding" {:enable_embedding true}]
                                       ["public link" {:public_uuid (str (random-uuid)) :made_public_by_id (mt/user->id :crowberto)}]]]
          (testing description
            (is (false? (mt/with-current-user (mt/user->id :rasta)
                          (boolean (mi/can-update? (t2/hydrate card :can_write) changes)))))
            (is (true? (mt/with-current-user (mt/user->id :crowberto)
                         (mi/can-update? (t2/hydrate card :can_write) changes))))))
        (testing "an unchanged embedding value needs nothing"
          (is (true? (mt/with-current-user (mt/user->id :rasta)
                       (mi/can-update? (t2/hydrate card :can_write) {:enable_embedding (:enable_embedding card)})))))
        (testing "an unchanged public link needs nothing"
          (is (true? (mt/with-current-user (mt/user->id :rasta)
                       (mi/can-update? (t2/hydrate card :can_write) {:public_uuid nil :made_public_by_id nil})))))
        (testing "removing a public link"
          (t2/update! :model/Card :id (:id card) {:public_uuid (str (random-uuid)) :made_public_by_id (mt/user->id :crowberto)})
          (let [card (t2/select-one :model/Card :id (:id card))]
            (is (false? (mt/with-current-user (mt/user->id :rasta)
                          (boolean (mi/can-update? (t2/hydrate card :can_write) {:public_uuid nil :made_public_by_id nil})))))
            (is (true? (mt/with-current-user (mt/user->id :crowberto)
                         (mi/can-update? (t2/hydrate card :can_write) {:public_uuid nil :made_public_by_id nil}))))))))))

(deftest alerts-survive-failed-card-update-test
  (testing "a Card update that fails after the Card hook deleted the alerts rolls the deletion back and tells nobody"
    (notification.tu/with-channel-fixtures [:channel/email]
      (notification.tu/with-card-notification
        [notification {:card     {:display :line}
                       :handlers [{:channel_type :channel/email
                                   :recipients  [{:type    :notification-recipient/user
                                                  :user_id (mt/user->id :rasta)}]}]}]
        (mt/with-temp [:model/Collection {collection-id :id} {}]
          (let [card-id (-> notification :payload :card_id)
                emails  (notification.tu/with-mock-inbox-email!
                          (mt/with-dynamic-fn-redefs [actions.models/update-actions-for-models!
                                                      (fn [& _] (throw (ex-info "after-update failed" {})))]
                            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"after-update failed"
                                                  (mt/with-test-user :crowberto
                                                    (card/update-cards! [{:id (:id (t2/select-one :model/Card :id card-id)) :display :table :collection_id collection-id}]))))))]
            (is (t2/exists? :model/Notification :id (:id notification)))
            (is (= :line (t2/select-one-fn :display :model/Card :id card-id)))
            (is (empty? emails))))))))

(deftest alerts-are-deleted-only-when-card-is-archived-directly-test
  (testing "the alerts of a Card that follows the archive of its Collection or Dashboard are left to that archive"
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Dashboard  {dashboard-id :id}  {:collection_id collection-id}]
      (notification.tu/with-card-notification
        [in-collection {:card {:collection_id collection-id}}]
        (notification.tu/with-card-notification
          [in-dashboard {:card {:collection_id collection-id :dashboard_id dashboard-id}}]
          (let [collection-card (-> in-collection :payload :card_id)
                dashboard-card  (-> in-dashboard :payload :card_id)]
            (collection/update-collections! [{:id collection-id :archived true}] nil)
            (is (every? #(false? (:archived_directly %))
                        (t2/select [:model/Card :archived_directly] :id [:in [collection-card dashboard-card]])))
            (is (t2/exists? :model/Notification :id (:id in-collection)))
            (is (t2/exists? :model/Notification :id (:id in-dashboard)))))))))

(defn- cards-with-metadata
  "`n` card rows in `collection-id` with the result metadata of their query given, so that no query metadata is inferred."
  [n collection-id & {:as extra}]
  (let [mp       (mt/metadata-provider)
        query    (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        metadata (qp.preprocess/query->expected-cols query)]
    (vec (for [i (range n)]
           (merge {:name                   (str "Statement count card " i)
                   :creator_id             (mt/user->id :rasta)
                   :display                :table
                   :collection_id          collection-id
                   :dataset_query          query
                   :result_metadata        metadata
                   :visualization_settings {}}
                  extra)))))

(defn- statement-count
  "The number of statements `f` runs."
  [f]
  (t2/with-call-count [call-count]
    (f)
    (call-count)))

(deftest create-cards-statement-count-test
  (testing "creating Cards takes as many statements for many Cards as for few"
    (mt/initialize-if-needed! :db)
    ;; Keep indexing the create events without a periodic refresh of the shared index metadata.
    (search.tu/with-temp-index-table-if-supported
      (mt/with-temp [:model/Collection {collection-id :id} {}
                     :model/Dashboard  {dashboard-id :id}  {:collection_id collection-id}
                     :model/Card       {source-id :id}     {}]
        (let [parameters [{:id                   "param"
                           :type                 :category
                           :name                 "Param"
                           :slug                 "param"
                           :values_source_type   :card
                           :values_source_config {:card_id source-id}}]
              create     (fn [n]
                           (let [rows  (cards-with-metadata n collection-id :parameters parameters)
                                 cards (volatile! nil)
                                 calls (statement-count #(vreset! cards (card/create-cards! rows)))]
                             (is (= n (count @cards)))
                             (is (= n (t2/count :model/ParameterCard :card_id source-id
                                                :parameterized_object_id [:in (map :id @cards)])))
                             calls))]
          (create 2)
          (is (= (create 2) (create 6)))
          (testing "in a Dashboard"
            (let [in-dashboard (fn [n]
                                 (statement-count
                                  #(card/create-cards! (mapv (fn [row] (dissoc row :collection_id))
                                                             (cards-with-metadata n nil :dashboard_id dashboard-id)))))]
              (in-dashboard 2)
              (is (= (in-dashboard 2) (in-dashboard 6))))))))))

(deftest update-cards-statement-count-test
  (testing "updating Cards takes as many statements for many Cards as for few"
    (mt/initialize-if-needed! :db)
    ;; Keep indexing the update events without a periodic refresh of the shared index metadata.
    (search.tu/with-temp-index-table-if-supported
      (mt/with-temp [:model/Collection {from-id :id}  {}
                     :model/Collection {to-id :id}    {}]
        (let [prepare (fn [n]
                        (mapv :id (card/create-cards! (cards-with-metadata n from-id))))]
          (testing "moving"
            (let [move (fn [n]
                         (let [ids (prepare n)]
                           (statement-count #(card/update-cards! (mapv (fn [id] {:id id :collection_id to-id}) ids)))))]
              (move 2)
              (is (= (move 2) (move 6)))))
          (testing "archiving"
            (let [archive (fn [n]
                            (let [ids (prepare n)]
                              (statement-count #(card/update-cards! (mapv (fn [id] {:id id :archived true}) ids)))))]
              (archive 2)
              (archive 2)
              (is (= (archive 2) (archive 6))))))))))

(deftest update-cards-same-query-for-several-cards-test
  (testing "rows that give the same query to several Cards each apply to their own Card"
    (mt/with-temp [:model/Card {a :id} {}
                   :model/Card {b :id} {}]
      (card/update-cards! (mapv (fn [id] {:id id :dataset_query (table-query :users)}) [a b]))
      (is (= [(mt/id :users) (mt/id :users)]
             (mapv :table_id (t2/select :model/Card :id [:in [a b]] {:order-by [:id]})))))))

(deftest update-cards-for-import-test
  (testing "each row is applied to its own Card"
    (mt/with-temp [:model/Card {a :id} {:name "A"}
                   :model/Card {b :id} {:name "B"}]
      (let [rows [{:id a :name "A2"} {:id b :name "B2" :description "d"}]]
        (card/update-cards! rows {:writer :import})
        (is (= ["A2" "B2"] (t2/select-fn-vec :name :model/Card :id [:in [a b]] {:order-by [:id]})))
        (is (= "d" (t2/select-one-fn :description :model/Card :id b)))))))

(deftest update-cards-import-statement-count-test
  (testing "importing rows that all give another value costs only the update of each row beyond a fixed number of
            statements: the Cards, what their changes need and the rows that depend on them are read once for all of
            them, and each distinct set of columns is one update of two statements (its select and its write)"
    (mt/with-temp [:model/Collection {coll-id :id} {}]
      (mt/with-model-cleanup [:model/Card]
        (let [import! (fn [n]
                        (let [ids  (mapv :id (card/create-cards! (cards-with-metadata n coll-id)))
                              rows (mapv (fn [id] {:id id :description (str "imported " id)}) ids)]
                          (events.tu/statement-count! #(card/update-cards! rows {:writer :import}))))]
          (import! 1)
          (let [few  (import! 2)
                many (import! 6)]
            (is (<= (- many few) (* 2 (- 6 2))))))))))

(deftest card-writes-across-partitions-test
  (testing "a create, update and delete that cross the partition size write every Card and publish one event each"
    (mt/with-temp [:model/Collection {coll-id :id} {}]
      (mt/with-model-cleanup [:model/Card]
        (mt/with-partition-size 2
          (let [ids    (atom [])
                topics (events.tu/published-topics!
                        (fn []
                          (reset! ids (mapv :id (card/create-cards! (cards-with-metadata 5 coll-id))))
                          (card/update-cards! (mapv (fn [id] {:id id :description "partitioned"}) @ids) {:writer :import})
                          (card/delete-cards! @ids)))]
            (is (= [:event/card-create :event/card-update :event/card-delete]
                   (filterv #{:event/card-create :event/card-update :event/card-delete} topics)))
            (is (zero? (t2/count :model/Card :id [:in @ids])))))))))

(deftest update-cards-for-replacement-test
  (testing "each row is applied to its own Card"
    (mt/with-temp [:model/Card {a :id} {:name "A"}
                   :model/Card {b :id} {:name "B"}]
      (card/update-cards! [{:id a :name "A2"} {:id b :name "B2"}] {:writer :replacement})
      (is (= ["A2" "B2"] (t2/select-fn-vec :name :model/Card :id [:in [a b]] {:order-by [:id]}))))))

(deftest published-update-statement-count-test
  (testing "updating Cards as a user takes as many statements for many Cards as for few, for each kind of change"
    (mt/with-temp [:model/Collection {collection-id :id} {}]
      (let [update-cards (fn [changes n]
                           (let [ids (mapv :id (card/create-cards! (cards-with-metadata n collection-id)))]
                             (mt/with-current-user (mt/user->id :crowberto)
                               (statement-count #(card/update-cards! (mapv (fn [id] (assoc changes :id id)) ids))))))]
        (doseq [changes [{:name "Renamed"} {:display :bar} {:description "described"}]]
          (testing (pr-str (keys changes))
            (update-cards changes 2)
            (is (= (update-cards changes 2) (update-cards changes 6)))))))))

(deftest published-delete-statement-count-test
  (testing "deleting Cards as a user takes as many statements for many Cards as for few"
    (mt/with-temp [:model/Collection {collection-id :id} {}]
      (let [delete (fn [n]
                     (let [ids (mapv :id (card/create-cards! (cards-with-metadata n collection-id)))]
                       (mt/with-current-user (mt/user->id :crowberto)
                         (mt/with-dynamic-fn-redefs [card/delete-card-tests-for-cards! (fn [_card-id] nil)]
                           (statement-count #(card/delete-cards! ids))))))]
        (delete 2)
        (is (= (delete 2) (delete 6)))))))

(deftest delete-cards-statement-count-test
  (testing "deleting Cards takes as many statements for many Cards as for few"
    (mt/with-temp [:model/Collection {collection-id :id} {}]
      (let [delete (fn [n]
                     (let [ids (mapv :id (card/create-cards! (cards-with-metadata n collection-id)))]
                       (mt/with-dynamic-fn-redefs [card/delete-card-tests-for-cards! (fn [_card-id] nil)]
                         (statement-count #(card/delete-cards! ids)))))]
        (delete 2)
        (is (= (delete 2) (delete 6)))))))

(deftest collection-archive-cards-statement-count-test
  (testing "archiving a Collection takes as many statements for many Cards as for few"
    (mt/initialize-if-needed! :db)
    ;; Keep indexing the archive events without a periodic refresh of the shared index metadata.
    (search.tu/with-temp-index-table-if-supported
      (let [archive (fn [n]
                      (mt/with-temp [:model/Collection {collection-id :id} {}]
                        (let [card-ids (mapv :id (card/create-cards! (cards-with-metadata n collection-id)))
                              calls    (statement-count
                                        #(collection/update-collections! [{:id collection-id :archived true}] nil))]
                          (is (true? (t2/select-one-fn :archived :model/Collection :id collection-id)))
                          (is (= n (t2/count :model/Card :id [:in card-ids] :archived true)))
                          calls)))]
        (archive 2)
        (is (= (archive 2) (archive 6)))))))

(deftest card-hooks-run-no-statement-test
  (testing "plain writes of Cards take as many statements for many Cards as for few, since the hooks run none"
    (mt/with-temp [:model/Collection {collection-id :id} {}]
      (let [insert-cards (fn [n]
                           (statement-count #(t2/insert! :model/Card (cards-with-metadata n collection-id))))
            update-cards (fn [n]
                           (let [ids (mapv :id (card/create-cards! (cards-with-metadata n collection-id)))]
                             (statement-count #(t2/update! :model/Card :id [:in ids] {:name "Renamed"}))))
            delete-cards (fn [n]
                           (let [ids (mapv :id (card/create-cards! (cards-with-metadata n collection-id)))]
                             (mt/with-dynamic-fn-redefs [card/delete-card-tests-for-cards! (fn [_card-id] nil)]
                               (statement-count #(t2/delete! :model/Card :id [:in ids])))))]
        (testing "inserting"
          (insert-cards 2)
          (is (= (insert-cards 2) (insert-cards 6))))
        (testing "updating"
          (update-cards 2)
          (is (= (update-cards 2) (update-cards 6))))
        (testing "deleting"
          (delete-cards 2)
          (is (= (delete-cards 2) (delete-cards 6))))))))

(deftest create-cards-virtual-database-source-card-test
  (testing "create-cards! stores the database and table of the source card for a legacy query on the virtual database"
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Card source {:dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}]
        (let [[{:keys [id]}] (card/create-cards! [(assoc (dissoc (mt/with-temp-defaults :model/Card) :database_id)
                                                         :dataset_query (lib-be/normalize-query {:database lib.schema.id/saved-questions-virtual-database-id
                                                                                                 :type     :query
                                                                                                 :query    {:source-table (str "card__" (:id source))}}))])]
          (is (=? {:database_id (mt/id) :table_id (mt/id :venues) :source_card_id (:id source)}
                  (t2/select-one :model/Card :id id))))))))

(deftest update-cards-virtual-database-source-card-test
  (testing "update-cards! stores the database and table of the source card for a legacy query on the virtual database"
    (mt/with-model-cleanup [:model/Card]
      (mt/with-temp [:model/Card source {:dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}
                     :model/Card card   {:dataset_query (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :users)))}]
        (card/update-cards! [{:id (:id card) :dataset_query (lib-be/normalize-query {:database lib.schema.id/saved-questions-virtual-database-id
                                                                                     :type     :query
                                                                                     :query    {:source-table (str "card__" (:id source))}})}])
        (is (=? {:database_id (mt/id) :table_id (mt/id :venues) :source_card_id (:id source)}
                (t2/select-one :model/Card :id (:id card))))))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (mt/with-temp [:model/Collection {from-id :id}      {}
                 :model/Collection {to-id :id}        {}
                 :model/Dashboard  {dashboard-id :id} {:collection_id from-id}]
    (mt/with-model-cleanup [:model/ModerationReview :model/Card :model/Collection]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [rows     (fn [n] (cards-with-metadata n from-id))
              fresh!   (fn [n] (mapv :id (card/create-cards! (rows n))))
              update!  (fn [prepare changes n]
                         (let [ids (fresh! n)]
                           (prepare (take-nth 2 ids))
                           (events.tu/statement-count! #(card/update-cards! (mapv (fn [id] (assoc changes :id id)) ids)))))
              counted  (fn [f]
                         (f 1)
                         (is (= (f 2) (f 6))))]
          (testing "creating cards, some of them models and some dashboard questions"
            (counted (fn [n]
                       (let [rows (mapv (fn [i row]
                                          (cond-> row
                                            (odd? i)  (assoc :type :model)
                                            (even? i) (-> (dissoc :collection_id) (assoc :dashboard_id dashboard-id))))
                                        (range n)
                                        (rows n))]
                         (events.tu/statement-count! #(card/create-cards! rows))))))
          (testing "updating columns, some already holding the new value"
            (counted (partial update!
                              (fn [ids] (card/update-cards! (mapv (fn [id] {:id id :name "Same"}) ids)))
                              {:name "Same"})))
          (testing "archiving cards, some already archived"
            (counted (partial update!
                              (fn [ids] (card/update-cards! (mapv (fn [id] {:id id :archived true}) ids)))
                              {:archived true})))
          (testing "restoring cards, some already live"
            (counted (partial update!
                              (fn [ids] (card/update-cards! (mapv (fn [id] {:id id :archived true}) ids)))
                              {:archived false})))
          (testing "moving cards, some already in the Collection"
            (counted (partial update!
                              (fn [ids] (card/update-cards! (mapv (fn [id] {:id id :collection_id to-id}) ids)))
                              {:collection_id to-id})))
          (testing "moving cards from a Collection of their own each to one Collection"
            (counted (fn [n]
                       (let [sources (mapv (fn [_] (t2/insert-returning-pk! :model/Collection (mt/with-temp-defaults :model/Collection))) (range n))
                             ids     (mapv (fn [source] (t2/insert-returning-pk! :model/Card (assoc (mt/with-temp-defaults :model/Card) :collection_id source)))
                                           sources)]
                         (events.tu/statement-count!
                          #(card/update-cards! (mapv (fn [id] {:id id :collection_id to-id}) ids)))))))
          (testing "changing the type of cards, some already of the type"
            (counted (partial update!
                              (fn [ids] (card/update-cards! (mapv (fn [id] {:id id :type :model}) ids)))
                              {:type :model})))
          (testing "deleting cards"
            (counted (fn [n] (let [ids (fresh! n)] (events.tu/statement-count! #(card/delete-cards! ids))))))
          (testing "touching and counting uses"
            (counted (fn [n]
                       (let [ids (fresh! n)]
                         (events.tu/statement-count!
                          #(card/touch-last-used! (zipmap ids (repeat (java.time.Instant/now))))))))
            (counted (fn [n]
                       (let [ids (fresh! n)]
                         (events.tu/statement-count! #(card/increment-view-counts! {3 ids}))))))
          (testing "invalidating cached results"
            (counted (fn [n]
                       (let [ids (fresh! n)]
                         (events.tu/statement-count! #(card/invalidate-cached-results! ids (java.time.Instant/now)))))))
          (testing "placing new dashboard questions"
            (counted (fn [n]
                       (let [rows  (mapv (fn [row] (-> row (dissoc :collection_id) (assoc :dashboard_id dashboard-id))) (rows n))
                             cards (card/create-cards! rows)]
                         (events.tu/statement-count! #(card/place-new-dashboard-questions! cards rows)))))))))))

(deftest can-create-all-answers-as-create-check-does-test
  (mt/with-temp [:model/Collection writable   {}
                 :model/Collection read-only  {}
                 :model/Collection hidden     {}
                 :model/Collection tl-coll    {}
                 :model/Timeline   timeline   {:collection_id (:id tl-coll)}]
    (perms/grant-collection-readwrite-permissions! (perms-group/all-users) writable)
    (perms/grant-collection-read-permissions! (perms-group/all-users) read-only)
    (perms/revoke-collection-permissions! (perms-group/all-users) hidden)
    (perms/revoke-collection-permissions! (perms-group/all-users) tl-coll)
    (let [in            (fn [collection] {:collection_id (:id collection)})
          selecting     (fn [collection] (assoc (in collection) :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]}))
          answers       (fn [cards]
                          {:bulk     (card/can-create-all? (mapv (fn [c] [c nil]) cards))
                           :one-each (every? #(mi/can-create? :model/Card %) cards)})
          check!        (fn [expected cards]
                          (is (= {:bulk expected :one-each expected} (answers cards))))]
      (mt/with-test-user :rasta
        (testing "a user with write access to every Collection"
          (check! true [(in writable) (in writable)]))
        (testing "a Collection that the user only reads, not first"
          (check! false [(in writable) (in read-only) (in writable)]))
        (testing "a Collection that the user cannot see"
          (check! false [(in writable) (in hidden)]))
        (testing "a timeline that the user cannot read, not first"
          (check! false [(in writable) (selecting tl-coll)])
          (check! false [(assoc (selecting tl-coll) :collection_id (:id writable)) (in writable)]))
        (testing "the root Collection"
          (check! (boolean (mi/can-create? :model/Card {:collection_id nil})) [(in writable) {:collection_id nil}])))
      (mt/with-test-user :crowberto
        (testing "a superuser"
          (check! true [(in writable) (in read-only) (in hidden) (selecting tl-coll) {:collection_id nil}]))))
    (testing "a Collection that does not exist is not answered in bulk, which leaves the 404 to the single check"
      (mt/with-test-user :rasta
        (is (false? (card/can-create-all? [[{:collection_id Integer/MAX_VALUE} nil]])))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Not found" (mi/can-create? :model/Card {:collection_id Integer/MAX_VALUE})))))))

(deftest new-dashboard-questions-timeline-permissions-test
  (mt/with-temp [:model/Collection tl-coll   {}
                 :model/Timeline   timeline  {:collection_id (:id tl-coll)}
                 :model/Dashboard  dashboard {:public_uuid (str (random-uuid))}
                 :model/Dashboard  private   {}]
    (perms/revoke-collection-permissions! (perms-group/all-users) tl-coll)
    (let [row     (fn [dashboard-id selecting?]
                    (cond-> {:dashboard_id dashboard-id :display :line :visualization_settings {}}
                      selecting? (assoc :visualization_settings {:timeline.selected_timeline_ids [(:id timeline)]})))
          check!  card/check-new-dashboard-questions-timeline-permissions]
      (testing "a row that selects a timeline the user cannot read, not first, on a shared dashboard"
        (mt/with-test-user :rasta
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions"
                                (check! [(row (:id dashboard) false) (row (:id dashboard) true) (row (:id dashboard) false)])))
          (testing "with the display given as a string"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"You don't have permissions"
                                  (check! [(assoc (row (:id dashboard) true) :display "line")]))))))
      (testing "a dashboard that is not shared needs no timeline permission"
        (mt/with-test-user :rasta
          (is (nil? (check! [(row (:id private) true)])))))
      (testing "a superuser reads every timeline"
        (mt/with-test-user :crowberto
          (is (nil? (check! [(row (:id dashboard) true)])))))
      (testing "once the user can read the timeline"
        (perms/grant-collection-read-permissions! (perms-group/all-users) tl-coll)
        (mt/with-test-user :rasta
          (is (nil? (check! [(row (:id dashboard) true) (row (:id dashboard) true)])))))
      (testing "the statements do not grow with the rows"
        (mt/with-test-user :rasta
          (let [counted (fn [n] (events.tu/statement-count! #(check! (repeat n (row (:id dashboard) true)))))]
            (counted 1)
            (is (= (counted 2) (counted 6)))))))))

(deftest place-new-dashboard-questions-statement-counts-test
  (mt/with-model-cleanup [:model/DashboardCard :model/Card]
    (mt/with-temp [:model/Dashboard dashboard {}]
      (let [new-cards (fn [n]
                        (let [rows  (mapv (fn [_] (assoc (mt/with-temp-defaults :model/Card) :dashboard_id (:id dashboard) :display :line)) (range n))
                              cards (mapv (fn [row] (t2/select-one :model/Card :id (t2/insert-returning-pk! :model/Card row))) rows)]
                          [cards (mapv (fn [_] {:dashboard_id (:id dashboard)}) cards)]))
            counted   (fn [n]
                        (let [[cards rows] (new-cards n)]
                          (events.tu/statement-count! #(card/place-new-dashboard-questions! cards rows))))]
        (counted 1)
        (is (= (counted 2) (counted 6)))))))

(defn- do-with-three-alerted-cards!
  "Call `f` with the ids of 3 Cards that each have an alert emailing Rasta."
  [f]
  (notification.tu/with-channel-fixtures [:channel/email]
    (let [handlers [{:channel_type :channel/email
                     :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]]
      (notification.tu/with-card-notification
        [n1 {:card {:name "Alerted one" :display :line} :handlers handlers}]
        (notification.tu/with-card-notification
          [n2 {:card {:name "Alerted two" :display :line} :handlers handlers}]
          (notification.tu/with-card-notification
            [n3 {:card {:name "Alerted three" :display :line} :handlers handlers}]
            (f (mapv #(-> % :payload :card_id) [n1 n2 n3]))))))))

(deftest archive-cards-with-alerts-one-event-test
  (testing "archiving 3 Cards with alerts publishes one event holding all 3 Cards"
    (do-with-three-alerted-cards!
     (fn [card-ids]
       (let [events (atom [])]
         (mt/with-test-user :crowberto
           (with-redefs [events/publish-event! (fn [topic event]
                                                 (when (= :event/card-update.notification-deleted.card-archived topic)
                                                   (swap! events conj event)))]
             (notification.tu/do-with-after-commit-now
              #(card/update-cards! (mapv (fn [id] {:id id :archived true}) card-ids)))))
         (is (= 1 (count @events)))
         (is (= (set card-ids) (set (map (comp :id :card) (:objects (first @events)))))))))))

(deftest archive-cards-with-alerts-one-email-each-test
  (testing "archiving 3 Cards with alerts emails the recipients once for each Card"
    (do-with-three-alerted-cards!
     (fn [card-ids]
       (let [emails (notification.tu/with-mock-inbox-email!
                      (api.notification-test/with-send-messages-sync!
                        (mt/with-test-user :crowberto
                          (notification.tu/do-with-after-commit-now
                           #(card/update-cards! (mapv (fn [id] {:id id :archived true}) card-ids))))))]
         (is (= 3 (count emails)))
         (is (every? #(= "One of your alerts has stopped working" (:subject %)) emails)))))))

(defn- hydrated-values
  "The number of statements hydrating `k` on `cards` takes and what `f` reads from each hydrated card."
  [cards k f]
  (t2/with-call-count [call-count]
    (let [hydrated (doall (t2/hydrate (vec cards) k))]
      {:statements (call-count)
       :values     (mapv f hydrated)})))

(deftest document-card-can-read-statements-do-not-grow-with-cards-test
  (let [creator (mt/user->id :crowberto)]
    (mt/with-temp [:model/Collection {open :id}       {}
                   :model/Collection {closed :id}     {}
                   :model/Document   {open-doc :id}   {:name "Open" :creator_id creator :collection_id open}
                   :model/Document   {closed-doc :id} {:name "Closed" :creator_id creator :collection_id closed}
                   :model/Card       {c1 :id}         {:collection_id open :document_id open-doc}
                   :model/Card       {c2 :id}         {:collection_id closed :document_id closed-doc}
                   :model/Card       {c3 :id}         {:collection_id open :document_id open-doc}
                   :model/Card       {c4 :id}         {:collection_id closed :document_id closed-doc}
                   :model/Card       {c5 :id}         {:collection_id open :document_id open-doc}
                   :model/Card       {c6 :id}         {:collection_id closed :document_id closed-doc}]
      (mt/with-non-admin-groups-no-collection-perms open
        (mt/with-non-admin-groups-no-collection-perms closed
          (perms/grant-collection-read-permissions! (perms-group/all-users) open)
          (mt/with-test-user :rasta
            (let [cards (mapv #(t2/select-one :model/Card :id %) [c1 c2 c3 c4 c5 c6])]
              (hydrated-values (take 1 cards) :can_read mi/can-read?)
              (is (= (:statements (hydrated-values (take 2 cards) :can_read mi/can-read?))
                     (:statements (hydrated-values cards :can_read mi/can-read?))))
              (is (= [true false true false true false] (:values (hydrated-values cards :can_read mi/can-read?))))
              (testing "each card gets the answer it gets alone"
                (is (= (mapv #(mi/can-read? (t2/hydrate % :can_read)) cards)
                       (:values (hydrated-values cards :can_read mi/can-read?))))))))))))

(defn- per-card-can-manage-db?
  "The answer the per-card `:can_manage_db` hydration gave: the permission of the current user on the Database of
  `card` asked alone."
  [card]
  (data-perms/user-has-permission-for-databases? (data-perms/user-info api/*current-user-id*)
                                                 :perms/manage-database :yes [(:database_id card)]))

(deftest can-manage-db-statements-do-not-grow-with-cards-test
  (mt/with-temp [:model/Database                   {other-db :id} {}
                 :model/PermissionsGroup           {group-id :id} {}
                 :model/PermissionsGroupMembership _              {:user_id (mt/user->id :rasta) :group_id group-id}]
    (mt/with-restored-data-perms!
      (data-perms/set-database-permission! group-id (mt/id) :perms/manage-database :yes)
      (mt/with-current-user (mt/user->id :rasta)
        (let [cards (mapv #(t2/instance :model/Card {:id % :database_id (if (even? %) (mt/id) other-db)}) (range 6))]
          (hydrated-values (take 1 cards) :can_manage_db :can_manage_db)
          (is (= (:statements (hydrated-values (take 2 cards) :can_manage_db :can_manage_db))
                 (:statements (hydrated-values cards :can_manage_db :can_manage_db))))
          (is (= [true false true false true false] (:values (hydrated-values cards :can_manage_db :can_manage_db))))
          (is (= (mapv per-card-can-manage-db? cards)
                 (:values (hydrated-values cards :can_manage_db :can_manage_db)))))))))

(deftest can-query-needs-query-permissions-on-dataset-query-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-no-data-perms-for-all-users!
      (mt/with-temp [:model/Collection {readable :id}   {}
                     :model/Collection {unreadable :id} {}
                     :model/Card       card             {:collection_id readable
                                                         :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}
                     :model/Card       hidden           {:collection_id unreadable
                                                         :dataset_query (lib/native-query (mt/metadata-provider) "SELECT 1")}]
        (perms/grant-collection-read-permissions! (perms-group/all-users) readable)
        (mt/with-test-user :rasta
          (testing "readable card without native query permissions"
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder}
              (is (true? (mi/can-read? (t2/hydrate card :can_read))))
              (is (= [false false] (mapv mi/can-query? (t2/hydrate [card hidden] :can_query))))))
          (testing "native query permissions: only readable card"
            (mt/with-db-perms-for-group! (perms-group/all-users) (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder-and-native}
              (is (= [true false] (mapv mi/can-query? (t2/hydrate [card hidden] :can_query)))))))))))

(deftest result-metadata-remap-dictionaries-test
  (testing "A Card's result_metadata never carries the remap dictionaries of its columns"
    (mt/with-column-remappings [venues.category_id {4 "SECRET-FOO", 11 "SECRET-BAR"}
                                venues.price       categories.name]
      (let [mp        (mt/metadata-provider)
            query     (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                          (lib/with-fields [(lib.metadata/field mp (mt/id :venues :id))
                                            (lib.metadata/field mp (mt/id :venues :category_id))])
                          (lib/order-by (lib.metadata/field mp (mt/id :venues :id)))
                          (lib/limit 2))
            internal  {:lib/type              :metadata.column.remapping/internal
                       :id                    1
                       :name                  "Category ID [internal remap]"
                       :values                [4 11]
                       :human-readable-values ["SECRET-FOO" "SECRET-BAR"]}
            external  {:lib/type :metadata.column.remapping/external
                       :id       2
                       :name     "Price [external remap]"
                       :field-id (mt/id :categories :name)}
            remapped  (mapv #(assoc % :lib/internal-remap internal, :lib/external-remap external)
                            (qp.preprocess/query->expected-cols query))
            remap-keys (fn [x]
                         (->> (tree-seq coll? seq x)
                              (filter map?)
                              (mapcat keys)
                              (filter #{:lib/internal-remap :lib/external-remap})))]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query query, :result_metadata remapped}]
          (testing "saving drops them"
            (let [stored (:result_metadata (t2/query-one {:select [:result_metadata]
                                                          :from   [:report_card]
                                                          :where  [:= :id card-id]}))]
              (is (not-any? #(str/includes? stored %) ["internal-remap" "external-remap" "SECRET-FOO"]))))
          (testing "a value stored before they were dropped is read without them"
            (t2/query-one {:update :report_card
                           :set    {:result_metadata (json/encode remapped)}
                           :where  [:= :id card-id]})
            (is (empty? (remap-keys (t2/select-one-fn :result_metadata :model/Card :id card-id))))
            (let [response (mt/user-http-request :rasta :get 200 (str "card/" card-id))]
              (is (seq (:result_metadata response)))
              (is (not (str/includes? (pr-str response) "SECRET-FOO")))))
          (testing "a query on the Card still adds the internal remap's display values"
            (is (= [[1 4 "SECRET-FOO"] [2 11 "SECRET-BAR"]]
                   (mt/rows (qp/process-query (lib/query mp (lib.metadata/card mp card-id))))))))))))
