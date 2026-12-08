(ns metabase-enterprise.data-testing.dependencies-test
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase-enterprise.data-testing.models.card-test :as card-test]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.dependencies.calculation :as deps.calculation]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase.events.test-util :as events.tu]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- dependencies
  "The dependencies that the dependency job computes for the saved test `test-id` of `model` and `entity-type`."
  [model entity-type test-id]
  (let [[hydrated] (deps.calculation/hydrate-entities entity-type [(t2/select-one model :id test-id)])]
    (deps.calculation/calculate-deps entity-type hydrated)))

(defn- rows-input
  "A rows input standing in for `table`, with one integer column `id` and no rows."
  [table]
  {:table table :format :rows :columns [{:name "id" :cast_type "INTEGER"}] :rows []})

(defn- sql-input
  "A SQL input standing in for `table`, whose rows `sql` selects."
  [table sql]
  {:table table :format :sql :sql sql})

(defn- fixture-input
  "An input standing in for `table` with the rows of the test fixture whose entity id is `fixture-eid`."
  [table fixture-eid]
  {:table table :format :fixture :fixture_id fixture-eid})

(defn- table-ref
  "The test data Table `table` as an input names it: by its schema and name."
  [table]
  (select-keys (t2/select-one :model/Table :id (mt/id table)) [:schema :name]))

(deftest subject-and-input-tables-test
  (testing "a saved test depends on its subject, on the tables its inputs stand in for, and on what its SQL inputs read"
    (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}
                   :model/CardTest {test-id :id} {:card_id      card-id
                                                  :inputs       [(sql-input (table-ref :orders)
                                                                            (str "SELECT o.* FROM orders o"
                                                                                 " JOIN products p ON p.id = o.product_id"))]
                                                  :expectations []}]
      (is (= {:card  #{card-id}
              :table        #{(mt/id :orders) (mt/id :products)}
              :test-fixture #{}}
             (dependencies :model/CardTest :card-test test-id)))))
  (testing "an input without a schema stands in for the table of that name in the default schema, case aside"
    (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (data-testing.test-util/table-query :people)}
                   :model/CardTest {test-id :id} {:card_id      card-id
                                                  :inputs       [(rows-input {:name (u/upper-case-en "people")})]
                                                  :expectations []}]
      (is (= {:card #{card-id} :table #{(mt/id :people)} :test-fixture #{}}
             (dependencies :model/CardTest :card-test test-id)))))
  (testing "an input for a table that does not exist, and an expectation's SQL, add nothing"
    (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (data-testing.test-util/table-query :venues)}
                   :model/CardTest {test-id :id} {:card_id      card-id
                                                  :inputs       [(rows-input {:schema "PUBLIC" :name "no_such_table"})]
                                                  :expectations [{:type :empty :name "e" :sql "SELECT * FROM checkins"}]}]
      (is (= {:card #{card-id} :table #{} :test-fixture #{}}
             (dependencies :model/CardTest :card-test test-id))))))

(deftest every-subject-type-test
  (testing "each kind of saved test depends on its subject"
    (data-testing.test-util/with-transforms-enabled #{:transforms :transforms-testing}
      (mt/with-temp [:model/Transform     {transform-id :id} (data-testing.test-util/id-transform :venues)
                     :model/Segment       {segment-id :id}   (data-testing.test-util/from-google-segment)
                     :model/Measure       {measure-id :id}   (data-testing.test-util/from-google-measure)
                     :model/TransformTest {transform-test :id} {:transform_id transform-id :inputs [] :expectations []}
                     :model/SegmentTest   {segment-test :id}   {:segment_id segment-id :inputs [] :expectations []}
                     :model/MeasureTest   {measure-test :id}   {:measure_id measure-id :inputs [] :expectations []}]
        (is (= {:transform #{transform-id} :table #{} :test-fixture #{}}
               (dependencies :model/TransformTest :transform-test transform-test)))
        (is (= {:segment #{segment-id} :table #{} :test-fixture #{}}
               (dependencies :model/SegmentTest :segment-test segment-test)))
        (is (= {:measure #{measure-id} :table #{} :test-fixture #{}}
               (dependencies :model/MeasureTest :measure-test measure-test)))))
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                        {:keys [action-id]} {}]
        (mt/with-temp [:model/ActionTest {action-test :id} {:action_id action-id :inputs [] :expectations []}]
          (is (= {:action #{action-id} :table #{} :test-fixture #{}}
                 (dependencies :model/ActionTest :action-test action-test))))))))

(defn- edges-from
  "The stored edges from the entity `entity-type` `id`, as `[to-type to-id]`."
  [entity-type id]
  (into #{}
        (map (juxt :to_entity_type :to_entity_id))
        (t2/select :model/Dependency :from_entity_type entity-type :from_entity_id id)))

(deftest ^:synchronized dependency-job-test
  (testing "the dependency job stores a card test's edges, and computes them again when its inputs change"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}]
        (mt/with-model-cleanup [:model/CardTest :model/Dependency :model/DependencyStatus]
          (let [[{test-id :id}] (card-test/create-card-tests!
                                 [{:card_id      card-id
                                   :creator_id   (mt/user->id :crowberto)
                                   :name         "orders"
                                   :inputs       [(rows-input (table-ref :orders))]
                                   :expectations []}])]
            (deps.test/synchronously-run-dependency-job!)
            (is (= #{[:card card-id] [:table (mt/id :orders)]}
                   (edges-from :card-test test-id)))
            (card-test/update-card-tests! [{:id test-id :inputs [(rows-input (table-ref :venues))]}])
            (deps.test/synchronously-run-dependency-job!)
            (is (= #{[:card card-id] [:table (mt/id :venues)]}
                   (edges-from :card-test test-id)))))))))

