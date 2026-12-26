(ns metabase-enterprise.replacement.source-swap-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [medley.core :as m]
   [metabase-enterprise.dependencies.events]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.replacement.entity :as replacement.entity]
   [metabase-enterprise.replacement.field-refs :as replacement.field-refs]
   [metabase-enterprise.replacement.source-swap :as replacement.source-swap]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Card --------------------------------------------------------

(deftest card-swap-source!-source-table-test
  (testing "swap-source! should update source-table and table_id when swapping tables"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query query
                                                    :table_id      (mt/id :orders)}]
            (replacement.field-refs/upgrade-field-refs! [:card card-id])
            (replacement.source-swap/swap-source! [:card card-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (let [card (t2/select-one :model/Card :id card-id)]
              (is (= (mt/id :reviews) (:table_id card)))
              (is (= (mt/id :reviews)
                     (get-in card [:dataset_query :stages 0 :source-table]))))))))))

(deftest card-swap-source!-source-card-test
  (testing "swap-source! should update source-card when swapping card sources"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card {old-source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                         :model/Card {new-source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :reviews)))}
                         :model/Card {card-id :id}       {:dataset_query {:lib/type :mbql/query
                                                                          :database (mt/id)
                                                                          :stages   [{:lib/type    :mbql.stage/mbql
                                                                                      :source-card old-source-id}]}}]
            (replacement.field-refs/upgrade-field-refs! [:card card-id])
            (replacement.source-swap/swap-source! [:card card-id]
                                                  [:card old-source-id]
                                                  [:card new-source-id])
            (is (= new-source-id
                   (get-in (t2/select-one :model/Card :id card-id)
                           [:dataset_query :stages 0 :source-card])))))))))

(deftest card-swap-source!-native-query-test
  (testing "swap-source! should replace table name in native SQL"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (lib/native-query mp "SELECT ID FROM ORDERS")]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query query}]
            (replacement.field-refs/upgrade-field-refs! [:card card-id])
            (replacement.source-swap/swap-source! [:card card-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (is (= "SELECT ID FROM PUBLIC.REVIEWS"
                   (lib/raw-native-query (:dataset_query (t2/select-one :model/Card :id card-id)))))))))))

(deftest card-swap-source!-native-card-reference-as-cte-body-test
  (testing "swap-source! from card to table replaces card reference in CTE body with subquery"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card {model-id :id} {:type          :model
                                                     :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                         :model/Card {card-id :id}  {:dataset_query (lib/native-query
                                                                     mp
                                                                     (str "WITH x AS {{#" model-id "}} SELECT COUNT(*) FROM x"))}]
            (replacement.field-refs/upgrade-field-refs! [:card card-id])
            (replacement.source-swap/swap-source! [:card card-id]
                                                  [:card model-id]
                                                  [:table (mt/id :orders)])
            (is (= "WITH x AS (SELECT * FROM \"PUBLIC\".\"ORDERS\") SELECT COUNT(*) FROM x"
                   (lib/raw-native-query (:dataset_query (t2/select-one :model/Card :id card-id)))))))))))

(deftest ^:mb/driver-tests card-swap-source!-native-query-quoted-name-in-another-case-test
  (testing "on SQL Server, which ignores case in a quoted name, a native card that quotes the table in another case reads
           the new table after the swap"
    (mt/test-driver :sqlserver
      (mt/with-premium-features #{:dependencies}
        (mt/with-test-user :rasta
          (let [mp         (mt/metadata-provider)
                other-case (fn [table-id]
                             (let [{schema :schema table :name} (lib.metadata/table mp table-id)]
                               (str "[" (u/upper-case-en schema) "].[" (u/upper-case-en table) "]")))
                count-sql  (fn [table-id] (str "SELECT COUNT(*) FROM " (other-case table-id)))
                row-count  (fn [query] (-> (qp/process-query query) mt/rows ffirst long))
                reviews    (row-count (lib/native-query mp (count-sql (mt/id :reviews))))
                orders     (:name (lib.metadata/table mp (mt/id :orders)))]
            (testing "control: the name is quoted in another case than the stored one"
              (is (not= orders (u/upper-case-en orders))))
            (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/native-query mp (count-sql (mt/id :orders)))}]
              (replacement.field-refs/upgrade-field-refs! [:card card-id])
              (replacement.source-swap/swap-source! [:card card-id]
                                                    [:table (mt/id :orders)]
                                                    [:table (mt/id :reviews)])
              (let [query (:dataset_query (t2/select-one :model/Card :id card-id))]
                (is (not (str/includes? (lib/raw-native-query query) (u/upper-case-en orders))))
                (is (= reviews (row-count query)))))))))))

