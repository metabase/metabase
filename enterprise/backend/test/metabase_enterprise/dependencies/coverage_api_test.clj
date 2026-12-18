(ns metabase-enterprise.dependencies.coverage-api-test
  "`GET /api/ee/dependencies/graph/coverage`."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu]
   [metabase-enterprise.data-testing.test-util :as dt.tu]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(def ^:private features
  #{:advanced-permissions :data-studio :dependencies :transforms-basic :transforms-testing :hosting})

(defn- orders-join-products
  "An MBQL query of orders joined to products, so that only a user who may query both tables sees a transform of it."
  []
  (let [mp (mt/metadata-provider)]
    (lib/join (lib/query mp (lib.metadata/table mp (mt/id :orders)))
              (lib/join-clause (lib.metadata/table mp (mt/id :products))
                               [(lib/= (lib.metadata/field mp (mt/id :orders :product_id))
                                       (lib.metadata/field mp (mt/id :products :id)))]))))

(defn- do-with-question-on-transform!
  "Call `f` with the ids of a transform of [[orders-join-products]], of its target table and of a question on that
  table, the transform linked to the table as its run links it, and the dependencies computed: the question depends
  on the table, and the table on the transform."
  [f]
  (let [mp (mt/metadata-provider)]
    (mt/with-temp [:model/Table     {table-id :id}     {:db_id  (mt/id)
                                                        :schema "PUBLIC"
                                                        :name   "coverage_target"
                                                        :active true}
                   :model/Transform {transform-id :id} {:name   "Paid orders"
                                                        :source {:type :query :query (orders-join-products)}
                                                        :target {:type   "table"
                                                                 :schema "PUBLIC"
                                                                 :name   "coverage_target"}}
                   :model/Card      {card-id :id}      {:name          "Order totals"
                                                        :type          :question
                                                        :dataset_query (lib/query mp (lib.metadata/table mp table-id))}]
      (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
        (t2/update! :model/Transform :id transform-id {:target_table_id table-id})
        (events/publish-event! :event/transform-run-complete {:object {:transform-id transform-id :table-id table-id}})
        (events/publish-event! :event/card-create {:changes [{:object (t2/select-one :model/Card :id card-id)}]
                                                   :user-id (mt/user->id :crowberto)})
        (deps.test/synchronously-run-dependency-job!)
        (f {:transform-id transform-id :table-id table-id :card-id card-id})))))

(defn- coverage
  [user status entity-type id]
  (mt/user-http-request user :get status "ee/dependencies/graph/coverage" :type entity-type :id id))

(deftest ^:synchronized coverage-test
  (testing "GET /graph/coverage lists each subject behind the entity with its tests, their newest runs and its status"
    (mt/with-premium-features features
      (do-with-question-on-transform!
       (fn [{:keys [transform-id card-id]}]
         (mt/with-temp [:model/Card          {model-id :id}  {:name          "Orders model"
                                                              :type          :model
                                                              :dataset_query (dt.tu/table-query :orders)}
                        :model/Dashboard     {dash-id :id}   {:name "Orders overview"}
                        :model/DashboardCard _               {:dashboard_id dash-id :card_id card-id}
                        :model/DashboardCard _               {:dashboard_id dash-id :card_id model-id}
                        :model/TransformTest {passed-id :id} {:transform_id transform-id :name "keeps paid orders"}
                        :model/TransformTest {failed-id :id} {:transform_id transform-id :name "drops cancelled orders"}
                        :model/TransformTest {unrun-id :id}  {:transform_id transform-id :name "a test never run"}
                        :model/DataTestRun   {passed-run :id} {:test_type :transform :test_id passed-id :status :passed}
                        :model/DataTestRun   {failed-run :id} {:test_type :transform :test_id failed-id :status :failed}
                        :model/CardTest      {card-test-id :id} {:card_id model-id :name "every order" :inputs []
                                                                 :expectations []}
                        :model/DataTestRun   {started-run :id} {:test_type :card
                                                                :test_id   card-test-id
                                                                :status    :started}]
           (deps.test/synchronously-run-dependency-job!)
           (is (=? {:scope    {:type "dashboard" :id dash-id :name "Orders overview"}
                    :summary  {:entities {:total 3 :covered 2 :uncovered 1 :passing 0 :failing 1 :unrun 1}
                               :tests    {:total 4 :passed 1 :failed 1 :error 0 :timeout 0 :started 1 :never-run 1}
                               :by_kind  {:transform {:entities 1 :covered 1 :tests 3}
                                          :model     {:entities 1 :covered 1 :tests 1}
                                          :question  {:entities 1 :covered 0 :tests 0}}}
                    :entities [{:type "transform" :kind "transform" :id transform-id :name "Paid orders"
                                :status "failing" :test_count 3
                                :tests [{:id unrun-id :name "a test never run" :status "never-run"
                                         :last_run_id nil :last_run_at nil}
                                        {:id failed-id :name "drops cancelled orders" :status "failed"
                                         :last_run_id failed-run :last_run_at string?}
                                        {:id passed-id :name "keeps paid orders" :status "passed"
                                         :last_run_id passed-run :last_run_at string?}]}
                               {:type "card" :kind "model" :id model-id :name "Orders model" :status "unrun"
                                :test_count 1
                                :tests [{:id card-test-id :status "started" :last_run_id started-run}]}
                               {:type "card" :kind "question" :id card-id :name "Order totals" :status "uncovered"
                                :test_count 0 :tests []}]}
                   (coverage :crowberto 200 "dashboard" dash-id)))
           (testing "lists the nodes of GET /graph for the same entity, and no other"
             (is (= #{["transform" transform-id] ["card" model-id] ["card" card-id]}
                    (into #{}
                          (keep (fn [{:keys [type id]}]
                                  (when (#{"transform" "card"} type) [type id])))
                          (:nodes (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph"
                                                        :type "dashboard" :id dash-id))))))))))))

(deftest ^:synchronized coverage-data-analyst-test
  (testing "GET /graph/coverage walks the graph as GET /graph does, so a data analyst sees a transform behind a question
           only while they may query every table it reads"
    (mt/with-premium-features features
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (doseq [table [:orders :products]]
            (perms/set-table-permission! (perms/all-users-group) (mt/id table) :perms/view-data :unrestricted)
            (perms/set-table-permission! (perms/all-users-group) (mt/id table) :perms/create-queries :query-builder))
          (do-with-question-on-transform!
           (fn [{:keys [transform-id table-id card-id]}]
             (perms/set-table-permission! (perms/all-users-group) table-id :perms/view-data :unrestricted)
             (perms/set-table-permission! (perms/all-users-group) table-id :perms/create-queries :query-builder)
             (mt/with-temp [:model/TransformTest {test-id :id} {:transform_id transform-id :name "keeps paid orders"}]
               (letfn [(subjects [user]
                         (into #{}
                               (map (juxt :type :id (comp #(map :id %) :tests)))
                               (:entities (coverage user 200 "card" card-id))))]
                 (mt/with-data-analyst-role! (mt/user->id :lucky)
                   (testing "a superuser sees the question and the transform with its test"
                     (is (= #{["card" card-id []] ["transform" transform-id [test-id]]}
                            (subjects :crowberto))))
                   (testing "a data analyst who may query every table the transform reads sees the same"
                     (is (= #{["card" card-id []] ["transform" transform-id [test-id]]}
                            (subjects :lucky))))
                   (testing "a user who is no data analyst has no Data Studio access"
                     (is (= "You don't have permissions to do that." (coverage :rasta 403 "card" card-id))))
                   (testing "a data analyst who may not query one table the transform reads sees only the question"
                     (perms/set-table-permission! (perms/all-users-group) (mt/id :orders) :perms/create-queries :no)
                     (is (= #{["card" card-id []]}
                            (subjects :lucky)))
                     (testing "though GET /graph still shows the transform, which the analyst cannot open"
                       (is (contains? (into #{}
                                            (map (juxt :type :id))
                                            (:nodes (mt/user-http-request :lucky :get 200 "ee/dependencies/graph"
                                                                          :type "card" :id card-id)))
                                      ["transform" transform-id]))
                       (is (= "You don't have permissions to do that."
                              (mt/user-http-request :lucky :get 403 "ee/dependencies/graph"
                                                    :type "transform" :id transform-id)))))))))))))))

(deftest ^:synchronized coverage-actions-test
  (testing "GET /graph/coverage lists a query action with its tests, and no implicit action, which no test can cover"
    (mt/with-premium-features features
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [_                                {:type :model :dataset_query (dt.tu/table-query :categories)}
                          {query-action-id :action-id}     {:name "Rename a category"}
                          {implicit-action-id :action-id}  {:type :implicit :kind "row/update"}]
          (mt/with-temp [:model/ActionTest {test-id :id} {:action_id query-action-id :name "renames the category"}]
            (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
              (deps.test/synchronously-run-dependency-job!)
              (is (=? [{:type "action" :kind "action" :id query-action-id :name "Rename a category" :status "unrun"
                        :tests [{:id test-id :status "never-run"}]}]
                      (:entities (coverage :crowberto 200 "action" query-action-id))))
              (testing "the implicit action's report lists the model it acts on, and no action"
                (is (= [["card" "model"]]
                       (map (juxt :type :kind)
                            (:entities (coverage :crowberto 200 "action" implicit-action-id)))))))))))))

(deftest ^:synchronized coverage-data-app-scope-test
  (testing "GET /graph/coverage names a data app by its id, name and slug"
    (mt/with-premium-features (conj features :data-apps)
      (data-apps.tu/with-published-tables! [(mt/id :venues)]
        (mt/with-temp [:model/Collection {own-collection-id :id} {:namespace :data-apps}
                       :model/DataApp    {app-id :id}            {:slug "birds" :name "Birds" :bundle_path "birds.js"
                                                                  :resource_collection_id own-collection-id}]
          (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
            (deps.test/synchronously-run-dependency-job!)
            (is (= {:type "data-app" :id app-id :name "Birds" :slug "birds"}
                   (:scope (coverage :crowberto 200 "data-app" app-id))))))))))

(deftest coverage-refusals-test
  (mt/with-temp [:model/Card {card-id :id} {}]
    (testing "without the transforms testing feature, a 402"
      (mt/with-premium-features #{:dependencies}
        (is (=? {:message #"(?s).*Transforms Testing.*"}
                (coverage :crowberto 402 "card" card-id)))))
    (mt/with-premium-features features
      (testing "without Data Studio access, a 403"
        (is (= "You don't have permissions to do that." (coverage :rasta 403 "card" card-id))))
      (testing "for an entity that does not exist, a 404"
        (is (= "Not found." (coverage :crowberto 404 "card" Integer/MAX_VALUE)))))))
