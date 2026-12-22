(ns ^:mb/driver-tests metabase.actions.models-drivers-test
  "The tests from [[metabase.actions.models-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.actions.models-drivers-test]}}}}}}
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [metabase.actions.models :as action]
   [metabase.actions.schema :as actions.schema]
   [metabase.driver :as driver]
   [metabase.driver.mysql :as mysql]
   [metabase.lib.core :as lib]
   [metabase.queries.models.card :as queries.card]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest hydrate-query-action-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [{:keys [model-id action-id] :as _context} {:type :query}]
        (is (partial= {:id action-id
                       :name "Query Example"
                       :model_id model-id
                       :database_id (mt/id)
                       :parameters [{:id "id" :type :number}]}
                      (action/select-action :id action-id)))))))

(deftest hydrate-implicit-action-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-test-data-and-actions-enabled
      (let [query (mt/mbql-query categories)]
        (testing "Implicit actions parameters and visualization_settings should be hydrated from the query"
          (mt/with-actions [_model {:type            :model
                                    :dataset_query   query
                                    :result_metadata (assoc-in (vec (qp.preprocess/query->expected-cols (mt/mbql-query categories)))
                                                               [1 :display_name] "Display Name")}
                            {:keys [action-id] :as _context} {:type :implicit}]
            (is (=? {:id                     action-id
                     :name                   "Update Example"
                     :database_id            (mt/id)
                     :parameters             [{:type         :number
                                               :id           "id"
                                               :display-name "ID"}
                                              {:type         :text
                                               :id           "name"
                                               :display-name "Display Name"}]
                     :visualization_settings {:fields {"id"   {:description  nil
                                                               :placeholder  "ID"
                                                               :title        "ID"
                                                               :hidden       false
                                                               :id           "id"
                                                               :display_name "ID"
                                                               :inputType    :number
                                                               :base_type    #(isa? % :type/Integer)
                                                               :fieldType    :number
                                                               :required     true
                                                               :order        0}
                                                       "name" {:description  nil
                                                               :placeholder  "Name"
                                                               :title        "Name"
                                                               :hidden       false
                                                               :id           "name"
                                                               :display_name "Name"
                                                               :inputType    :string
                                                               :base_type    :type/Text
                                                               :fieldType    :string
                                                               :required     true
                                                               :order        1}}}}
                    (action/select-action :id action-id)))))))))

(deftest hydrate-implicit-action-test-1a
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-test-data-and-actions-enabled
      (let [query (mt/mbql-query categories)]
        (testing "for implicit actions visualization_settings.fields, "
          (mt/with-actions [_model {:type            :model
                                    :dataset_query   query
                                    :result_metadata (qp.preprocess/query->expected-cols (mt/mbql-query categories))}
                            {:keys [action-id] :as _context} {:type :implicit
                                                              :visualization_settings {:fields {"doesnt_exist" {:id     "doesnt_exist"
                                                                                                                :hidden false}
                                                                                                "id"           {:id     "id"
                                                                                                                :hidden true}}}}]
            (let [field-settings (get-in (action/select-action :id action-id) [:visualization_settings :fields])]
              (testing "an existing entry should not update if there's a matching parameter"
                (is (=? {:id     "id"
                         :hidden true}
                        (get field-settings "id"))))
              (testing "an existing entry should be deleted if there's not a matching parameter"
                (is (not (contains? field-settings "doesnt_exist"))))
              (testing "a entry with defaults should be created if there is a new matching parameter"
                (is (=? {:id "name"
                         :hidden false}
                        (get field-settings "name")))))))))))