(deftest card-swap-source!-native-query-preserves-result-metadata-test
  (testing "swap-source! should preserve `:result_metadata` for native queries"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp              (mt/metadata-provider)
              query           (lib/native-query mp "SELECT ID FROM ORDERS")
              result-metadata [{:name "ID" :base_type :type/Integer}]]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query   query
                                                    :result_metadata result-metadata}]
            (replacement.field-refs/upgrade-field-refs! [:card card-id])
            (replacement.source-swap/swap-source! [:card card-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (let [card (t2/select-one :model/Card :id card-id)]
              (is (= "SELECT ID FROM PUBLIC.REVIEWS"
                     (lib/raw-native-query (:dataset_query card))))
              (is (=? [{:name "ID" :base_type :type/Integer}]
                      (:result_metadata card))))))))))

(deftest card-swap-source!-broken-query-test
  (testing "swap-source! should not crash on a card with a broken query"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/native-query mp "SELECT 1")}]
            (t2/update! :model/Card :id card-id {:dataset_query {}})
            (replacement.source-swap/swap-source! [:card card-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (is (= {} (:dataset_query (t2/select-one :model/Card :id card-id))))))))))

(deftest card-swap-source!-updates-parameter-values-source-config-card-id-test
  (testing "swap-source! should update card_id in card parameter values_source_config for card-to-card swaps"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card {old-source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                         :model/Card {new-source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :reviews)))}
                         :model/Card {card-id :id}
                         {:dataset_query (lib/native-query mp "SELECT 1")
                          :parameters    [{:id                   "cat-param"
                                           :name                 "category"
                                           :type                 :string/=
                                           :values_source_type   "card"
                                           :values_source_config {:card_id     old-source-id
                                                                  :value_field [:field "ID" {:base-type :type/Integer}]}}]}]
            (replacement.source-swap/swap-source! [:card card-id]
                                                  [:card old-source-id]
                                                  [:card new-source-id])
            (testing ":parameters JSONB on the card is updated"
              (is (= new-source-id
                     (-> (t2/select-one :model/Card :id card-id)
                         :parameters first :values_source_config :card_id))))
            (testing "parameter_card row is synced"
              (is (= new-source-id
                     (t2/select-one-fn :card_id :model/ParameterCard
                                       :parameterized_object_type "card"
                                       :parameterized_object_id   card-id
                                       :parameter_id              "cat-param"))))))))))

(deftest card-swap-source!-card-to-table-leaves-parameter-untouched-test
  (testing "swap-source! should NOT update parameter values_source_config card_id on card-to-table swaps"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card {old-source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                         :model/Card {card-id :id}
                         {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                          :parameters    [{:id                   "cat-param"
                                           :name                 "category"
                                           :type                 :string/=
                                           :values_source_type   "card"
                                           :values_source_config {:card_id     old-source-id
                                                                  :value_field [:field "ID" {:base-type :type/Integer}]}}]}]
            (replacement.source-swap/swap-source! [:card card-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (is (= old-source-id
                   (-> (t2/select-one :model/Card :id card-id)
                       :parameters first :values_source_config :card_id)))))))))

(deftest card-swap-source!-dynamic-goal-card-to-card-test
  (testing "swap-source! points a dynamic goal reading the old card at the new one, and moves its dependency with it"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp       (mt/metadata-provider)
              orders   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
              products (lib/query mp (lib.metadata/table mp (mt/id :products)))]
          (mt/with-temp [:model/Card {old-source-id :id} {:dataset_query orders}
                         :model/Card {new-source-id :id} {:dataset_query orders}
                         :model/Card {card-id :id}
                         {:dataset_query          products
                          :visualization_settings {:graph.goal_value {:id old-source-id :type "card" :column "count"}}}]
            (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
              (deps.test/synchronously-run-dependency-job!)
              (replacement.source-swap/swap-source! [:card card-id]
                                                    [:card old-source-id]
                                                    [:card new-source-id])
              (deps.test/synchronously-run-dependency-job!)
              (is (= {:id new-source-id :type "card" :column "count"}
                     (:graph.goal_value (t2/select-one-fn :visualization_settings :model/Card :id card-id))))
              (is (not (t2/exists? :model/Dependency
                                   :from_entity_type :card :from_entity_id card-id
                                   :to_entity_type :card :to_entity_id old-source-id)))
              (is (t2/exists? :model/Dependency
                              :from_entity_type :card :from_entity_id card-id
                              :to_entity_type :card :to_entity_id new-source-id)))))))))

