(ns metabase.parameters.params-test
  "Tests for the utility functions for dealing with parameters in `metabase.parameters.params`."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.parameters.params-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.parameters.params :as params]
   [metabase.public-sharing-rest.api-test :as public-test]
   [metabase.query-processor :as qp]
   [metabase.query-processor.card :as qp.card]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(deftest hydrate-name-field-test
  (testing "make sure that we can hydrate the `name_field` property for PK Fields"
    (is (= {:name          "ID"
            :table_id      (mt/id :venues)
            :semantic_type :type/PK
            :name_field    {:id                 (mt/id :venues :name)
                            :table_id           (mt/id :venues)
                            :name               "NAME"
                            :display_name       "Name"
                            :base_type          :type/Text
                            :effective_type     :type/Text
                            :semantic_type      :type/Name
                            :has_field_values   :list
                            :fk_target_field_id nil
                            :settings           nil}}
           (-> (t2/select-one [:model/Field :name :table_id :semantic_type], :id (mt/id :venues :id))
               (t2/hydrate :name_field)
               mt/derecordize))))
  (testing "make sure it works for multiple fields efficiently. Should only require one DB call to hydrate many Fields"
    (let [venues-fields (sort-by #(not= :type/PK (:semantic_type %)) (t2/select :model/Field :table_id (mt/id :venues)))
          counted       (fn [n]
                          (t2/with-call-count [call-count]
                            (t2/hydrate (take n venues-fields) :name_field)
                            (call-count)))]
      (counted 1)
      (is (= (counted 2) (counted 6)))))
  (testing "It shouldn't hydrate for Fields that aren't PKs"
    (is (= {:name          "PRICE"
            :table_id      (mt/id :venues)
            :semantic_type :type/Category
            :name_field    nil}
           (-> (t2/select-one [:model/Field :name :table_id :semantic_type], :id (mt/id :venues :price))
               (t2/hydrate :name_field)
               mt/derecordize))))
  (testing "Or if it *is* a PK, but no name Field is available for that Table, it shouldn't hydrate"
    (is (= {:name          "ID"
            :table_id      (mt/id :checkins)
            :semantic_type :type/PK
            :name_field    nil}
           (-> (t2/select-one [:model/Field :name :table_id :semantic_type], :id (mt/id :checkins :id))
               (t2/hydrate :name_field)
               mt/derecordize))))
  (testing "Inactive Entity Name fields should not be hydrated (#65207)"
    (let [name-field-id (mt/id :venues :name)]
      (try
        (t2/update! :model/Field :id name-field-id {:active false})
        (is (= {:name          "ID"
                :table_id      (mt/id :venues)
                :semantic_type :type/PK
                :name_field    nil}
               (-> (t2/select-one [:model/Field :name :table_id :semantic_type], :id (mt/id :venues :id))
                   (t2/hydrate :name_field)
                   mt/derecordize)))
        (finally
          (t2/update! :model/Field :id name-field-id {:active true}))))))

;;; -------------------------------------------------- param_fields --------------------------------------------------

(deftest ^:parallel remove-param-fields-non-public-columns-test
  (testing "nested :name_field, :target (and its :name_field), and :dimensions :human_readable_field are sanitized too, nils dropped"
    (let [public-field  (zipmap params/param-field-columns (repeat :public))
          private-field (assoc public-field :fingerprint :secret, :description :secret, :table :secret)]
      (is (= {:param_fields {"p1" [(assoc public-field
                                          :name_field public-field
                                          :target     (assoc public-field :name_field public-field)
                                          :dimensions [{:id 1, :human_readable_field public-field}])]
                             "p2" [(assoc public-field :dimensions [])]}}
             (params/remove-param-fields-non-public-columns
              {:param_fields {"p1" [(assoc private-field
                                           :name_field private-field
                                           :target     (assoc private-field :name_field private-field)
                                           :dimensions [{:id 1, :human_readable_field private-field}])]
                              "p2" [(assoc private-field :name_field nil, :target nil, :dimensions [])]}}))))))

(deftest ^:parallel hydrate-param-fields-for-card-test
  (testing "check that we can hydrate param_fields for a Card"
    (mt/with-temp [:model/Card card {:dataset_query
                                     {:database (mt/id)
                                      :type     :native
                                      :native   {:query         "SELECT COUNT(*) FROM VENUES WHERE {{x}}"
                                                 :template-tags {"name" {:name         "name"
                                                                         :display_name "Name"
                                                                         :id           "aaaaaaaa"
                                                                         :type         :dimension
                                                                         :field-id     (mt/id :venues :id)}}}}}]
      (is (= {"aaaaaaaa" [{:id                 (mt/id :venues :id)
                           :table_id           (mt/id :venues)
                           :display_name       "ID"
                           :name               "ID"
                           :base_type          :type/BigInteger
                           :effective_type     :type/BigInteger
                           :semantic_type      :type/PK
                           :has_field_values   :none
                           :fk_target_field_id nil
                           :settings           nil
                           :target nil
                           :name_field         {:id                (mt/id :venues :name)
                                                :table_id          (mt/id :venues)
                                                :display_name      "Name"
                                                :name              "NAME"
                                                :base_type         :type/Text
                                                :effective_type    :type/Text
                                                :semantic_type     :type/Name
                                                :has_field_values  :list
                                                :fk_target_field_id nil
                                                :settings          nil}
                           :dimensions         []}]}
             (-> (t2/hydrate card :param_fields)
                 :param_fields
                 mt/derecordize))))))

(deftest hydrate-param-fields-for-dashboard-test
  (testing "check that we can hydrate param_fields for a Dashboard"
    (public-test/with-sharing-enabled-and-temp-dashcard-referencing! :venues :id [dashboard]
      (is (=? {public-test/parameter-id [{:id                 (mt/id :venues :id)
                                          :table_id           (mt/id :venues)
                                          :display_name       "ID"
                                          :name               "ID"
                                          :base_type          :type/BigInteger
                                          :semantic_type      :type/PK
                                          :has_field_values   :none
                                          :fk_target_field_id nil
                                          :target             nil
                                          :name_field         {:id                (mt/id :venues :name)
                                                               :table_id          (mt/id :venues)
                                                               :display_name      "Name"
                                                               :name              "NAME"
                                                               :base_type         :type/Text
                                                               :effective_type    :type/Text
                                                               :semantic_type     :type/Name
                                                               :has_field_values  :list
                                                               :fk_target_field_id nil
                                                               :settings          nil}
                                          :dimensions         []}]}
              (-> (t2/hydrate dashboard :param_fields)
                  :param_fields
                  mt/derecordize))))))

(deftest hydrate-param-fields-for-dashboard-test-2
  (testing "should ignore invalid parameter mappings"
    (mt/with-temporary-setting-values [enable-public-sharing true]
      (mt/with-temp [:model/Dashboard    dashboard  {:parameters [{:id "p1" :type :number/=}
                                                                  {:id "p2" :type :number/=}
                                                                  {:id "p3" :type :number/=}
                                                                  {:id "p4" :type :number/=}
                                                                  {:id "p5" :type :string/=}
                                                                  {:id "p6" :type :string/=}
                                                                  {:id "p7" :type :number/=}]}
                     :model/Card          card      {:dataset_query (mt/mbql-query products {:aggregation [[:count]]
                                                                                             :breakout    [$category]})}
                     :model/DashboardCard _dashcard {:dashboard_id       (u/the-id dashboard)
                                                     :card_id            (u/the-id card)
                                                     :parameter_mappings [;; p1 - no :stage-number, -1 is implied, id-based ref
                                                                          {:card_id (u/the-id card)
                                                                           :parameter_id "p1"
                                                                           :target  [:dimension
                                                                                     [:field (mt/id :products :id) nil]]}
                                                                          ;; p2 - no :stage-number, -1 is implied, name-based ref
                                                                          {:card_id (u/the-id card)
                                                                           :parameter_id "p2"
                                                                           :target  [:dimension
                                                                                     [:field "ID" {:base-type :type/BigInteger}]]}
                                                                          ;; p3 - explicit :stage-number, id-based ref
                                                                          {:card_id (u/the-id card)
                                                                           :parameter_id "p3"
                                                                           :target  [:dimension
                                                                                     [:field (mt/id :products :id) nil]
                                                                                     {:stage-number 0}]}
                                                                          ;; p4 - explicit :stage-number, name-based ref
                                                                          {:card_id (u/the-id card)
                                                                           :parameter_id "p4"
                                                                           :target  [:dimension
                                                                                     [:field "ID" {:base-type :type/BigInteger}]
                                                                                     {:stage-number 0}]}
                                                                          ;; p5 - explicit :stage-number, post-aggregation stage
                                                                          {:card_id (u/the-id card)
                                                                           :parameter_id "p5"
                                                                           :target  [:dimension
                                                                                     [:field "CATEGORY" {:base-type :type/Text}]
                                                                                     {:stage-number 1}]}
                                                                          ;; p6 - explicit :stage-number, not existing stage
                                                                          {:card_id (u/the-id card)
                                                                           :parameter_id "p6"
                                                                           :target  [:dimension
                                                                                     [:field "CATEGORY" {:base-type :type/Text}]
                                                                                     {:stage-number 2}]}]}]
        (let [param-fields (lib-be/with-metadata-provider-cache
                             (-> (t2/hydrate dashboard :param_fields) :param_fields))]
          (is (=? {"p1" [{:id (mt/id :products :id)}]
                   "p2" [{:id (mt/id :products :id)}]
                   "p3" [{:id (mt/id :products :id)}]
                   "p4" [{:id (mt/id :products :id)}]
                   "p5" [{:id (mt/id :products :category)}]}
                  param-fields))
          ;; invalid :stage-number
          (is (not (contains? param-fields "p6")))
          ;; no mapping
          (is (not (contains? param-fields "p7"))))))))

(deftest ^:parallel card->template-tag-test
  (let [card {:dataset_query (lib-be/normalize-query
                              (mt/native-query {:query         "SELECT *"
                                                :template-tags {"id"   {:name         "id"
                                                                        :display-name "ID"
                                                                        :id           "11111111"
                                                                        :type         :dimension
                                                                        :widget-type  :number
                                                                        :field-id     (mt/id :venues :id)}
                                                                "name" {:name         "name"
                                                                        :display-name "Name"
                                                                        :id           "aaaaaaaa"
                                                                        :type         :dimension
                                                                        :widget-type  :number
                                                                        :dimension    [:field "name" {:base-type :type/Text}]}}}))}]
    (testing "card->template-tag-param-id->field-ids"
      (is (= {"11111111" #{(mt/id :venues :id)}}
             (#'params/card->template-tag-id->field-ids card))))
    (testing "card->template-tag-field-ids"
      (is (= #{(mt/id :venues :id)}
             (params/card->template-tag-field-ids card))))))

(deftest ^:parallel duplicate-column-names-test
  (testing "columns with duplicated names get mapped correctly to parameters"
    (testing "native queries"
      (let [card {:dataset_query (lib-be/normalize-query
                                  (mt/native-query {:query "SELECT *"
                                                    :template-tags
                                                    {"tag1" {:name         "tag1"
                                                             :display-name "Tag 1"
                                                             :id           "11111111"
                                                             :type         :dimension
                                                             :widget-type  :number
                                                             :field-id     (mt/id :orders :id)}
                                                     "tag2" {:name         "tag2"
                                                             :display-name "Tag 2"
                                                             :id           "aaaaaaaa"
                                                             :type         :dimension
                                                             :widget-type  :number
                                                             :field-id     (mt/id :products :id)}}}))}]
        (testing "card->template-tag-param-id->field-ids"
          (is (= {"11111111" #{(mt/id :orders :id)}
                  "aaaaaaaa" #{(mt/id :products :id)}}
                 (#'params/card->template-tag-id->field-ids card))))
        (testing "card->template-tag-field-ids"
          (is (= #{(mt/id :orders :id)
                   (mt/id :products :id)}
                 (params/card->template-tag-field-ids card))))))))

(deftest ^:parallel dashcards->param-id->field-ids-direct-target-test
  (let [field-id (meta/id :orders :id)
        card     {:id            1
                  :type          :question
                  :dataset_query (lib/query meta/metadata-provider (meta/table-metadata :orders))}]
    (is (= {"direct" #{field-id}}
           (params/dashcards->param-id->field-ids*
            [{:id 1
              :card card
              :parameter_mappings [{:parameter_id "direct" :card_id 1 :target [:dimension [:field field-id nil]]}]}
             {:id 2}]))))
  (testing "A legacy target resolves without a card"
    (let [field-id (meta/id :orders :id)]
      (is (= field-id (params/param-target->field-id ["dimension" ["field-id" field-id]] nil))))))

(deftest ^:parallel dashcards->param-id->field-ids-template-tag-target-test
  (let [primary-field-id (meta/id :orders :id)
        series-field-id  (meta/id :orders :user-id)
        native-card      (fn [card-id field-id]
                           {:id            card-id
                            :type          :question
                            :dataset_query (-> (lib/native-query meta/metadata-provider
                                                                 "SELECT * FROM ORDERS WHERE {{x}}")
                                               (lib/with-template-tags
                                                 {"x" {:id "x", :name "x", :display-name "X", :type :dimension
                                                       :field-id field-id, :widget-type :id}}))})
        target           [:dimension [:template-tag "x"]]]
    (is (= {"primary"   #{primary-field-id}
            "series"    #{series-field-id}
            "implicit"  #{primary-field-id}
            "unmatched" #{primary-field-id}}
           (params/dashcards->param-id->field-ids*
            [{:id 1
              :card (native-card 1 primary-field-id)
              :series [(native-card 2 series-field-id)]
              :parameter_mappings [{:parameter_id "primary" :card_id 1 :target target}
                                   {:parameter_id "series" :card_id 2 :target target}
                                   {:parameter_id "implicit" :target target}
                                   {:parameter_id "unmatched" :card_id 3 :target target}
                                   {:parameter_id "missing" :target [:dimension [:template-tag "missing"]]}]}])))))

(deftest ^:parallel dashcards->param-field-ids-bulk-loads-metadata-test
  (testing "name-based parameter targets are resolved via filterable-columns, whose metadata is bulk-loaded across all
            the dashboard's cards up front instead of one card at a time (no N+1)"
    (mt/dataset test-data
      (let [mp             (mt/metadata-provider)
            orders-query   (lib/query mp (lib.metadata/table mp (mt/id :orders)))
            products-query (lib/query mp (lib.metadata/table mp (mt/id :products)))]
        (mt/with-temp
          [:model/Card          src1 {:database_id     (mt/id) :table_id (mt/id :orders)
                                      :dataset_query   orders-query
                                      :result_metadata (lib/returned-columns orders-query)}
           :model/Card          agg1 {:database_id   (mt/id)
                                      :dataset_query {:database (mt/id) :type :query
                                                      :query    {:source-table (str "card__" (:id src1)) :aggregation [[:count]]}}}
           :model/Card          src2 {:database_id     (mt/id) :table_id (mt/id :products)
                                      :dataset_query   products-query
                                      :result_metadata (lib/returned-columns products-query)}
           :model/Card          agg2 {:database_id   (mt/id)
                                      :dataset_query {:database (mt/id) :type :query
                                                      :query    {:source-table (str "card__" (:id src2)) :aggregation [[:count]]}}}
           :model/Dashboard     {dash-id :id} {}
           :model/DashboardCard dc1 {:dashboard_id dash-id :card_id (:id agg1)
                                     :parameter_mappings [{:parameter_id "p1" :card_id (:id agg1)
                                                           :target [:dimension [:field "PRODUCT_ID" {:base-type :type/Integer}]]}]}
           :model/DashboardCard dc2 {:dashboard_id dash-id :card_id (:id agg2)
                                     :parameter_mappings [{:parameter_id "p2" :card_id (:id agg2)
                                                           :target [:dimension [:field "CATEGORY" {:base-type :type/Text}]]}]}]
          ;; Each is a single set load, so this count is constant in the number of cards -- it must NOT grow with more
          ;; dashcards/Cards/Tables (that would be the N+1 this preloading exists to prevent).
          ;; - one bulk fetch of the source Cards
          ;; - one bulk fetch of those Cards' result-metadata Fields
          ;; - one bulk fetch of those Fields' FK targets
          ;; - one bulk fetch of the FK-target Tables
          ;; - one bulk fetch of those Tables' columns
          (let [dashcards (-> (t2/select :model/DashboardCard :id [:in [(:id dc1) (:id dc2)]])
                              (t2/hydrate :card :series))
                counted   (fn [dashcards]
                            (lib-be/with-metadata-provider-cache
                              (t2/with-call-count [call-count]
                                (params/dashcards->param-field-ids dashcards)
                                (call-count))))]
            (counted (take 1 dashcards))
            (is (= (counted (take 1 dashcards)) (counted dashcards)))))))))

(deftest ^:parallel invalid-parameters-errors-are-humanized-test
  (testing "`:errors` are client-facing, so they are humanized messages rather than Malli explanations"
    (doseq [[thunk desc] [[#(params/assert-valid-parameters {:parameters [{:id 1}]})
                           "parameters"]
                          [#(params/assert-valid-parameter-mappings {:parameter_mappings [{:card_id "x"}]})
                           "parameter mappings"]]]
      (testing desc
        (let [errors (:errors (try (thunk) (catch clojure.lang.ExceptionInfo e (ex-data e))))]
          (is (some? errors))
          (is (not-any? #(and (map? %) (contains? % :schema)) (tree-seq coll? seq errors))))))))

(deftest dashboard-param-fields-statements-do-not-grow-with-dashboards-test
  (let [mp         (mt/metadata-provider)
        parameters [{:id "p1" :type :number/= :name "P1" :slug "p1"}]
        mappings   (fn [card-id field-name]
                     [{:card_id      card-id
                       :parameter_id "p1"
                       :target       [:dimension [:field (mt/id :venues field-name) nil]]}])]
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}
                   :model/Dashboard {d1 :id} {:parameters parameters}
                   :model/Dashboard {d2 :id} {:parameters parameters}
                   :model/Dashboard {d3 :id} {:parameters parameters}
                   :model/Dashboard {d4 :id} {:parameters parameters}
                   :model/Dashboard {d5 :id} {:parameters parameters}
                   :model/Dashboard {d6 :id} {:parameters parameters}
                   :model/DashboardCard _ {:dashboard_id d1 :card_id card-id :parameter_mappings (mappings card-id :id)}
                   :model/DashboardCard _ {:dashboard_id d2 :card_id card-id :parameter_mappings (mappings card-id :price)}
                   :model/DashboardCard _ {:dashboard_id d3 :card_id card-id :parameter_mappings (mappings card-id :id)}
                   :model/DashboardCard _ {:dashboard_id d4 :card_id card-id :parameter_mappings (mappings card-id :price)}
                   :model/DashboardCard _ {:dashboard_id d5 :card_id card-id :parameter_mappings (mappings card-id :id)}
                   :model/DashboardCard _ {:dashboard_id d6 :card_id card-id :parameter_mappings (mappings card-id :price)}]
      (let [dashboards (mapv #(t2/select-one :model/Dashboard :id %) [d1 d2 d3 d4 d5 d6])
            hydrate    (fn [n]
                         (lib-be/with-metadata-provider-cache
                           (t2/with-call-count [call-count]
                             (let [hydrated (doall (t2/hydrate (vec (take n dashboards)) :param_fields))]
                               {:statements (call-count)
                                :values     (mapv :param_fields hydrated)}))))]
        (hydrate 1)
        (is (= (:statements (hydrate 2)) (:statements (hydrate 6))))
        (is (= (map #(vector (mt/id :venues %)) [:id :price :id :price :id :price])
               (map #(map :id (get % "p1")) (:values (hydrate 6)))))
        (testing "each dashboard gets the Fields it got alone"
          (is (= (mapv #(#'params/param-field-ids->fields
                         (#'params/dashcards->param-id->field-ids (:dashcards (t2/hydrate % [:dashcards :card :series]))))
                       dashboards)
                 (:values (hydrate 6)))))))))

(deftest dashcard-mapping-targets-expression-test
  (testing "a custom column is an `:expression` only when a filter on it runs, else a `:column` with no Field"
    (let [mp     (mt/metadata-provider)
          price  (lib.metadata/field mp (mt/id :venues :price))
          venues (lib/query mp (lib.metadata/table mp (mt/id :venues)))
          up     (lib/expression venues "Up" (lib/+ price 1))
          later  (-> venues
                     (lib/breakout price)
                     lib/append-stage
                     (lib/expression "Up" (lib/+ 1 1)))]
      (mt/with-temp [:model/Card {source :id}     {:dataset_query up}
                     :model/Card {model :id}      {:dataset_query up :type :model}
                     :model/Card {on-source :id}  {:dataset_query (lib/query mp (lib.metadata/card mp source))}
                     :model/Card {two-stages :id} {:dataset_query later}]
        (doseq [[message card-id column-name stage-number kind]
                [["a custom column of the question"               source     "Up"     nil :expression]
                 ["the same, with its stage"                      source     "Up"     0   :expression]
                 ["a renamed or removed custom column"            source     "Old up" nil :column]
                 ["a custom column of an earlier stage"           source     "Up"     1   :column]
                 ["a custom column of the stage of the target"    two-stages "Up"     1   :expression]
                 ["a custom column of a later stage"              two-stages "Up"     nil :column]
                 ["a custom column of the source question"        on-source  "Up"     nil :column]
                 ["a custom column of a model"                    model      "Up"     nil :expression]
                 ["the results of a model"                        model      "Up"     0   :column]]]
          (testing message
            (let [card   (t2/select-one :model/Card :id card-id)
                  target (cond-> [:dimension [:expression column-name]]
                           stage-number (conj {:stage-number stage-number}))
                  run    #(qp/process-query
                           (qp.card/query-for-card card [{:id "p" :type :number/= :value [2] :target target}] nil nil))]
              (is (=? [{:kind kind :field-id nil :column-name column-name}]
                      (params/dashcard-mapping-targets
                       [[{:id 1 :dashboard_id 1 :card_id card-id :card card :series []}
                         {:parameter_id "p" :card_id card-id :target target}]])))
              (testing "as the query processor finds it"
                (if (= :expression kind)
                  (is (=? {:status :completed} (run)))
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?i)no expression named" (run))))))))))))