(deftest ^:synchronized graph-api-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-temp [:model/Collection {collection-id :id} {}
                   :model/Card       {card-id :id}       {:name          "Orders card"
                                                          :collection_id collection-id
                                                          :dataset_query (data-testing.test-util/table-query :orders)}
                   :model/CardTest   {test-id :id}       {:card_id      card-id
                                                          :name         "Orders test"
                                                          :inputs       [(rows-input (table-ref :orders))]
                                                          :expectations []}]
      (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
        (deps.test/synchronously-run-dependency-job!)
        (testing "GET /graph shows a card test with its card"
          (let [{:keys [nodes]} (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph"
                                                      :id test-id :type "card-test")]
            (is (=? {:data {:name "Orders test" :card {:id card-id :name "Orders card"}}}
                    (m/find-first #(= ["card-test" test-id] ((juxt :type :id) %)) nodes)))
            (testing "and leaves tests out of the counts of the dependents of the card, as the frontend does not show them yet"
              (is (not (contains? (:dependents_count (m/find-first #(= ["card" card-id] ((juxt :type :id) %)) nodes))
                                  :card-test))))))
        (testing "GET /graph/dependents lists a card's tests when asked for their type, and only then"
          (let [dependents (fn [& params]
                             (into #{}
                                   (map (juxt :type :id))
                                   (apply mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/dependents"
                                          :id card-id :type "card" params)))]
            (is (= #{["card-test" test-id]} (dependents :dependent-types "card-test")))
            (is (not (contains? (dependents) ["card-test" test-id])))))
        (testing "the lists hold a card's tests for a user who can read the card, and for no one else"
          (let [listed? (fn []
                          (->> (mt/user-http-request :rasta :get 200 "ee/dependencies/graph/unreferenced"
                                                     :query "Orders test" :types "card-test")
                               :data
                               (some #(= ["card-test" test-id] ((juxt :type :id) %)))
                               boolean))]
            (mt/with-non-admin-groups-no-collection-perms collection-id
              (is (false? (listed?)))
              (perms/grant-collection-read-permissions! (perms/all-users-group) collection-id)
              (is (true? (listed?))))))
        (testing "GET /graph/unreferenced leaves tests out unless asked for their type"
          (let [unreferenced? (fn [& params]
                                (->> (apply mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/unreferenced"
                                            :query "Orders test" params)
                                     :data
                                     (some #(= ["card-test" test-id] ((juxt :type :id) %)))
                                     boolean))]
            (is (false? (unreferenced?)))
            (is (true? (unreferenced? :types "card-test")))))))))

(deftest hydrate-statement-count-test
  (testing "computing the dependencies of saved tests reads the app DB a number of times that does not grow with them"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}]
      (mt/with-model-cleanup [:model/CardTest]
        (let [tests   (fn [n]
                        (vec (for [i (range n)]
                               (t2/insert-returning-instance! :model/CardTest
                                                              {:card_id      card-id
                                                               :creator_id   (mt/user->id :crowberto)
                                                               :name         (str "test " i)
                                                               :inputs       [(rows-input (table-ref :orders))
                                                                              (fixture-input (table-ref :venues) "some-fixture")]
                                                               :expectations []}))))
              counted (fn [n]
                        (let [rows (tests n)]
                          (events.tu/statement-count! #(deps.calculation/hydrate-entities :card-test rows))))]
          (counted 1)
          (is (= (counted 2) (counted 6))))))))

(deftest fixture-edges-test
  (testing "a saved test depends on the test fixtures its inputs name that this instance has"
    (mt/with-temp [:model/TestFixture {fixture-id :id fixture-eid :entity_id} {:name         "orders fixture"
                                                                               :columns      [{:name "id" :cast_type "INTEGER"}]
                                                                               :fixture_rows [{"id" 1}]}
                   :model/Card        {card-id :id}  {:dataset_query (data-testing.test-util/table-query :orders)}
                   :model/CardTest    {test-id :id}  {:card_id      card-id
                                                      :inputs       [(fixture-input (table-ref :orders) fixture-eid)
                                                                     (fixture-input (table-ref :venues) "no-such-fixture-xyz")]
                                                      :expectations []}]
      (is (= {:card         #{card-id}
              :table        #{(mt/id :orders) (mt/id :venues)}
              :test-fixture #{fixture-id}}
             (dependencies :model/CardTest :card-test test-id))))))

(deftest ^:synchronized fixture-node-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-temp [:model/TestFixture {fixture-id :id} {:name         "Unused fixture qx"
                                                        :columns      [{:name "id" :cast_type "INTEGER"}]
                                                        :fixture_rows [{"id" 1}]}]
      (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
        (deps.test/synchronously-run-dependency-job!)
        (testing "GET /graph shows a fixture"
          (is (=? {:data {:name "Unused fixture qx"}}
                  (m/find-first #(= ["test-fixture" fixture-id] ((juxt :type :id) %))
                                (:nodes (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph"
                                                              :id fixture-id :type "test-fixture"))))))
        (testing "GET /graph/unreferenced lists a fixture no test names only when asked for fixtures, and only to a user
                  who may read fixtures"
          (let [listed? (fn [user & params]
                          (->> (apply mt/user-http-request user :get 200 "ee/dependencies/graph/unreferenced"
                                      :query "Unused fixture qx" params)
                               :data
                               (some #(= ["test-fixture" fixture-id] ((juxt :type :id) %)))
                               boolean))]
            (is (false? (listed? :crowberto)))
            (is (true? (listed? :crowberto :types "test-fixture")))
            (is (false? (listed? :rasta :types "test-fixture")))))))))

(deftest ^:synchronized unreferenced-uses-test
  (testing "GET /graph/unreferenced does not count a test's edges as uses, except its edges to fixtures"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/TestFixture {fixture-id :id fixture-eid :entity_id} {:name         "Used fixture qz"
                                                                                 :columns      [{:name "id" :cast_type "INTEGER"}]
                                                                                 :fixture_rows [{"id" 1}]}
                     :model/Card        {card-id :id}  {:name          "Tested card qz"
                                                        :dataset_query (data-testing.test-util/table-query :orders)}
                     :model/CardTest    _              {:card_id      card-id
                                                        :creator_id   (mt/user->id :crowberto)
                                                        :name         "Card test qz"
                                                        :inputs       [(fixture-input (table-ref :orders) fixture-eid)]
                                                        :expectations []}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (let [listed (fn [& params]
                         (into #{}
                               (map (juxt :type :id))
                               (:data (apply mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/unreferenced"
                                             :query "qz" params))))]
            (testing "a card that only its test reads is listed"
              (is (contains? (listed) ["card" card-id])))
            (testing "a fixture that a test reads is not"
              (is (not (contains? (listed :types "test-fixture") ["test-fixture" fixture-id]))))))))))

(deftest ^:synchronized archived-subject-test
  (testing "the lists leave out the tests of an archived subject"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Card     {card-id :id} {:name          "Archived card qa"
                                                    :dataset_query (data-testing.test-util/table-query :orders)}
                     :model/CardTest {test-id :id} {:card_id      card-id
                                                    :creator_id   (mt/user->id :crowberto)
                                                    :name         "Archived card test qa"
                                                    :inputs       [(rows-input (table-ref :orders))]
                                                    :expectations []}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (let [listed? (fn []
                          (->> (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/unreferenced"
                                                     :query "qa" :types "card-test")
                               :data
                               (some #(= ["card-test" test-id] ((juxt :type :id) %)))
                               boolean))]
            (is (true? (listed?)))
            (t2/update! :model/Card :id card-id {:archived true})
            (is (false? (listed?)))))))))