(deftest card-swap-source!-dynamic-goal-card-to-table-test
  (testing "swap-source! to a table leaves a dynamic goal, which can't read a table, and its dependency on the old card"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp       (mt/metadata-provider)
              orders   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
              products (lib/query mp (lib.metadata/table mp (mt/id :products)))]
          (mt/with-temp [:model/Card {old-source-id :id} {:dataset_query orders}
                         :model/Card {card-id :id}
                         {:dataset_query          products
                          :visualization_settings {:graph.goal_value {:id old-source-id :type "card" :column "count"}}}]
            (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
              (deps.test/synchronously-run-dependency-job!)
              (replacement.source-swap/swap-source! [:card card-id]
                                                    [:card old-source-id]
                                                    [:table (mt/id :orders)])
              (deps.test/synchronously-run-dependency-job!)
              (is (= old-source-id
                     (-> (t2/select-one-fn :visualization_settings :model/Card :id card-id) :graph.goal_value :id)))
              (is (t2/exists? :model/Dependency
                              :from_entity_type :card :from_entity_id card-id
                              :to_entity_type :card :to_entity_id old-source-id)))))))))

(deftest card-swap-source!-dynamic-goal-refused-write-test
  (testing "swap-source! leaves a dynamic goal's dependency on the old card when the write of the rewritten goal fails"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp       (mt/metadata-provider)
              orders   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
              products (lib/query mp (lib.metadata/table mp (mt/id :products)))]
          (mt/with-temp [:model/Card {old-source-id :id} {:dataset_query orders}
                         :model/Card {new-source-id :id} {:dataset_query orders}
                         :model/Card {card-id :id}
                         {:dataset_query          products
                          :visualization_settings {:graph.goal_value {:id old-source-id :type "card" :column "count"}}}]
            (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
              (deps.test/synchronously-run-dependency-job!)
              (mt/with-dynamic-fn-redefs [replacement.entity/apply-writes! (fn [& _] (throw (ex-info "refused" {})))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused"
                                      (replacement.source-swap/swap-source! [:card card-id]
                                                                            [:card old-source-id]
                                                                            [:card new-source-id]))))
              (deps.test/synchronously-run-dependency-job!)
              (is (t2/exists? :model/Dependency
                              :from_entity_type :card :from_entity_id card-id
                              :to_entity_type :card :to_entity_id old-source-id))
              (is (not (t2/exists? :model/Dependency
                                   :from_entity_type :card :from_entity_id card-id
                                   :to_entity_type :card :to_entity_id new-source-id))))))))))

(deftest card-swap-source!-dynamic-goal-and-query-card-to-table-test
  (testing "swap-source! to a table moves a query's read of the old card to the table and keeps the goal's"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp     (mt/metadata-provider)
              orders (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
          (mt/with-temp [:model/Card {old-source-id :id} {:dataset_query orders}
                         :model/Card {card-id :id}
                         {:dataset_query          {:lib/type :mbql/query
                                                   :database (mt/id)
                                                   :stages   [{:lib/type    :mbql.stage/mbql
                                                               :source-card old-source-id}]}
                          :visualization_settings {:graph.goal_value {:id old-source-id :type "card" :column "count"}}}]
            (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
              (replacement.field-refs/upgrade-field-refs! [:card card-id])
              (deps.test/synchronously-run-dependency-job!)
              (replacement.source-swap/swap-source! [:card card-id]
                                                    [:card old-source-id]
                                                    [:table (mt/id :orders)])
              (deps.test/synchronously-run-dependency-job!)
              (is (= (mt/id :orders)
                     (get-in (t2/select-one :model/Card :id card-id) [:dataset_query :stages 0 :source-table])))
              (is (= #{[:card old-source-id] [:table (mt/id :orders)]}
                     (into #{}
                           (map (juxt :to_entity_type :to_entity_id))
                           (t2/select :model/Dependency :from_entity_type :card :from_entity_id card-id)))))))))))

;;; ------------------------------------------------ Transform --------------------------------------------------------

(deftest transform-swap-source!-source-table-test
  (testing "swap-source! should update source-table in transform query"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
          (mt/with-temp [:model/Transform {transform-id :id} {:name   "test transform"
                                                              :source {:type :query :query query}
                                                              :target {:database (mt/id) :type "table" :name "out"}}]
            (replacement.field-refs/upgrade-field-refs! [:transform transform-id])
            (replacement.source-swap/swap-source! [:transform transform-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (is (= (mt/id :reviews)
                   (get-in (t2/select-one :model/Transform :id transform-id)
                           [:source :query :stages 0 :source-table])))))))))

