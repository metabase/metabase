(ns metabase-enterprise.dependencies.coverage-api-test
  "`GET /api/ee/dependencies/graph/coverage`."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-apps.test-util :as data-apps.tu]
   [metabase-enterprise.data-testing.core :as data-testing]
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
  "An MBQL query of orders joined to products, so that only a user who may query both tables can read a transform of
  it."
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

(deftest ^:synchronized coverage-segment-and-measure-test
  (testing "GET /graph/coverage lists a segment and a measure with their tests and runs"
    (mt/with-premium-features features
      (mt/with-temp [:model/Segment     {segment-id :id :as segment} (dt.tu/segment-on (mt/id :orders) "Big orders")
                     :model/Measure     {measure-id :id :as measure} (assoc (dt.tu/measure-on (mt/id :orders)
                                                                                              "Order count")
                                                                            :table_id (mt/id :orders))
                     :model/SegmentTest {segment-test-id :id}        {:segment_id segment-id :name "keeps big orders"}
                     :model/MeasureTest {measure-test-id :id}        {:measure_id measure-id :name "counts orders"}
                     :model/DataTestRun _                            {:test_type :segment :test_id segment-test-id
                                                                      :status :passed}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (events/publish-event! :event/segment-create {:changes [{:object segment}] :user-id (mt/user->id :crowberto)})
          (events/publish-event! :event/measure-create {:changes [{:object measure}] :user-id (mt/user->id :crowberto)})
          (deps.test/synchronously-run-dependency-job!)
          (is (=? [{:type "segment" :kind "segment" :id segment-id :name "Big orders" :status "passing"
                    :tests [{:id segment-test-id :status "passed"}]}]
                  (:entities (coverage :crowberto 200 "segment" segment-id))))
          (is (=? [{:type "measure" :kind "measure" :id measure-id :name "Order count" :status "unrun"
                    :tests [{:id measure-test-id :status "never-run"}]}]
                  (:entities (coverage :crowberto 200 "measure" measure-id)))))))))

(deftest ^:synchronized coverage-table-scope-name-test
  (testing "the scope of a table, which is no subject, is named by its display name"
    (mt/with-premium-features features
      (is (= {:type "table" :id (mt/id :orders) :name "Orders"}
             (:scope (coverage :crowberto 200 "table" (mt/id :orders))))))))

(deftest ^:synchronized readable-subject-tests-read-checks-each-subject-test
  (testing "`readable-subject-tests`, called on its own, leaves out a subject the user may not read, and its tests"
    (mt/with-premium-features features
      (mt/with-temp-copy-of-db
        (mt/with-no-data-perms-for-all-users!
          (doseq [table [:orders :products]]
            (perms/set-table-permission! (perms/all-users-group) (mt/id table) :perms/view-data :unrestricted)
            (perms/set-table-permission! (perms/all-users-group) (mt/id table) :perms/create-queries :query-builder))
          (do-with-question-on-transform!
           (fn [{:keys [transform-id]}]
             (mt/with-temp [:model/TransformTest {test-id :id} {:transform_id transform-id :name "keeps paid orders"}]
               (let [subject  {:type :transform :kind :transform :id transform-id :name "Paid orders"}
                     test-ids (fn [user]
                                (mt/with-test-user user
                                  (into {}
                                        (map (fn [[k tests]] [k (mapv :id tests)]))
                                        (:tests (data-testing/readable-subject-tests [subject])))))]
                 (mt/with-data-analyst-role! (mt/user->id :lucky)
                   (testing "control: an analyst who may query every table the transform reads gets its test"
                     (is (= {[:transform transform-id] [test-id]} (test-ids :lucky))))
                   (perms/set-table-permission! (perms/all-users-group) (mt/id :orders) :perms/create-queries :no)
                   (testing "control: a superuser still gets the test"
                     (is (= {[:transform transform-id] [test-id]} (test-ids :crowberto))))
                   (testing "an analyst who may not query one of the transform's tables gets no test"
                     (is (= {} (test-ids :lucky))))))))))))))

(defn- coverage-fixture!
  "Inserts a card per collection, `subjects` of them that the root card depends on, each with `tests-per-subject` saved
  tests that have a run, and returns the id of the root card."
  [card-name subjects tests-per-subject]
  (let [collection-ids (t2/insert-returning-pks! :model/Collection
                                                 (for [i (range (inc subjects))]
                                                   (assoc (mt/with-temp-defaults :model/Collection)
                                                          :name (str card-name " collection " i))))
        _              (doseq [collection-id collection-ids]
                         (perms/grant-collection-read-permissions! (perms/all-users-group) collection-id))
        [root & others] (vec (t2/insert-returning-pks! :model/Card
                                                       (map-indexed (fn [i collection-id]
                                                                      (assoc (mt/with-temp-defaults :model/Card)
                                                                             :name          (str card-name " " i)
                                                                             :collection_id collection-id
                                                                             :dataset_query (dt.tu/table-query :venues)
                                                                             :creator_id    (mt/user->id :crowberto)))
                                                                    collection-ids)))]
    (t2/insert! :model/Dependency (for [other others]
                                    {:from_entity_type :card :from_entity_id root
                                     :to_entity_type   :card :to_entity_id   other}))
    (doseq [other others
            i     (range tests-per-subject)]
      (let [test-id (t2/insert-returning-pk! :model/CardTest
                                             (assoc (mt/with-temp-defaults :model/CardTest)
                                                    :card_id other :name (str "test " i) :inputs [] :expectations []))]
        (t2/insert! :model/DataTestRun (assoc (mt/with-temp-defaults :model/DataTestRun)
                                              :test_type :card :test_id test-id :status :passed))))
    root))

(defn- coverage-statement-count
  "The lower number of app DB statements of two more GETs of the coverage of `root-id` as `user` after a first one."
  [user root-id]
  (coverage user 200 "card" root-id)
  (let [measure #(t2/with-call-count [call-count]
                   (coverage user 200 "card" root-id)
                   (call-count))]
    (min (measure) (measure))))

(deftest ^:synchronized coverage-statement-count-test
  (testing "GET /graph/coverage costs as many statements for 3 subjects as for 9, and for 1 test per subject as for 4"
    (mt/with-premium-features features
      (mt/with-non-admin-groups-no-root-collection-perms
        (mt/with-data-analyst-role! (mt/user->id :lucky)
          (doseq [user [:crowberto :lucky]]
            (testing user
              (let [counts (fn [card-name subjects tests-per-subject]
                             (mt/with-model-cleanup [:model/Card :model/Collection :model/CardTest :model/DataTestRun
                                                     :model/Dependency :model/DependencyStatus]
                               (let [root (coverage-fixture! card-name subjects tests-per-subject)]
                                 (testing "premise: every subject is listed with its tests"
                                   (is (= (inc subjects) (count (:entities (coverage user 200 "card" root)))))
                                   (is (= (* subjects tests-per-subject)
                                          (get-in (coverage user 200 "card" root) [:summary :tests :total]))))
                                 (coverage-statement-count user root))))]
                (testing "subjects"
                  (is (= (counts "covsubj3" 3 1) (counts "covsubj9" 9 1))))
                (testing "tests per subject"
                  (is (= (counts "covtest1" 3 1) (counts "covtest4" 3 4))))))))))))