(deftest hydrate-implicit-action-test-2
  (testing "Implicit actions do not map parameters to json fields (parents or nested)"
    (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom :nested-field-columns)
      (mt/dataset json
        ;; maria does not support nested json. It just sees a text column named json_bit
        (when-not (and (= driver/*driver* :mysql)
                       (mysql/mariadb? (mt/db)))
          (mt/with-actions-enabled
            (mt/with-actions [{model-id :id} {:type :model
                                              :dataset_query
                                              (mt/mbql-query json {:limit 2})}
                              {action-id :action-id} {:type :implicit}]
              (let [non-json-fields #{"id" "bloop"}
                    model-columns   (set/union
                                     non-json-fields
                                     #{"json_bit"
                                       "json_bit → 1234" "json_bit → 1234123412314"
                                       "json_bit → boop" "json_bit → doop" "json_bit → genres"
                                       "json_bit → noop" "json_bit → published" "json_bit → title"
                                       "json_bit → zoop"})]
                (is (= model-columns (t2/select-one-fn (comp set
                                                             (partial map :name)
                                                             :result_metadata)
                                                       :model/Card :id model-id)))
                (is (= #{"id" "bloop"}
                       (->> (action/select-action :id action-id)
                            :parameters (map :id) set)))))))))))

(deftest hydrate-implicit-action-test-3
  (testing "Implicit actions do not map parameters to binary fields, the same way JSON fields are excluded"
    (mt/test-driver :postgres
      (mt/dataset (mt/dataset-definition
                   "binary-field-dataset"
                   [["binary_table"
                     [{:field-name "name", :base-type :type/Text}
                      {:field-name "bytea_col", :base-type {:native "bytea"}, :effective-type :type/*}]
                     [["Row One" (byte-array [0 1])]
                      ["Row Two" (byte-array [2 3])]]]])
        (mt/with-actions-enabled
          (mt/with-actions [_ {:type :model :dataset_query (mt/mbql-query binary_table)}
                            {action-id :action-id} {:type :implicit}]
            (let [parameter-ids (->> (action/select-action :id action-id) :parameters (map :id) set)]
              (testing "the non-binary column is still a valid parameter"
                (is (contains? parameter-ids "name")))
              (testing "the binary column is excluded"
                (is (not (contains? parameter-ids "bytea_col")))))))))))

(deftest hydrate-creator-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [{:keys [model-id action-id] :as _context} {}]
        (is (partial= {:id action-id
                       :name "Query Example"
                       :model_id model-id
                       :creator_id (mt/user->id :crowberto)
                       :creator {:common_name "Crowberto Corv"}
                       :parameters [{:id "id" :type :number}]}
                      (t2/hydrate (action/select-action :id action-id) :creator)))))))

(deftest hydrate-model-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [{:keys [model-id action-id] :as _context} {}]
        (let [action (t2/hydrate (action/select-action :id action-id) :model)]
          (is (some? (:model action)))
          (is (= (:id (:model action)) model-id)))))))

(deftest dashcard-deletion-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-enabled
      (testing "Dashcards are deleted after actions are archived"
        (mt/with-actions [{:keys [action-id]} {}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:action_id action-id
                                                                 :dashboard_id dashboard-id}]
            (is (= 1 (t2/count :model/DashboardCard :id dashcard-id)))
            (action/update-action! action-id, {:archived true} nil)
            (is (zero? (t2/count :model/DashboardCard :id dashcard-id)))))))))

(deftest dashcard-deletion-test-2
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-enabled
      (testing "Dashcards are deleted after actions are deleted entirely"
        (mt/with-actions [{:keys [action-id]} {}]
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:action_id action-id
                                                                 :dashboard_id dashboard-id}]
            (is (= 1 (t2/count :model/DashboardCard :id dashcard-id)))
            (t2/delete! :model/Action :id action-id)
            (is (zero? (t2/count :model/DashboardCard :id dashcard-id)))))))))

(deftest create-update-select-implicit-action-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-enabled
      (mt/with-actions [{:keys [action-id]} {:type :implicit
                                             :kind "row/create"}]
        (testing "Insert new action"
          (let [action        (action/select-action :id action-id)
                new-id        (:id (first (action/create-actions! [(dissoc action :id :made_public_by_id :public_uuid :entity_id)])))
                cloned-action (action/select-action :id new-id)]
            (is (partial= {:kind :row/create} cloned-action))))
        (testing "Update action"
          (action/update-action! action-id {:name "New name" :kind :row/update} nil)
          (is (partial= {:name "New name"
                         :kind :row/update}
                        (action/select-action :id action-id))))))))

(deftest query-action-without-model-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (testing "a query action can be inserted and updated without a model, and keeps its own collection"
      (mt/with-temp [:model/Collection {coll-id :id} {:namespace "data-actions"}]
        (mt/with-model-cleanup [:model/Action]
          (let [insert!   (fn [collection-id]
                            (:id (first (action/create-actions! [(lib/normalize ::actions.schema/action.create
                                                                                {:type          :query
                                                                                 :name          "No model"
                                                                                 :collection_id collection-id
                                                                                 :database_id   (mt/id)
                                                                                 :dataset_query (mt/native-query {:query "update categories set name = 'x' where id = 1"})})]))))
                action-id (insert! coll-id)]
            (is (=? {:model_id nil :collection_id coll-id :database_id (mt/id)}
                    (action/select-action :id action-id)))
            (action/update-action! action-id {:name "Renamed"} nil)
            (is (=? {:name "Renamed" :model_id nil :collection_id coll-id}
                    (action/select-action :id action-id)))))))))

(deftest implicit-action-requires-table-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (testing "an implicit action cannot be inserted without a model or a table"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"An implicit action needs a table"
                            (:id (first (action/create-actions! [{:type :implicit :name "No table" :kind :row/create}]))))))
    (testing "an implicit action without a model writes to the table it was made for"
      (mt/with-actions-test-data
        (mt/with-model-cleanup [:model/Action]
          (let [action-id (:id (first (action/create-actions! [{:type :implicit :name "Table" :kind :row/create :table_id (mt/id :categories)}])))]
            (is (=? {:model_id    nil
                     :table_id    (mt/id :categories)
                     :database_id (mt/id)
                     :parameters  [{:id "name"}]}
                    (action/select-action :id action-id)))))))
    (testing "an implicit action detached from its model needs a table"
      (mt/with-actions-enabled
        (mt/with-actions [{:keys [action-id]} {:type :implicit :kind "row/create"}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"An implicit action needs a table"
                                (action/update-action! action-id {:model_id nil} nil)))
          (action/update-action! action-id {:model_id nil :table_id (mt/id :categories)} nil)
          (is (=? {:model_id nil :table_id (mt/id :categories)}
                  (action/select-action :id action-id))))))
    (testing "an import detaches an implicit action from its model before it writes the table"
      (mt/with-actions-enabled
        (mt/with-actions [{:keys [action-id]} {:type :implicit :kind "row/create"}]
          (action/update-actions! [{:id action-id :model_id nil}] {:writer :import})
          (is (nil? (t2/select-one-fn :model_id :model/Action :id action-id))))))))

(deftest switching-to-implicit-checks-the-model-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-enabled
      (testing "a query action cannot become implicit when its card is a question"
        (mt/with-temp [:model/Card {question-id :id} {:type :question :dataset_query (mt/mbql-query categories)}]
          (mt/with-model-cleanup [:model/Action]
            (let [action-id (:id (first (action/create-actions! [(lib/normalize ::actions.schema/action.create
                                                                                {:type          :query
                                                                                 :name          "On a question"
                                                                                 :model_id      question-id
                                                                                 :dataset_query (mt/native-query {:query "update categories set name = 'x' where id = 1"})})])))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Actions must be made with models, not cards"
                                    (action/update-action! action-id {:type :implicit :kind :row/update} nil)))))))
      (testing "a query action cannot become implicit when its model has clauses"
        (mt/with-actions [_                   {:type :model :dataset_query (mt/mbql-query categories {:limit 1})}
                          {:keys [action-id]} {:type :query}]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not supported for models with clauses"
                                (action/update-action! action-id {:type :implicit :kind :row/update} nil))))))))

(deftest model-to-saved-question-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-enabled
      (testing "Non-implicit actions and their dashboard buttons are deleted if their model is converted to a saved question"
        (mt/with-actions [{:keys [action-id model-id]} {:type :query}]
          (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id}  {:action_id action-id :dashboard_id dashboard-id}]
            (is (false? (t2/select-one-fn :archived :model/Action :id action-id)))
            (queries.card/update-cards! [{:id model-id :type :question}])
            (is (not (t2/exists? :model/Action :id action-id)))
            (is (not (t2/exists? :model/DashboardCard :id dashcard-id))))))
      (testing "Implicit actions are deleted if their model is converted to a saved question"
        (mt/with-actions [{:keys [action-id model-id]} {:type :implicit}]
          (is (false? (t2/select-one-fn :archived :model/Action :id action-id)))
          (queries.card/update-cards! [{:id model-id :type :question}])
          (is (false? (t2/exists? :model/Action :id action-id))))))))

(deftest model-to-saved-question-test-2
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-enabled
      ;; Ngoc: I know this seems like a silly test but we actually made a mistake
      ;; in the pre-update because `nil` is considered falsy. So have this test
      ;; here to make sure we don't made that mistake again
      (testing "Don't archive actions if updates a model dataset_query"
        (mt/with-actions [{:keys [action-id model-id]} {}]
          (is (false? (t2/select-one-fn :archived :model/Action :id action-id)))
          (t2/update! :model/Card :id model-id {:dataset_query (mt/mbql-query users {:limit 1})})
          (is (false? (t2/select-one-fn :archived :model/Action :id action-id))))))))

(deftest exclude-auto-increment-fields-for-create-implicit-actions-test
  (mt/test-drivers (mt/normal-drivers-with-feature :actions/custom)
    (mt/with-actions-enabled
      (doseq [kind [:row/create :row/update :row/delete]]
        (testing (format "for implicit action with kind=%s we should %s include auto incremented fields"
                         kind (if (= :row/create kind) "not" ""))
          (mt/with-actions [{:keys [action-id]} {:type :implicit
                                                 :kind kind}]
            (let [parameters (:parameters (action/select-action :id action-id))
                  id-parameter (first (filter #(= "id" (:id %)) parameters))]
              (if (= kind :row/create)
                (is (nil? id-parameter))
                (is (some? id-parameter))))))))))