(deftest transform-swap-source!-publishes-audit-event-test
  (mt/with-premium-features #{:dependencies}
    (mt/with-test-user :rasta
      (let [mp     (mt/metadata-provider)
            query  (lib/query mp (lib.metadata/table mp (mt/id :orders)))
            topics (atom [])]
        (mt/with-temp [:model/Transform {transform-id :id} {:name   "test transform"
                                                            :source {:type :query :query query}
                                                            :target {:database (mt/id) :type "table" :name "out"}}]
          (with-redefs [events/publish-event! (fn [topic event] (swap! topics into (for [change (:changes event [event])] [topic (get-in change [:object :id])])))]
            (replacement.source-swap/swap-source! [:transform transform-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)]))
          (is (some #{[:event/transform-update transform-id]} @topics)))))))

;;; ------------------------------------------------- Segment ----------------------------------------------------------

(deftest segment-swap-source!-source-table-test
  (testing "swap-source! should update source-table and table_id in segment definition"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :id)) 10)))]
          (mt/with-temp [:model/Segment {segment-id :id} {:definition query}]
            (replacement.field-refs/upgrade-field-refs! [:segment segment-id])
            (replacement.source-swap/swap-source! [:segment segment-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (let [segment (t2/select-one :model/Segment :id segment-id)]
              (is (= (mt/id :reviews) (:table_id segment)))
              (is (= (mt/id :reviews)
                     (get-in segment [:definition :stages 0 :source-table]))))))))))

(deftest segment-swap-source!-broken-query-test
  (testing "swap-source! should not crash on a segment with a broken definition"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :id)) 10)))]
          (mt/with-temp [:model/Segment {segment-id :id} {:definition query}]
            (t2/query-one {:update (t2/table-name :model/Segment)
                           :set    {:definition "{}"}
                           :where  [:= :id segment-id]})
            (is (nil? (replacement.source-swap/swap-source! [:segment segment-id]
                                                            [:table (mt/id :orders)]
                                                            [:table (mt/id :reviews)])))))))))

;;; ------------------------------------------------- Measure ----------------------------------------------------------

(deftest measure-swap-source!-source-table-test
  (testing "swap-source! should update source-table and table_id in measure definition"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :id)))))]
          (mt/with-temp [:model/Measure {measure-id :id} {:name       "test measure"
                                                          :definition query}]
            (replacement.field-refs/upgrade-field-refs! [:measure measure-id])
            (replacement.source-swap/swap-source! [:measure measure-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (let [measure (t2/select-one :model/Measure :id measure-id)]
              (is (= (mt/id :reviews) (:table_id measure)))
              (is (= (mt/id :reviews)
                     (get-in measure [:definition :stages 0 :source-table]))))))))))

(deftest measure-swap-source!-broken-query-test
  (testing "swap-source! should not crash on a measure with a broken definition"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        (lib/aggregate (lib/count)))]
          (mt/with-temp [:model/Measure {measure-id :id} {:name       "test measure"
                                                          :definition query}]
            (t2/query-one {:update (t2/table-name :model/Measure)
                           :set    {:definition "{}"}
                           :where  [:= :id measure-id]})
            (is (nil? (replacement.source-swap/swap-source! [:measure measure-id]
                                                            [:table (mt/id :orders)]
                                                            [:table (mt/id :reviews)])))))))))

;;; ------------------------------------------------ Dashboard --------------------------------------------------------

(deftest dashboard-swap-source!-updates-parameter-values-source-config-card-id-test
  (testing "swap-source! should update card_id in dashboard parameter values_source_config for card-to-card swaps"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card      {old-source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                         :model/Card      {new-source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :reviews)))}
                         :model/Dashboard {dashboard-id :id}
                         {:parameters [{:id                   "cat-param"
                                        :name                 "category"
                                        :type                 :string/=
                                        :values_source_type   "card"
                                        :values_source_config {:card_id     old-source-id
                                                               :value_field [:field "ID" {:base-type :type/Integer}]}}]}]
            (replacement.source-swap/swap-source! [:dashboard dashboard-id]
                                                  [:card old-source-id]
                                                  [:card new-source-id])
            (testing ":parameters JSONB on the dashboard is updated"
              (is (= new-source-id
                     (-> (t2/select-one :model/Dashboard :id dashboard-id)
                         :parameters first :values_source_config :card_id))))
            (testing "parameter_card row is synced"
              (is (= new-source-id
                     (t2/select-one-fn :card_id :model/ParameterCard
                                       :parameterized_object_type "dashboard"
                                       :parameterized_object_id   dashboard-id
                                       :parameter_id              "cat-param"))))))))))

(deftest dashboard-swap-source!-card-to-table-leaves-parameter-untouched-test
  (testing "swap-source! should NOT update dashboard parameter values_source_config card_id on card-to-table swaps"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp (mt/metadata-provider)]
          (mt/with-temp [:model/Card      {old-source-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :orders)))}
                         :model/Dashboard {dashboard-id :id}
                         {:parameters [{:id                   "cat-param"
                                        :name                 "category"
                                        :type                 :string/=
                                        :values_source_type   "card"
                                        :values_source_config {:card_id     old-source-id
                                                               :value_field [:field "ID" {:base-type :type/Integer}]}}]}]
            (replacement.source-swap/swap-source! [:dashboard dashboard-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (is (= old-source-id
                   (-> (t2/select-one :model/Dashboard :id dashboard-id)
                       :parameters first :values_source_config :card_id)))))))))

(deftest dashboard-swap-source!-dynamic-goals-card-to-card-test
  (testing "swap-source! points dashcard dynamic goals reading the old card at the new one, visualizer goals included"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp       (mt/metadata-provider)
              orders   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
              products (lib/query mp (lib.metadata/table mp (mt/id :products)))]
          (mt/with-temp [:model/Card          {old-source-id :id} {:dataset_query orders}
                         :model/Card          {new-source-id :id} {:dataset_query orders}
                         :model/Card          {shown-card-id :id} {:dataset_query products}
                         :model/Dashboard     {dashboard-id :id}  {}
                         :model/DashboardCard {dashcard-id :id}
                         {:dashboard_id           dashboard-id
                          :card_id                shown-card-id
                          :visualization_settings {:progress.goal {:id old-source-id :type "card" :column "count"}}}
                         :model/DashboardCard {visualizer-dashcard-id :id}
                         {:dashboard_id           dashboard-id
                          :card_id                shown-card-id
                          :visualization_settings {:visualization
                                                   {:display  "progress"
                                                    :settings {:progress.goal {:id     old-source-id
                                                                               :type   "card"
                                                                               :column "count"}}}}}]
            (replacement.source-swap/swap-source! [:dashboard dashboard-id]
                                                  [:card old-source-id]
                                                  [:card new-source-id])
            (is (= new-source-id
                   (-> (t2/select-one-fn :visualization_settings :model/DashboardCard :id dashcard-id)
                       :progress.goal :id)))
            (is (= new-source-id
                   (-> (t2/select-one-fn :visualization_settings :model/DashboardCard :id visualizer-dashcard-id)
                       (get-in [:visualization :settings :progress.goal :id]))))))))))

(deftest dashboard-swap-source!-parameter-mappings-card-to-card-test
  (testing "swap-source! should walk parameter mapping targets without corruption during card-to-card swap"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        (lib/breakout (lib.metadata/field mp (mt/id :orders :id))))]
          (mt/with-temp [:model/Card          {old-card-id :id}  {:dataset_query query}
                         :model/Card          {new-card-id :id}  {:dataset_query query}
                         :model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id}
                         {:dashboard_id       dashboard-id
                          :card_id            old-card-id
                          :parameter_mappings [{:parameter_id "my-param"
                                                :card_id      old-card-id
                                                :target       [:dimension
                                                               [:field "ID" {:base-type :type/Integer}]]}]}]
            (replacement.source-swap/swap-source! [:dashboard dashboard-id]
                                                  [:card old-card-id]
                                                  [:card new-card-id])
            (let [dashcard (t2/select-one :model/DashboardCard :id dashcard-id)]
              (is (=? {:parameter_mappings [{:parameter_id "my-param"
                                             :card_id      old-card-id
                                             :target       [:dimension [:field (mt/id :orders :id) {}]]}]}
                      dashcard)))))))))

(deftest dashboard-swap-source!-records-one-revision-for-several-dashcards-test
  (testing "swap-source! records one Revision for a Dashboard whose three dashcards it changes"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp       (mt/metadata-provider)
              query    (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                           (lib/breakout (lib.metadata/field mp (mt/id :orders :id))))
              mappings (fn [card-id]
                         [{:parameter_id "my-param"
                           :card_id      card-id
                           :target       [:dimension [:field "ID" {:base-type :type/Integer}]]}])]
          (mt/with-temp [:model/Card          {old-card-id :id}  {:dataset_query query}
                         :model/Card          {new-card-id :id}  {:dataset_query query}
                         :model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-1 :id}   {:dashboard_id dashboard-id, :card_id old-card-id
                                                                  :parameter_mappings (mappings old-card-id)}
                         :model/DashboardCard {dashcard-2 :id}   {:dashboard_id dashboard-id, :card_id old-card-id
                                                                  :parameter_mappings (mappings old-card-id)}
                         :model/DashboardCard {dashcard-3 :id}   {:dashboard_id dashboard-id, :card_id old-card-id
                                                                  :parameter_mappings (mappings old-card-id)}]
            (let [revisions #(t2/count :model/Revision :model "Dashboard" :model_id dashboard-id)
                  before    (revisions)]
              (replacement.source-swap/swap-source! [:dashboard dashboard-id]
                                                    [:card old-card-id]
                                                    [:card new-card-id])
              (is (= (inc before) (revisions)))
              (doseq [dashcard-id [dashcard-1 dashcard-2 dashcard-3]]
                (is (=? {:parameter_mappings [{:target [:dimension [:field (mt/id :orders :id) {}]]}]}
                        (t2/select-one :model/DashboardCard :id dashcard-id)))))))))))

(deftest dashboard-swap-source!-parameter-mappings-implicit-join-test
  (testing "swap-source! should update :source-field in implicitly joined parameter targets"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp           (mt/metadata-provider)
              query        (lib/query mp (lib.metadata/table mp (mt/id :orders)))
              category-col (m/find-first #(= "CATEGORY" (:name %)) (lib/filterable-columns query))
              target       [:dimension (lib/->legacy-MBQL-ref (lib/ref category-col))]]
          (mt/with-temp [:model/Card          {card-id :id}      {:dataset_query query}
                         :model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id}
                         {:dashboard_id       dashboard-id
                          :card_id            card-id
                          :parameter_mappings [{:parameter_id "cat-param"
                                                :card_id      card-id
                                                :target       target}]}]
            (replacement.field-refs/upgrade-field-refs! [:dashboard dashboard-id])
            (replacement.source-swap/swap-source! [:dashboard dashboard-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (let [updated-target (get-in (t2/select-one :model/DashboardCard :id dashcard-id)
                                         [:parameter_mappings 0 :target])]
              (is (=? [:dimension [:field (mt/id :products :category)
                                   {:source-field (mt/id :reviews :product_id)}]]
                      updated-target)))))))))

(defn- make-click-behavior
  [card-id target]
  {:type    "link"
   :linkType "question"
   :targetId card-id
   :parameterMapping
   {(json/encode target)
    {:id     (json/encode target)
     :source {:type "column"
              :id   "ID"
              :name "ID"}
     :target {:type      "dimension"
              :id        (json/encode target)
              :dimension target}}}})

(deftest dashboard-swap-source!-click-behavior-implicit-join-test
  (testing "swap-source! should update :source-field in click behavior dimension targets"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp            (mt/metadata-provider)
              target-query  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                (lib/breakout (lib.metadata/field mp (mt/id :orders :id))))
              source-query  (lib/query mp (lib.metadata/table mp (mt/id :products)))
              category-col  (m/find-first #(= "CATEGORY" (:name %)) (lib/filterable-columns target-query))
              target        [:dimension (lib/->legacy-MBQL-ref (lib/ref category-col))]]
          (mt/with-temp [:model/Card          {target-card-id :id} {:dataset_query target-query}
                         :model/Card          {source-card-id :id} {:dataset_query source-query}
                         :model/Dashboard     {dashboard-id :id}   {}
                         :model/DashboardCard {dashcard-id :id}
                         {:dashboard_id           dashboard-id
                          :card_id                source-card-id
                          :visualization_settings {:click_behavior (make-click-behavior target-card-id target)}}]
            (replacement.field-refs/upgrade-field-refs! [:dashboard dashboard-id])
            (replacement.source-swap/swap-source! [:dashboard dashboard-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            (let [viz     (:visualization_settings (t2/select-one :model/DashboardCard :id dashcard-id))
                  viz-key (json/encode target)]
              (is (=? {:click_behavior
                       {:targetId target-card-id
                        :parameterMapping
                        {viz-key
                         {:target {:dimension ["dimension"
                                               [:field (mt/id :products :category)
                                                {:source-field (mt/id :reviews :product_id)}]]}}}}}
                      viz)))))))))

(deftest card-swap-source!-dependencies-updated-test
  (testing "dependency job moves dependency records of swapped card from old-source to new-source"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query query
                                                    :table_id      (mt/id :orders)}]
            (replacement.field-refs/upgrade-field-refs! [:card card-id])
            (mt/with-model-cleanup [:model/Dependency]
              ;; Create a dependency: card -> orders table
              (events/publish-event! :event/card-create {:changes [{:object (t2/select-one :model/Card :id card-id)}]
                                                         :user-id (mt/user->id :rasta)})
              (deps.test/synchronously-run-dependency-job!)
              (is (t2/exists? :model/Dependency
                              :from_entity_type :card :from_entity_id card-id
                              :to_entity_type :table :to_entity_id (mt/id :orders))
                  "Dependency on orders should exist before swap")
              (replacement.source-swap/swap-source! [:card card-id]
                                                    [:table (mt/id :orders)]
                                                    [:table (mt/id :reviews)])
              (deps.test/synchronously-run-dependency-job!)
              (is (not (t2/exists? :model/Dependency
                                   :from_entity_type :card :from_entity_id card-id
                                   :to_entity_type :table :to_entity_id (mt/id :orders)))
                  "Dependency on orders should be gone after swap")
              (is (t2/exists? :model/Dependency
                              :from_entity_type :card :from_entity_id card-id
                              :to_entity_type :table :to_entity_id (mt/id :reviews))
                  "Dependency on reviews should exist after swap"))))))))

(deftest segment-swap-source!-dependencies-updated-test
  (testing "dependency job moves dependency records of swapped segment"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        (lib/filter (lib/> (lib.metadata/field mp (mt/id :orders :id)) 10)))]
          (mt/with-temp [:model/Segment {segment-id :id} {:definition query}]
            (replacement.field-refs/upgrade-field-refs! [:segment segment-id])
            (mt/with-model-cleanup [:model/Dependency]
              (events/publish-event! :event/segment-create {:changes [{:object (t2/select-one :model/Segment :id segment-id)}]
                                                            :user-id (mt/user->id :rasta)})
              (deps.test/synchronously-run-dependency-job!)
              (is (t2/exists? :model/Dependency
                              :from_entity_type :segment :from_entity_id segment-id
                              :to_entity_type :table :to_entity_id (mt/id :orders)))
              (replacement.source-swap/swap-source! [:segment segment-id]
                                                    [:table (mt/id :orders)]
                                                    [:table (mt/id :reviews)])
              (deps.test/synchronously-run-dependency-job!)
              (is (not (t2/exists? :model/Dependency
                                   :from_entity_type :segment :from_entity_id segment-id
                                   :to_entity_type :table :to_entity_id (mt/id :orders)))
                  "Dependency on orders should be gone")
              (is (t2/exists? :model/Dependency
                              :from_entity_type :segment :from_entity_id segment-id
                              :to_entity_type :table :to_entity_id (mt/id :reviews))
                  "Dependency on reviews should exist"))))))))

(deftest measure-swap-source!-dependencies-updated-test
  (testing "dependency job moves dependency records of swapped measure"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        (lib/aggregate (lib/sum (lib.metadata/field mp (mt/id :orders :id)))))]
          (mt/with-temp [:model/Measure {measure-id :id} {:name       "test measure"
                                                          :definition query}]
            (replacement.field-refs/upgrade-field-refs! [:measure measure-id])
            (mt/with-model-cleanup [:model/Dependency]
              (events/publish-event! :event/measure-create {:changes [{:object (t2/select-one :model/Measure :id measure-id)}]
                                                            :user-id (mt/user->id :rasta)})
              (deps.test/synchronously-run-dependency-job!)
              (is (t2/exists? :model/Dependency
                              :from_entity_type :measure :from_entity_id measure-id
                              :to_entity_type :table :to_entity_id (mt/id :orders)))
              (replacement.source-swap/swap-source! [:measure measure-id]
                                                    [:table (mt/id :orders)]
                                                    [:table (mt/id :reviews)])
              (deps.test/synchronously-run-dependency-job!)
              (is (not (t2/exists? :model/Dependency
                                   :from_entity_type :measure :from_entity_id measure-id
                                   :to_entity_type :table :to_entity_id (mt/id :orders)))
                  "Dependency on orders should be gone")
              (is (t2/exists? :model/Dependency
                              :from_entity_type :measure :from_entity_id measure-id
                              :to_entity_type :table :to_entity_id (mt/id :reviews))
                  "Dependency on reviews should exist"))))))))

(deftest transform-swap-source!-dependencies-updated-test
  (testing "dependency job moves dependency records of swapped transform"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
          (mt/with-temp [:model/Transform {transform-id :id} {:name   "test transform"
                                                              :source {:type :query :query query}
                                                              :target {:database (mt/id) :type "table" :name "out"}}]
            (replacement.field-refs/upgrade-field-refs! [:transform transform-id])
            (mt/with-model-cleanup [:model/Dependency]
              (events/publish-event! :event/transform-create {:changes [{:object (t2/select-one :model/Transform :id transform-id)}]
                                                              :user-id (mt/user->id :rasta)})
              (deps.test/synchronously-run-dependency-job!)
              (is (t2/exists? :model/Dependency
                              :from_entity_type :transform :from_entity_id transform-id
                              :to_entity_type :table :to_entity_id (mt/id :orders)))
              (replacement.source-swap/swap-source! [:transform transform-id]
                                                    [:table (mt/id :orders)]
                                                    [:table (mt/id :reviews)])
              (deps.test/synchronously-run-dependency-job!)
              (is (not (t2/exists? :model/Dependency
                                   :from_entity_type :transform :from_entity_id transform-id
                                   :to_entity_type :table :to_entity_id (mt/id :orders)))
                  "Dependency on orders should be gone")
              (is (t2/exists? :model/Dependency
                              :from_entity_type :transform :from_entity_id transform-id
                              :to_entity_type :table :to_entity_id (mt/id :reviews))
                  "Dependency on reviews should exist"))))))))

(deftest card-swap-source!-no-change-preserves-state-test
  (testing "swap-source! should not modify the card when the source is not in the query"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query query
                                                    :table_id      (mt/id :orders)}]
            (replacement.field-refs/upgrade-field-refs! [:card card-id])
            (let [card-before (t2/select-one :model/Card :id card-id)]
              ;; Swap a source that doesn't appear in this query
              (replacement.source-swap/swap-source! [:card card-id]
                                                    [:table (mt/id :people)]
                                                    [:table (mt/id :reviews)])
              (let [card-after (t2/select-one :model/Card :id card-id)]
                (is (= (:dataset_query card-before) (:dataset_query card-after))
                    "Query should not change")
                (is (= (:table_id card-before) (:table_id card-after))
                    "table_id should not change")))))))))

(deftest card-swap-source!-mbql-query-does-not-preserve-result-metadata-test
  (testing "swap-source! should not force-preserve old result_metadata for MBQL queries (only for native)"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp              (mt/metadata-provider)
              mbql-query      (lib/query mp (lib.metadata/table mp (mt/id :orders)))
              result-metadata [{:name "FAKE_COLUMN" :base_type :type/Integer}]]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query   mbql-query
                                                    :table_id        (mt/id :orders)
                                                    :result_metadata result-metadata}]
            (replacement.field-refs/upgrade-field-refs! [:card card-id])
            (replacement.source-swap/swap-source! [:card card-id]
                                                  [:table (mt/id :orders)]
                                                  [:table (mt/id :reviews)])
            ;; For MBQL queries, result_metadata should NOT be the old stale value
            ;; because :verified-result-metadata? is NOT set, so model hooks recalculate it
            (let [card (t2/select-one :model/Card :id card-id)]
              (is (not= result-metadata (:result_metadata card))
                  "Old result_metadata should not be force-preserved for MBQL queries"))))))))

(deftest dashcard-swap-source!-no-change-preserves-state-test
  (testing "dashcard-swap-source! should not update when parameter-mappings and viz-settings don't change"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (lib/query mp (lib.metadata/table mp (mt/id :orders)))]
          (mt/with-temp [:model/Card          {card-id :id}      {:dataset_query query}
                         :model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id}
                         {:dashboard_id       dashboard-id
                          :card_id            card-id
                          :parameter_mappings []}]
            (let [dashcard-before (t2/select-one :model/DashboardCard :id dashcard-id)]
              ;; Swap from a source that doesn't affect dashcard params
              (replacement.source-swap/swap-source! [:dashboard dashboard-id]
                                                    [:table (mt/id :people)]
                                                    [:table (mt/id :reviews)])
              (let [dashcard-after (t2/select-one :model/DashboardCard :id dashcard-id)]
                (is (= (:parameter_mappings dashcard-before) (:parameter_mappings dashcard-after)))
                (is (= (:visualization_settings dashcard-before) (:visualization_settings dashcard-after)))))))))))

(deftest dashboard-swap-source!-parameter-mappings-change-correctly-test
  (testing "dashcard-swap-source! correctly compares and updates parameter_mappings"
    (mt/with-premium-features #{:dependencies}
      (mt/with-test-user :rasta
        (let [mp    (mt/metadata-provider)
              query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        (lib/breakout (lib.metadata/field mp (mt/id :orders :id))))]
          (mt/with-temp [:model/Card          {old-card-id :id}  {:dataset_query query}
                         :model/Card          {new-card-id :id}  {:dataset_query query}
                         :model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id}
                         {:dashboard_id       dashboard-id
                          :card_id            old-card-id
                          :parameter_mappings [{:parameter_id "my-param"
                                                :card_id      old-card-id
                                                :target       [:dimension
                                                               [:field "ID" {:base-type :type/Integer}]]}]}]
            (let [original-pm (:parameter_mappings (t2/select-one :model/DashboardCard :id dashcard-id))]
              (replacement.source-swap/swap-source! [:dashboard dashboard-id]
                                                    [:card old-card-id]
                                                    [:card new-card-id])
              ;; The parameter_mappings should be updated (walked through)
              (let [updated-pm (:parameter_mappings (t2/select-one :model/DashboardCard :id dashcard-id))]
                (is (not= original-pm updated-pm)
                    "parameter_mappings should have been updated")))))))))
