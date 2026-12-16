(ns metabase-enterprise.data-testing.dependencies-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.data-testing.dependencies :as data-testing.deps]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.action-test :as action-test]
   [metabase-enterprise.data-testing.models.card-test :as card-test]
   [metabase-enterprise.data-testing.models.measure-test :as measure-test]
   [metabase-enterprise.data-testing.models.segment-test :as segment-test]
   [metabase-enterprise.data-testing.models.test-fixture :as test-fixture]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.dependencies.api :as deps.api]
   [metabase-enterprise.dependencies.calculation :as deps.calculation]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase.dependencies.core :as dependencies]
   [metabase.events.test-util :as events.tu]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.permissions.core :as perms]
   [metabase.queries.models.card :as card]
   [metabase.segments.models.segment :as segment]
   [metabase.test :as mt]
   [metabase.transforms.models.transform :as transform]
   [metabase.util :as u]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(defn- dependencies
  "The dependencies that the dependency job computes for the saved test `test-id` of `model` and `entity-type`."
  [model entity-type test-id]
  (let [[hydrated] (deps.calculation/hydrate-entities entity-type [(t2/select-one model :id test-id)])]
    (deps.calculation/calculate-deps entity-type hydrated)))

(def ^:private id-columns
  "The columns of an input or a fixture with one integer column `id`."
  [{:name "id" :cast_type "INTEGER"}])

(defn- rows-input
  [table]
  {:table table :format :rows :columns id-columns :rows []})

(defn- sql-input
  [table sql]
  {:table table :format :sql :sql sql})

(defn- fixture-input
  [table fixture-eid]
  {:table table :format :fixture :fixture_id fixture-eid})

(defn- table-ref
  "The test data Table `table` as an input names it: by its schema and name."
  [table]
  (select-keys (t2/select-one :model/Table :id (mt/id table)) [:schema :name]))

(defn- orders-sql
  "A native query of `ORDERS` on the Database `db-id`."
  [db-id]
  (lib/native-query (lib-be/application-database-metadata-provider db-id) "SELECT * FROM ORDERS"))

(defn- card-query
  "An MBQL query whose source is the card `card-id` on the test-data Database."
  [card-id]
  (let [mp (lib-be/application-database-metadata-provider (mt/id))]
    (lib/query mp (lib.metadata/card mp card-id))))

(deftest subject-and-input-tables-test
  (testing "a saved test depends on its subject, on the tables its inputs stand in for, and on what its SQL inputs read"
    (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}
                   :model/CardTest {test-id :id} {:card_id      card-id
                                                  :inputs       [(sql-input (table-ref :orders)
                                                                            (str "SELECT o.* FROM orders o"
                                                                                 " JOIN products p"
                                                                                 " ON p.id = o.product_id"))]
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
                                                  :expectations [{:type :empty
                                                                  :name "e"
                                                                  :sql  "SELECT * FROM checkins"}]}]
      (is (= {:card #{card-id} :table #{} :test-fixture #{}}
             (dependencies :model/CardTest :card-test test-id))))))

(deftest unparseable-input-sql-keeps-other-edges-test
  (testing "a saved test whose SQL input does not parse keeps its other edges, and gets none from that SQL"
    (let [inputs (fn [sql]
                   [(rows-input (table-ref :people))
                    (sql-input (table-ref :orders) sql)])]
      (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}
                     :model/CardTest {parsed :id}  {:card_id      card-id
                                                    :inputs       (inputs "SELECT * FROM products")
                                                    :expectations []}
                     :model/CardTest {broken :id}  {:card_id      card-id
                                                    :inputs       (inputs "SELECT * FROM (((")
                                                    :expectations []}]
        (testing "control: SQL that parses adds the tables it reads"
          (is (= {:card #{card-id} :table #{(mt/id :people) (mt/id :orders) (mt/id :products)} :test-fixture #{}}
                 (dependencies :model/CardTest :card-test parsed))))
        (is (= {:card #{card-id} :table #{(mt/id :people) (mt/id :orders)} :test-fixture #{}}
               (dependencies :model/CardTest :card-test broken)))))))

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
      (mt/with-actions [_                   {:type          :model
                                             :dataset_query (data-testing.test-util/table-query :categories)}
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

(defn- unreferenced
  "The `[type id]` of each node that `GET /graph/unreferenced` lists to `user` for `params`."
  [user & params]
  (into #{}
        (map (juxt :type :id))
        (:data (apply mt/user-http-request user :get 200 "ee/dependencies/graph/unreferenced" params))))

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
            (is (=? {:data {:name "Orders test" :card {:id card-id :name "Orders card" :type "question"}}}
                    (m/find-first #(= ["card-test" test-id] ((juxt :type :id) %)) nodes)))
            (testing "and counts the test among the dependents of the card"
              (is (=? {:dependents_count {:question-test 1}}
                      (m/find-first #(= ["card" card-id] ((juxt :type :id) %)) nodes))))))
        (testing "GET /graph/dependents lists a card's tests when asked for their type, or for no type"
          (let [dependents (fn [& params]
                             (into #{}
                                   (map (juxt :type :id))
                                   (apply mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/dependents"
                                          :id card-id :type "card" params)))]
            (is (= #{["card-test" test-id]} (dependents :dependent-types "card-test")))
            (is (contains? (dependents) ["card-test" test-id]))
            (is (not (contains? (dependents :dependent-types "card") ["card-test" test-id])))))
        (testing "the lists hold a card's tests for a user who can read the card, and for no one else"
          (let [listed? #(contains? (unreferenced :rasta :query "Orders test" :types "card-test")
                                    ["card-test" test-id])]
            (mt/with-non-admin-groups-no-collection-perms collection-id
              (is (false? (listed?)))
              (perms/grant-collection-read-permissions! (perms/all-users-group) collection-id)
              (is (true? (listed?))))))
        (testing "GET /graph/unreferenced leaves tests, which nothing uses, out unless asked for their type"
          (let [unreferenced? #(contains? (apply unreferenced :crowberto :query "Orders test" %&)
                                          ["card-test" test-id])]
            (is (false? (unreferenced?)))
            (is (true? (unreferenced? :types "card-test")))))))))

(deftest ^:synchronized segment-test-node-test
  (testing "GET /graph shows a segment test with its segment and the segment's table, under which the test's page sits"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                     :model/SegmentTest {test-id :id}    {:segment_id   segment-id
                                                          :name         "Google test"
                                                          :inputs
                                                          (data-testing.test-util/google-segment-inputs-of-driver)
                                                          :expectations
                                                          data-testing.test-util/google-segment-expectations}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (is (= {:id    segment-id
                  :name  "From Google"
                  :table {:id     (mt/id :people)
                          :db_id  (mt/id)
                          :schema (:schema (t2/select-one :model/Table :id (mt/id :people)))}}
                 (->> (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph"
                                            :id test-id :type "segment-test")
                      :nodes
                      (m/find-first #(= ["segment-test" test-id] ((juxt :type :id) %)))
                      :data
                      :segment))))))))

(deftest ^:synchronized measure-test-node-test
  (testing "GET /graph shows a measure test with its measure and the measure's table, under which the test's page sits"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Measure     {measure-id :id} (data-testing.test-util/from-google-measure)
                     :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                          :name         "Google test"
                                                          :inputs
                                                          (data-testing.test-util/google-segment-inputs-of-driver)
                                                          :expectations
                                                          data-testing.test-util/google-measure-expectations}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (is (= {:id    measure-id
                  :name  "Google people"
                  :table {:id     (mt/id :people)
                          :db_id  (mt/id)
                          :schema (:schema (t2/select-one :model/Table :id (mt/id :people)))}}
                 (->> (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph"
                                            :id test-id :type "measure-test")
                      :nodes
                      (m/find-first #(= ["measure-test" test-id] ((juxt :type :id) %)))
                      :data
                      :measure))))))))

(deftest hydrate-statement-count-test
  (testing "the dependencies of saved tests with rows and fixture inputs take a fixed number of app DB reads"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}]
      (mt/with-model-cleanup [:model/CardTest]
        (let [inputs  [(rows-input (table-ref :orders)) (fixture-input (table-ref :venues) "some-fixture")]
              tests   (fn [n]
                        (vec (for [i (range n)]
                               (t2/insert-returning-instance! :model/CardTest
                                                              {:card_id      card-id
                                                               :creator_id   (mt/user->id :crowberto)
                                                               :name         (str "test " i)
                                                               :inputs       inputs
                                                               :expectations []}))))
              counted (fn [n]
                        (let [rows (tests n)]
                          (events.tu/statement-count! #(deps.calculation/hydrate-entities :card-test rows))))]
          (counted 1)
          (is (= (counted 2) (counted 6))))))))

(deftest fixture-edges-test
  (testing "a saved test depends on the test fixtures its inputs name that this instance has"
    (mt/with-temp [:model/TestFixture {fixture-id :id fixture-eid :entity_id} {:name         "orders fixture"
                                                                               :columns      id-columns
                                                                               :fixture_rows [{"id" 1}]}
                   :model/Card        {card-id :id}  {:dataset_query (data-testing.test-util/table-query :orders)}
                   :model/CardTest    {test-id :id}  {:card_id      card-id
                                                      :inputs       [(fixture-input (table-ref :orders) fixture-eid)
                                                                     (fixture-input (table-ref :venues) "absent")]
                                                      :expectations []}]
      (is (= {:card         #{card-id}
              :table        #{(mt/id :orders) (mt/id :venues)}
              :test-fixture #{fixture-id}}
             (dependencies :model/CardTest :card-test test-id))))))

(deftest ^:synchronized fixture-node-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-temp [:model/TestFixture {fixture-id :id} {:name         "Unused fixture qx"
                                                        :columns      id-columns
                                                        :fixture_rows [{"id" 1}]}]
      (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
        (deps.test/synchronously-run-dependency-job!)
        (testing "GET /graph shows a fixture"
          (is (=? {:data {:name "Unused fixture qx"}}
                  (m/find-first #(= ["test-fixture" fixture-id] ((juxt :type :id) %))
                                (:nodes (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph"
                                                              :id fixture-id :type "test-fixture"))))))
        (testing "GET /graph/unreferenced lists a fixture no test names, when asked for fixtures or for no type, and
                  only to a user who may read fixtures"
          (let [listed? #(contains? (apply unreferenced %1 :query "Unused fixture qx" %&) ["test-fixture" fixture-id])]
            (is (true? (listed? :crowberto)))
            (is (true? (listed? :crowberto :types "test-fixture")))
            (is (false? (listed? :crowberto :types "card")))
            (is (false? (listed? :rasta)))
            (is (false? (listed? :rasta :types "test-fixture")))))))))

(deftest ^:synchronized unreferenced-uses-test
  (testing "GET /graph/unreferenced does not count a test's edges as uses, except its edges to fixtures"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/TestFixture {fixture-id :id fixture-eid :entity_id} {:name         "Used fixture qz"
                                                                                 :columns      id-columns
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
          (let [listed #(apply unreferenced :crowberto :query "qz" %&)]
            (testing "a card that only its test reads is listed"
              (is (contains? (listed) ["card" card-id])))
            (testing "a fixture that a test reads is not"
              (is (not (contains? (listed :types "test-fixture") ["test-fixture" fixture-id]))))))))))

(deftest unreferenced-visibility-conditions-test
  (testing "The unreferenced list checks visibility only of the dependents whose edges count as uses"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-test-user :crowberto
        (let [saved-test-types #{"transform-test" "card-test" "segment-test" "measure-test" "action-test"}
              checked-types    (fn [entity-type]
                                 (into #{}
                                       (comp (mapcat rest) (filter saved-test-types))
                                       (deps.test/app-db-sql-args
                                        #(dependencies.db/dependency-item-ids
                                          {:query-type                    :unreferenced
                                           :entity-types                  [entity-type]
                                           :card-types                    [:question]
                                           :include-personal-collections? false
                                           :user-id                       (mt/user->id :crowberto)
                                           :is-superuser?                 true
                                           :sort-direction                :asc
                                           :offset                        0
                                           :limit                         5}))))]
          (testing "no saved-test type for a card, since a test's edge to a card is not a use"
            (is (= #{} (checked-types :card))))
          (testing "every saved-test type for a fixture, since a test's edge to a fixture is a use"
            (is (= saved-test-types (checked-types :test-fixture)))))))))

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
          (let [listed? #(contains? (unreferenced :crowberto :query "qa" :types "card-test") ["card-test" test-id])]
            (is (true? (listed?)))
            (t2/update! :model/Card :id card-id {:archived true})
            (is (false? (listed?)))))))))

(defn- create-card-test!
  "Creates a card test of `card-id` through its batched write function, and returns its id."
  [card-id test-name inputs]
  (:id (first (card-test/create-card-tests! [{:card_id      card-id
                                              :creator_id   (mt/user->id :crowberto)
                                              :name         test-name
                                              :inputs       inputs
                                              :expectations []}]))))

(defn- create-fixture!
  "Creates the test fixture with entity id `fixture-eid` through its batched write function, and returns its id."
  [fixture-eid]
  (:id (first (test-fixture/create-test-fixtures! [{:entity_id  fixture-eid
                                                    :name       "fixture"
                                                    :creator_id (mt/user->id :crowberto)
                                                    :columns    id-columns
                                                    :rows       [{"id" 1}]}]))))

(deftest ^:synchronized unused-tables-agree-with-unreferenced-tables-test
  (testing "GET /api/table?unused-only=true and GET /graph/unreferenced agree that a test's edge to a table is no use"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Table    {tested :id}  {:db_id (mt/id) :schema "PUBLIC" :name "UNUSED_QU_TESTED"
                                                    :active true}
                     :model/Table    {read-id :id} {:db_id (mt/id) :schema "PUBLIC" :name "UNUSED_QU_READ" :active true}
                     :model/Table    {idle-id :id} {:db_id (mt/id) :schema "PUBLIC" :name "UNUSED_QU_IDLE" :active true}
                     :model/Card     {card-id :id} {:dataset_query {:database (mt/id)
                                                                    :type     :native
                                                                    :native   {:query "SELECT * FROM UNUSED_QU_READ"}}}
                     :model/CardTest {test-id :id} {:card_id      card-id
                                                    :inputs       [(rows-input {:schema "PUBLIC"
                                                                                :name   "UNUSED_QU_TESTED"})]
                                                    :expectations []}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (testing "premise: a card reads one table, and only the card's test reads the other"
            (is (= #{[:card-test test-id]}
                   (t2/select-fn-set (juxt :from_entity_type :from_entity_id) :model/Dependency
                                     :to_entity_type "table" :to_entity_id tested)))
            (is (contains? (t2/select-fn-set (juxt :from_entity_type :from_entity_id) :model/Dependency
                                             :to_entity_type "table" :to_entity_id read-id)
                           [:card card-id])))
          (let [unused       (set (map :id (mt/user-http-request :crowberto :get 200 "table"
                                                                 :unused-only true :term "UNUSED_QU")))
                unreferenced (set (map second (unreferenced :crowberto :types "table" :query "Unused Qu")))]
            (testing "control: a table that nothing reads is in both lists"
              (is (contains? unreferenced idle-id))
              (is (contains? unused idle-id)))
            (testing "a table that only a saved test reads is unused in both lists"
              (is (contains? unreferenced tested))
              (is (contains? unused tested)))
            (testing "control: a table that a card reads is in neither list"
              (is (not (contains? unreferenced read-id)))
              (is (not (contains? unused read-id))))))))))

(deftest ^:synchronized fixture-created-after-test-edge-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}]
      (mt/with-model-cleanup [:model/CardTest :model/TestFixture :model/Dependency :model/DependencyStatus]
        (let [input     (fn [fixture-eid] (fixture-input (table-ref :venues) fixture-eid))
              before-id (create-fixture! "edgeFixtureBefore0001")
              control   (create-card-test! card-id "control" [(input "edgeFixtureBefore0001")])
              later     (create-card-test! card-id "later" [(input "edgeFixtureLater00001")])]
          (deps.test/synchronously-run-dependency-job!)
          (testing "a test created after the fixture it names has an edge to the fixture"
            (is (= #{[:card card-id] [:table (mt/id :venues)] [:test-fixture before-id]}
                   (edges-from :card-test control))))
          (testing "a test whose fixture does not exist yet has no edge to it"
            (is (= #{[:card card-id] [:table (mt/id :venues)]}
                   (edges-from :card-test later))))
          (let [later-id (create-fixture! "edgeFixtureLater00001")]
            (deps.test/synchronously-run-dependency-job!)
            (testing "a fixture created after the test that names it gets an edge from the test"
              (is (= #{[:card card-id] [:table (mt/id :venues)] [:test-fixture later-id]}
                     (edges-from :card-test later)))))
          (testing "a fixture deleted after the edge was stored loses the edge"
            (test-fixture/delete-test-fixtures! [before-id])
            (deps.test/synchronously-run-dependency-job!)
            (is (= #{[:card card-id] [:table (mt/id :venues)]}
                   (edges-from :card-test control)))))))))

(deftest ^:synchronized fixture-writes-statement-count-test
  (testing "the event consumers of fixture writes run a number of statements that does not grow with the fixtures"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}]
        (mt/with-model-cleanup [:model/CardTest :model/TestFixture :model/Dependency :model/DependencyStatus]
          (let [counted (fn [n]
                          (let [eids (mapv #(format "countFixture%02d%07d" n %) (range n))]
                            (create-card-test! card-id (str "names " n)
                                               (mapv #(fixture-input (table-ref :venues) %) eids))
                            (let [created (atom nil)
                                  create  (events.tu/delivery-statement-count!
                                           #(reset! created (test-fixture/create-test-fixtures!
                                                             (mapv (fn [eid]
                                                                     {:entity_id  eid
                                                                      :name       eid
                                                                      :creator_id (mt/user->id :crowberto)
                                                                      :columns    id-columns
                                                                      :rows       []})
                                                                   eids))))]
                              [create
                               (events.tu/delivery-statement-count!
                                #(test-fixture/delete-test-fixtures! (mapv :id @created)))])))]
            (counted 1)
            (is (= (counted 2) (counted 6)))))))))

(deftest ^:synchronized subject-moved-database-edge-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-temp [:model/Card     {card-id :id}       {:dataset_query (data-testing.test-util/table-query :orders)}
                   :model/Database {other-db :id}      {:engine :h2 :default_schema "PUBLIC" :details {}}
                   :model/Table    {other-orders :id}  {:db_id other-db :schema "PUBLIC" :name "ORDERS" :active true}]
      (mt/with-model-cleanup [:model/CardTest :model/Dependency :model/DependencyStatus]
        (let [test-id (create-card-test! card-id "moves" [(rows-input (table-ref :orders))])]
          (deps.test/synchronously-run-dependency-job!)
          (testing "a test of a card has an edge to the table in the card's database"
            (is (= #{[:card card-id] [:table (mt/id :orders)]}
                   (edges-from :card-test test-id))))
          (mt/user-http-request :crowberto :put 200 (str "card/" card-id)
                                {:dataset_query (lib/native-query (lib-be/application-database-metadata-provider other-db)
                                                                  "SELECT * FROM ORDERS")})
          (deps.test/synchronously-run-dependency-job!)
          (testing "after the card moves to another database, the test has an edge to that database's table"
            (is (= #{[:card card-id] [:table other-orders]}
                   (edges-from :card-test test-id)))))))))

(deftest ^:synchronized model-moved-database-implicit-action-edge-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-actions-test-data-and-actions-enabled
      (mt/with-temp [:model/Database {other-db :id}         {:engine :h2 :default_schema "PUBLIC" :details {}}
                     :model/Table    {other-categories :id} {:db_id other-db :schema "PUBLIC" :name "CATEGORIES"
                                                             :active true}]
        (mt/with-actions [{model-id :id}      {:type          :model
                                               :dataset_query (data-testing.test-util/table-query :categories)}
                          {:keys [action-id]} {:type :implicit :kind "row/create"}]
          (mt/with-temp [:model/ActionTest {test-id :id} {:action_id    action-id
                                                          :name         "implicit action test"
                                                          :inputs       [(rows-input (table-ref :categories))]
                                                          :expectations []}]
            (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
              (deps.test/synchronously-run-dependency-job!)
              (testing "premise: the test of the model's implicit action has an edge to the model's table"
                (is (= #{[:action action-id] [:table (mt/id :categories)]}
                       (edges-from :action-test test-id))))
              (let [mp (lib-be/application-database-metadata-provider other-db)]
                (card/update-cards! [{:id            model-id
                                      :dataset_query (lib/query mp (lib.metadata/table mp other-categories))}]))
              (deps.test/synchronously-run-dependency-job!)
              (testing "after the model moves to another database, the test has an edge to that database's table"
                (is (= #{[:action action-id] [:table other-categories]}
                       (edges-from :action-test test-id)))))))))))

(deftest ^:synchronized subject-change-recomputes-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-temp [:model/Card {card-a :id} {:dataset_query (data-testing.test-util/table-query :orders)}
                   :model/Card {card-b :id} {:dataset_query (data-testing.test-util/table-query :orders)}]
      (mt/with-model-cleanup [:model/CardTest :model/Dependency :model/DependencyStatus]
        (let [test-id (create-card-test! card-a "moved" [(rows-input (table-ref :orders))])]
          (deps.test/synchronously-run-dependency-job!)
          (testing "premise: the test has an edge to its first card"
            (is (= #{[:card card-a] [:table (mt/id :orders)]}
                   (edges-from :card-test test-id))))
          (card-test/update-card-tests! [{:id test-id :card_id card-b}])
          (deps.test/synchronously-run-dependency-job!)
          (testing "the job computes a test's edges again when an update moves it to another subject"
            (is (= #{[:card card-b] [:table (mt/id :orders)]}
                   (edges-from :card-test test-id)))))))))

(deftest ^:synchronized unreferenced-default-leaves-out-tests-test
  (testing "GET /graph/unreferenced leaves tests out unless asked for their type"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Card     {card-id :id} {:name          "Visible card qh"
                                                    :dataset_query (data-testing.test-util/table-query :orders)}
                     :model/CardTest {test-id :id} {:card_id      card-id
                                                    :name         "Visible test qh"
                                                    :inputs       [(rows-input (table-ref :orders))]
                                                    :expectations []}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (testing "controls: the card is listed by default, and the test when asked for its type"
            (is (contains? (unreferenced :crowberto :query "qh") ["card" card-id]))
            (is (contains? (unreferenced :crowberto :query "qh" :types "card-test") ["card-test" test-id])))
          (is (not (contains? (unreferenced :crowberto :query "qh") ["card-test" test-id]))))))))

(defn- graph-node
  "The node of type `entity-type` and id `id` in the response of `GET /graph` for it, as `user`."
  [user entity-type id]
  (m/find-first #(= [(name entity-type) id] ((juxt :type :id) %))
                (:nodes (mt/user-http-request user :get 200 "ee/dependencies/graph" :id id :type (name entity-type)))))

(deftest ^:synchronized dependents-count-of-tests-test
  (testing "GET /graph counts a card's tests among its dependents, beside its other dependents"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Card     {lone-id :id}   {:dataset_query (data-testing.test-util/table-query :orders)}
                     :model/Card     {tested-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}
                     :model/Card     {mixed-id :id}  {:dataset_query (data-testing.test-util/table-query :orders)}
                     :model/Card     _               {:type          :question
                                                      :dataset_query (card-query mixed-id)}
                     :model/CardTest _               {:card_id tested-id :inputs [] :expectations []}
                     :model/CardTest _               {:card_id mixed-id :inputs [] :expectations []}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (let [lone   (graph-node :crowberto :card lone-id)
                tested (graph-node :crowberto :card tested-id)
                mixed  (graph-node :crowberto :card mixed-id)]
            (testing "premise: each card is a node of the response"
              (is (some? lone))
              (is (some? tested))
              (is (some? mixed)))
            (testing "a card with no dependents has a null dependents_count"
              (is (nil? (:dependents_count lone))))
            (testing "a card whose only dependent is a test counts the test, by the card's type"
              (is (= {:question-test 1} (:dependents_count tested))))
            (testing "a card with a test and a question counts both"
              (is (= {:question 1 :question-test 1} (:dependents_count mixed))))))))))

(deftest ^:synchronized card-tests-by-card-type-test
  (testing "GET /graph counts the tests of cards by the type of their card, and GET /graph/dependents lists the tests
            of the card types it is asked for"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Card     {question-id :id} {:type          :question
                                                        :dataset_query (data-testing.test-util/table-query :orders)}
                     :model/Card     {model-id :id}    {:type          :model
                                                        :dataset_query (data-testing.test-util/table-query :orders)}
                     :model/Card     {metric-id :id}   {:type          :metric
                                                        :dataset_query (data-testing.test-util/table-query :orders)}
                     :model/CardTest {question-test :id} {:card_id      question-id
                                                          :inputs       [(rows-input (table-ref :orders))]
                                                          :expectations []}
                     :model/CardTest {model-test :id}    {:card_id model-id :inputs [(rows-input (table-ref :orders))]
                                                          :expectations []}
                     :model/CardTest {metric-test-a :id} {:card_id metric-id :inputs [(rows-input (table-ref :orders))]
                                                          :expectations []}
                     :model/CardTest {metric-test-b :id} {:card_id metric-id :inputs [(rows-input (table-ref :orders))]
                                                          :expectations []}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (testing "a table with tests of each card type counts them apart"
            (is (= {:question-test 1 :model-test 1 :metric-test 2}
                   (select-keys (:dependents_count (graph-node :crowberto :table (mt/id :orders)))
                                [:card-test :question-test :model-test :metric-test]))))
          (testing "a metric counts its tests as metric tests"
            (is (= {:metric-test 2} (:dependents_count (graph-node :crowberto :card metric-id)))))
          (letfn [(dependents [card-test-types]
                    (into #{}
                          (comp (filter (comp #{"card-test"} :type)) (map :id))
                          (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/dependents"
                                                :id (mt/id :orders) :type "table"
                                                :dependent-types "card-test"
                                                :dependent-card-test-types card-test-types)))]
            (testing "the dependents of a table of one card type are the tests of cards of that type"
              (is (= #{metric-test-a metric-test-b} (dependents "metric")))
              (is (= #{question-test} (dependents "question"))))
            (testing "the dependents of a table of several card types are the tests of cards of those types"
              (is (= #{question-test model-test} (dependents ["question" "model"])))))
          (testing "the card types of cards and of the cards of card tests filter apart"
            (is (= #{["card" question-id] ["card-test" model-test]}
                   (into #{}
                         (comp (filter (comp #{"card" "card-test"} :type)) (map (juxt :type :id)))
                         (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/dependents"
                                               :id (mt/id :orders) :type "table"
                                               :dependent-types ["card" "card-test"]
                                               :dependent-card-types "question"
                                               :dependent-card-test-types "model"))))))))))

(deftest ^:synchronized fixture-listed-to-data-analyst-test
  (testing "with advanced permissions, GET /graph/unreferenced lists a fixture to a data analyst, not to a plain user"
    (mt/with-temp [:model/TestFixture {fixture-id :id} {:name         "Analyst fixture qd"
                                                        :columns      id-columns
                                                        :fixture_rows [{"id" 1}]}]
      (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
        (let [listed? (fn []
                        (contains? (unreferenced :lucky :query "qd" :types "test-fixture")
                                   ["test-fixture" fixture-id]))]
          (mt/with-premium-features (conj data-testing.test-util/data-analyst-features :dependencies)
            (deps.test/synchronously-run-dependency-job!)
            (testing "a user without the role does not list it"
              (is (false? (listed?))))
            (mt/with-data-analyst-role! (mt/user->id :lucky)
              (testing "a data analyst lists it"
                (is (true? (listed?))))
              (testing "without advanced permissions, a data analyst does not"
                (mt/with-premium-features #{:dependencies :transforms-testing}
                  (is (false? (listed?))))))))))))

(defn- with-instances
  "Calls `f` with `n` instances of `model`, each created from `(attrs)`, and deletes them after."
  [model n attrs f]
  (if (zero? n)
    (f [])
    (mt/with-temp [model instance (attrs)]
      (with-instances model (dec n) attrs #(f (cons instance %))))))

(defn- hydration-statements!
  "The number of statements that computing the dependencies of `n` saved tests of `test-model` and `entity-type` takes,
  each test for a subject of its own, which `subject-attrs` creates as a `subject-model`."
  [{:keys [test-model entity-type subject-model subject-attrs subject-key]} input n]
  (with-instances subject-model n subject-attrs
    (fn [subjects]
      (mt/with-model-cleanup [test-model]
        (let [tests (mapv #(t2/insert-returning-instance! test-model {subject-key   (:id %)
                                                                      :creator_id   (mt/user->id :crowberto)
                                                                      :name         "counted"
                                                                      :inputs       [input]
                                                                      :expectations []})
                          subjects)]
          (events.tu/statement-count! #(deps.calculation/hydrate-entities entity-type tests)))))))

(deftest distinct-subjects-statement-count-test
  (testing "the dependencies of tests of distinct cards take a number of app DB reads that does not grow with them"
    (let [spec {:test-model :model/CardTest :entity-type :card-test :subject-model :model/Card
                :subject-attrs #(hash-map :dataset_query (data-testing.test-util/table-query :orders))
                :subject-key :card_id}
          input (rows-input (table-ref :orders))]
      (hydration-statements! spec input 1)
      (is (= (hydration-statements! spec input 2) (hydration-statements! spec input 6))))))

(deftest other-subject-types-statement-count-test
  (testing "the app DB reads for tests of distinct transforms, segments and measures do not grow with them"
    (data-testing.test-util/with-transforms-enabled #{:transforms :transforms-testing :dependencies}
      (let [input (rows-input (table-ref :orders))]
        (doseq [[description spec]
                {"transform tests" {:test-model :model/TransformTest :entity-type :transform-test
                                    :subject-model :model/Transform :subject-key :transform_id
                                    :subject-attrs #(data-testing.test-util/id-transform :venues)}
                 "segment tests"   {:test-model :model/SegmentTest :entity-type :segment-test
                                    :subject-model :model/Segment :subject-key :segment_id
                                    :subject-attrs #(data-testing.test-util/from-google-segment)}
                 "measure tests"   {:test-model :model/MeasureTest :entity-type :measure-test
                                    :subject-model :model/Measure :subject-key :measure_id
                                    :subject-attrs #(data-testing.test-util/from-google-measure)}}]
          (testing description
            (hydration-statements! spec input 1)
            (is (= (hydration-statements! spec input 2) (hydration-statements! spec input 6)))))))))

(deftest action-tests-statement-count-test
  (testing "the dependencies of tests of distinct actions take a number of app DB reads that does not grow with them"
    (mt/with-actions-test-data-and-actions-enabled
      (let [input   (rows-input (table-ref :categories))
            counted (fn counted [n action-ids]
                      (if (zero? n)
                        (mt/with-model-cleanup [:model/ActionTest]
                          (let [tests (mapv #(t2/insert-returning-instance! :model/ActionTest
                                                                            {:action_id    %
                                                                             :creator_id   (mt/user->id :crowberto)
                                                                             :name         "counted"
                                                                             :inputs       [input]
                                                                             :expectations []})
                                            action-ids)]
                            (events.tu/statement-count! #(deps.calculation/hydrate-entities :action-test tests))))
                        (mt/with-actions [_                   {:type          :model
                                                               :dataset_query (data-testing.test-util/table-query
                                                                               :categories)}
                                          {:keys [action-id]} {}]
                          (counted (dec n) (conj action-ids action-id)))))]
        (counted 1 [])
        (is (= (counted 2 []) (counted 6 [])))))))

(deftest ^:synchronized batched-writes-recompute-test
  (testing "for each subject type, the job computes the edges of a test after a batched create and a batched update"
    (data-testing.test-util/with-transforms-enabled #{:transforms :transforms-testing :dependencies}
      (mt/with-temp [:model/Card           {card-id :id}      {:dataset_query (data-testing.test-util/table-query
                                                                               :orders)}
                     :model/Transform      {transform-id :id} (data-testing.test-util/id-transform :venues)
                     :model/Segment        {segment-id :id}   (data-testing.test-util/from-google-segment)
                     :model/Measure        {measure-id :id}   (data-testing.test-util/from-google-measure)
                     :model/Action         {action-id :id}    {:name                   "batched"
                                                               :type                   :implicit
                                                               :parameters             []
                                                               :visualization_settings {}}
                     :model/ImplicitAction _                  {:action_id action-id
                                                               :kind      "row/create"
                                                               :table_id  (mt/id :orders)}]
        (mt/with-model-cleanup [:model/CardTest :model/TransformTest :model/SegmentTest :model/MeasureTest
                                :model/ActionTest :model/Dependency :model/DependencyStatus]
          (doseq [[entity-type subject-type subject-key subject-id create! update!]
                  [[:card-test :card :card_id card-id
                    card-test/create-card-tests! card-test/update-card-tests!]
                   [:transform-test :transform :transform_id transform-id
                    data-testing.models/create-transform-tests! data-testing.models/update-transform-tests!]
                   [:segment-test :segment :segment_id segment-id
                    segment-test/create-segment-tests! segment-test/update-segment-tests!]
                   [:measure-test :measure :measure_id measure-id
                    measure-test/create-measure-tests! measure-test/update-measure-tests!]
                   [:action-test :action :action_id action-id
                    action-test/create-action-tests! action-test/update-action-tests!]]]
            (testing entity-type
              (let [[{test-id :id}] (create! [{subject-key   subject-id
                                               :creator_id   (mt/user->id :crowberto)
                                               :name         "batched"
                                               :inputs       [(rows-input (table-ref :orders))]
                                               :expectations []}])]
                (deps.test/synchronously-run-dependency-job!)
                (is (= #{[subject-type subject-id] [:table (mt/id :orders)]}
                       (edges-from entity-type test-id)))
                (update! [{:id test-id :inputs [(rows-input (table-ref :venues))]}])
                (deps.test/synchronously-run-dependency-job!)
                (is (= #{[subject-type subject-id] [:table (mt/id :venues)]}
                       (edges-from entity-type test-id)))))))))))

(deftest ^:synchronized graph-node-creator-and-last-run-test
  (testing "GET /graph gives a test node its creator and its newest run, and a fixture node its creator"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (let [later #(t/plus (t/instant) (t/minutes %))]
        (mt/with-temp [:model/Card        {card-id :id}    {:dataset_query (data-testing.test-util/table-query :orders)}
                       :model/CardTest    {test-id :id}    {:card_id      card-id
                                                            :creator_id   (mt/user->id :rasta)
                                                            :inputs       []
                                                            :expectations []}
                       :model/CardTest    {no-run-id :id}  {:card_id      card-id
                                                            :creator_id   (mt/user->id :rasta)
                                                            :inputs       []
                                                            :expectations []}
                       :model/DataTestRun _                {:test_id test-id :test_type :card :status :error
                                                            :start_time (later 1)}
                       :model/DataTestRun {newest-id :id}  {:test_id test-id :test_type :card :status :error
                                                            :start_time (later 2)}
                       :model/TestFixture {fixture-id :id} {:name       "Creator fixture"
                                                            :creator_id (mt/user->id :rasta)
                                                            :columns    id-columns
                                                            :fixture_rows [{"id" 1}]}]
          (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
            (deps.test/synchronously-run-dependency-job!)
            (let [creator {:id (mt/user->id :rasta) :email "rasta@metabase.com"}]
              (testing "a test node has its creator and the newest of its runs"
                (let [{:keys [data]} (graph-node :crowberto :card-test test-id)]
                  (is (=? creator (:creator data)))
                  (is (= newest-id (:id (:last_run data))))))
              (testing "a test node with no run has a null last_run"
                (let [{:keys [data]} (graph-node :crowberto :card-test no-run-id)]
                  (is (=? creator (:creator data)))
                  (is (nil? (:last_run data)))))
              (testing "a fixture node has its creator"
                (is (=? creator (:creator (:data (graph-node :crowberto :test-fixture fixture-id)))))))))))))

(defn- schemaless-input-edges!
  "Runs `check` with the id of a card test whose input names `ORDERS` without a schema, and the id of the table
  `PUBLIC.ORDERS`, when the card's database has the default schema `default-schema`."
  [default-schema check]
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-temp [:model/Database {db-id :id}    {:engine :h2 :default_schema default-schema :details {}}
                   :model/Table    {table-id :id} {:db_id db-id :schema "PUBLIC" :name "ORDERS" :active true}
                   :model/Card     {card-id :id}  {:dataset_query (orders-sql db-id)}]
      (mt/with-model-cleanup [:model/CardTest :model/Dependency :model/DependencyStatus]
        (let [test-id (create-card-test! card-id "bare" [(rows-input {:name "ORDERS"})])]
          (check {:db-id db-id :card-id card-id :table-id table-id :test-id test-id}))))))

(deftest ^:synchronized schemaless-input-with-default-schema-edge-test
  (testing "with the default schema recorded, an input without a schema has an edge to the table of that name in it"
    (schemaless-input-edges!
     "PUBLIC"
     (fn [{:keys [card-id table-id test-id]}]
       (deps.test/synchronously-run-dependency-job!)
       (is (= #{[:card card-id] [:table table-id]}
              (edges-from :card-test test-id)))))))

(defn- dependency-stale
  "The `stale` count of the DependencyStatus of the entity `entity-type` `entity-id`."
  [entity-type entity-id]
  (t2/select-one-fn :stale :model/DependencyStatus :entity_type (name entity-type) :entity_id entity-id))

(deftest ^:synchronized default-schema-change-marks-only-saved-tests-on-that-database-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-temp [:model/Database {db-a :id} {:engine :h2 :default_schema nil :details {}}
                   :model/Database {db-b :id} {:engine :h2 :default_schema nil :details {}}
                   :model/Card     {card-a :id} {:database_id db-a :dataset_query (orders-sql db-a)}
                   :model/Card     {card-b :id} {:database_id db-b :dataset_query (orders-sql db-b)}]
      (mt/with-model-cleanup [:model/CardTest :model/Dependency :model/DependencyStatus]
        (let [test-a (create-card-test! card-a "on a" [(rows-input {:name "ORDERS"})])
              test-b (create-card-test! card-b "on b" [(rows-input {:name "ORDERS"})])]
          (deps.test/synchronously-run-dependency-job!)
          (testing "premise: the dependency job leaves both saved tests up to date"
            (is (= [0 0] [(dependency-stale :card-test test-a) (dependency-stale :card-test test-b)])))
          (database/update-databases! [{:id db-a :name "renamed A"}])
          (testing "an update of database A outside its `:default-schema-columns` leaves the saved test on A up to date"
            (is (zero? (dependency-stale :card-test test-a))))
          (database/update-databases! [{:id db-a :default_schema "PUBLIC"}])
          (testing "a change of the default schema of database A marks the saved test on A for recomputation"
            (is (pos? (dependency-stale :card-test test-a))))
          (testing "and leaves the saved test on database B up to date"
            (is (zero? (dependency-stale :card-test test-b)))))))))

(def ^:private subject-kinds
  "Each kind of subject that [[data-testing.test-util/subjects-on!]] creates and a saved test can have: the
  saved-test model of its tests, their entity type, and the column that names the subject."
  {:card         [:model/CardTest :card-test :card_id]
   :transform    [:model/TransformTest :transform-test :transform_id]
   :segment      [:model/SegmentTest :segment-test :segment_id]
   :measure      [:model/MeasureTest :measure-test :measure_id]
   :query-action [:model/ActionTest :action-test :action_id]
   :table-action [:model/ActionTest :action-test :action_id]
   :model-action [:model/ActionTest :action-test :action_id]})

(defn- up-to-date-tests-of!
  "Creates one saved test of each subject of `subjects`, as [[data-testing.test-util/subjects-on!]] returns them,
  with an up-to-date DependencyStatus, and returns `[entity-type id]` of each test by the kind of its subject."
  [subjects]
  (into {}
        (map (fn [[kind subject-id]]
               (let [[model entity-type subject-key] (subject-kinds kind)
                     test-id (t2/insert-returning-pk! model {subject-key   subject-id
                                                             :creator_id   (mt/user->id :crowberto)
                                                             :name         (name kind)
                                                             :inputs       []
                                                             :expectations []})]
                 (t2/insert! :model/DependencyStatus {:entity_type (name entity-type) :entity_id test-id :stale 0})
                 [kind [entity-type test-id]])))
        (select-keys subjects (keys subject-kinds))))

(deftest ^:synchronized subject-hydration-key-hydrates-the-subject-test
  (testing "the `:subject-hydration-key` of each saved-test spec hydrates the subject that the test names"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (data-testing.test-util/with-subject-cleanup
        (let [db-id    (t2/insert-returning-pk! :model/Database {:name "A" :engine :h2 :details {}})
              subjects (data-testing.test-util/subjects-on! db-id)]
          (doseq [[kind [entity-type test-id]] (up-to-date-tests-of! subjects)]
            (testing (str "the saved test of a " (name kind))
              (let [subject-key (:subject-hydration-key (dependencies/entity-spec entity-type))
                    saved-test  (t2/select-one (dependencies/entity-model entity-type) :toucan/pk test-id)]
                (is (= (subjects kind)
                       (:id (get (t2/hydrate saved-test subject-key) subject-key))))))))))))

(deftest ^:synchronized default-schema-change-marks-saved-tests-of-every-subject-kind-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (data-testing.test-util/with-subject-cleanup
      (let [db-a    (t2/insert-returning-pk! :model/Database {:name "A" :engine :h2 :details {}})
            db-b    (t2/insert-returning-pk! :model/Database {:name "B" :engine :h2 :details {}})
            tests-a (up-to-date-tests-of! (data-testing.test-util/subjects-on! db-a))
            tests-b (up-to-date-tests-of! (data-testing.test-util/subjects-on! db-b))]
        (database/update-databases! [{:id db-a :default_schema "PUBLIC"}])
        (doseq [kind (keys subject-kinds)]
          (testing (str "the saved test of a " (name kind))
            (testing "on database A is marked for recomputation when the default schema of A changes"
              (is (pos? (apply dependency-stale (tests-a kind)))))
            (testing "on database B is not"
              (is (zero? (apply dependency-stale (tests-b kind)))))))))))

(deftest ^:synchronized default-schema-change-statement-count-test
  (testing "the statements that mark saved tests on a default-schema change do not grow with the Databases or tests"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (data-testing.test-util/with-subject-cleanup
        (let [counted (fn [n]
                        (let [db-ids (mapv #(t2/insert-returning-pk! :model/Database {:name (str "counted " %)
                                                                                      :engine :h2 :details {}})
                                           (range n))]
                          (run! (comp up-to-date-tests-of! data-testing.test-util/subjects-on!) db-ids)
                          (events.tu/delivery-statement-count!
                           #(database/update-databases! (mapv (fn [id] {:id id :default_schema "PUBLIC"}) db-ids)))))]
          (counted 1)
          (is (= (counted 2) (counted 6))))))))

(deftest ^:synchronized schemaless-input-without-default-schema-edge-test
  (schemaless-input-edges!
   nil
   (fn [{:keys [db-id card-id table-id test-id]}]
     (deps.test/synchronously-run-dependency-job!)
     (testing "with no default schema recorded, an input without a schema has no edge to a table in a schema"
       (is (= #{[:card card-id]}
              (edges-from :card-test test-id))))
     (database/update-databases! [{:id db-id :default_schema "PUBLIC"}])
     (deps.test/synchronously-run-dependency-job!)
     (testing "after sync records the default schema, the test has the edge"
       (is (= #{[:card card-id] [:table table-id]}
              (edges-from :card-test test-id)))))))

(deftest missing-subject-summary-test
  (testing "a saved test whose subject is gone, as a concurrent delete leaves it, shows its subject as nil"
    (mt/with-temp [:model/Card        {card-id :id}    {:name          "Orders card"
                                                        :dataset_query (data-testing.test-util/table-query :orders)}
                   :model/Segment     {segment-id :id} (data-testing.test-util/from-google-segment)
                   :model/CardTest    card-test        {:card_id card-id :inputs [] :expectations []}
                   :model/SegmentTest segment-test     {:segment_id segment-id :inputs [] :expectations []}]
      (doseq [[entity-type subject-key saved-test subject-id] [[:card-test :card card-test card-id]
                                                               [:segment-test :segment segment-test segment-id]]]
        (testing (str "for a " (name entity-type) ", whose subject is hydrated "
                      (if (= :card subject-key) "with its collection" "without a collection"))
          (let [summary (fn [saved-test]
                          (subject-key (first (#'deps.api/hydrate-with-subjects entity-type subject-key [saved-test]))))
                id-key  (keyword (str (name subject-key) "_id"))]
            (testing "premise: a test whose subject exists shows the subject"
              (is (=? {:id subject-id} (summary saved-test))))
            (is (nil? (summary (assoc saved-test id-key Integer/MAX_VALUE))))))))))

(deftest missing-database-dependencies-test
  (testing (str "a saved test whose subject's Database is gone, as a concurrent delete leaves it, depends on its "
                "subject alone")
    (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}
                   :model/CardTest rows-test     {:card_id      card-id
                                                  :inputs       [(rows-input {:name "ORDERS"})]
                                                  :expectations []}
                   :model/CardTest sql-test      {:card_id      card-id
                                                  :inputs       [(sql-input {:name "ORDERS"} "SELECT * FROM products")]
                                                  :expectations []}]
      (let [dependencies-on (fn [saved-test database-id]
                              (let [spec       (assoc (data-testing.models/saved-test-spec :model/CardTest)
                                                      :database-id (constantly database-id))
                                    [hydrated] (#'data-testing.deps/hydrate spec [saved-test])]
                                (#'data-testing.deps/saved-test-dependencies hydrated)))]
        (testing "with a rows input"
          (testing "premise: on the subject's own Database, the input has an edge to its table"
            (is (= {:card #{card-id} :table #{(mt/id :orders)} :test-fixture #{}}
                   (dependencies-on rows-test (mt/id)))))
          (is (= {:card #{card-id} :table #{} :test-fixture #{}}
                 (dependencies-on rows-test Integer/MAX_VALUE))))
        (testing "with a SQL input"
          (testing "premise: on the subject's own Database, the input has edges to its table and to what its SQL reads"
            (is (= {:card #{card-id} :table #{(mt/id :orders) (mt/id :products)} :test-fixture #{}}
                   (dependencies-on sql-test (mt/id)))))
          (is (= {:card #{card-id} :table #{} :test-fixture #{}}
                 (dependencies-on sql-test Integer/MAX_VALUE))))))))

(deftest ^:synchronized deleted-card-test-uncounted-test
  (testing "GET /graph leaves out of a card's counts a test deleted before the dependency job drops its edges"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (data-testing.test-util/table-query :orders)}
                     :model/CardTest {test-id :id} {:card_id card-id :inputs [(rows-input (table-ref :orders))]
                                                    :expectations []}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (testing "control: the card counts its test"
            (is (= {:question-test 1} (:dependents_count (graph-node :crowberto :card card-id)))))
          (t2/delete! :model/CardTest :id test-id)
          (is (nil? (:dependents_count (graph-node :crowberto :card card-id)))))))))

(deftest ^:synchronized card-test-node-collection-test
  (testing "GET /graph shows a card test's card with its collection's type and namespace, which decide where it links"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Collection {coll-id :id}  {:name "Tested"}
                     :model/Card       {card-id :id}  {:collection_id coll-id
                                                       :dataset_query (data-testing.test-util/table-query :orders)}
                     :model/CardTest   {test-id :id}  {:card_id card-id :inputs [(rows-input (table-ref :orders))]
                                                       :expectations []}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (is (= {:id coll-id :name "Tested" :is_personal false :type nil :namespace nil}
                 (get-in (graph-node :crowberto :card-test test-id) [:data :card :collection]))))))))

(deftest ^:synchronized action-test-node-model-id-test
  (testing "GET /graph shows an action test's action with its model, under which the test's page sits"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [{model-id :id}      {:type          :model
                                               :dataset_query (data-testing.test-util/table-query :categories)}
                          {:keys [action-id]} {}]
          (mt/with-temp [:model/ActionTest {test-id :id} {:action_id    action-id
                                                          :parameters   {"id" 1 "name" "Wood"}
                                                          :inputs       [(data-testing.test-util/categories-input)]
                                                          :expectations []}]
            (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
              (deps.test/synchronously-run-dependency-job!)
              (is (=? {:id action-id :model_id model-id}
                      (get-in (graph-node :crowberto :action-test test-id) [:data :action]))))))))))

(deftest ^:synchronized subject-moved-database-marks-segment-measure-and-transform-tests-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (data-testing.test-util/with-subject-cleanup
      (let [db-a     (t2/insert-returning-pk! :model/Database {:name "A" :engine :h2 :details {}})
            db-b     (t2/insert-returning-pk! :model/Database {:name "B" :engine :h2 :details {}})
            subjects (data-testing.test-util/subjects-on! db-a)
            _        (data-testing.test-util/subjects-on! db-b)
            orders   #(t2/select-one-pk :model/Table :db_id % :name "ORDERS")
            kinds    [:segment :measure :transform]
            tests    (into {}
                           (for [kind kinds
                                 :let [[model entity-type subject-key] (subject-kinds kind)]]
                             [kind [entity-type
                                    (t2/insert-returning-pk! model {subject-key   (subjects kind)
                                                                    :creator_id   (mt/user->id :crowberto)
                                                                    :name         (name kind)
                                                                    :inputs       [(rows-input {:schema "PUBLIC"
                                                                                                :name   "ORDERS"})]
                                                                    :expectations []})]]))
            mp-b     (lib-be/application-database-metadata-provider db-b)
            query-b  (lib/query mp-b (lib.metadata/table mp-b (orders db-b)))]
        (deps.test/synchronously-run-dependency-job!)
        (doseq [kind kinds]
          (testing (str "premise: the test of the " (name kind) " has an edge to the table on its database")
            (is (= #{[kind (subjects kind)] [:table (orders db-a)]}
                   (apply edges-from (tests kind))))))
        (segment/update-segments! [{:id         (:segment subjects)
                                    :table_id   (orders db-b)
                                    :definition (lib/filter query-b (lib/= 1 1))}])
        (measure/update-measures! [{:id         (:measure subjects)
                                    :table_id   (orders db-b)
                                    :definition (lib/aggregate query-b (lib/count))}])
        (transform/update-transforms! [{:id     (:transform subjects)
                                        :source {:type :query :query (lib/native-query mp-b "SELECT * FROM ORDERS")}}])
        (doseq [kind kinds]
          (testing (str "a move of the " (name kind) " to another database marks its test for recomputation")
            (is (pos? (apply dependency-stale (tests kind))))))
        (deps.test/synchronously-run-dependency-job!)
        (doseq [kind kinds]
          (testing (str "after the " (name kind) " moves, its test has an edge to the table on the new database")
            (is (= #{[kind (subjects kind)] [:table (orders db-b)]}
                   (apply edges-from (tests kind))))))))))

(deftest ^:synchronized subject-change-marks-only-saved-tests-test
  (mt/with-premium-features #{:dependencies :transforms-testing}
    (mt/with-temp [:model/Card     {card-id :id}     {:dataset_query (data-testing.test-util/table-query :orders)}
                   :model/Card     {question-id :id} {:dataset_query (card-query card-id)}
                   :model/CardTest {test-id :id}     {:card_id card-id :inputs [] :expectations []}]
      (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
        (deps.test/synchronously-run-dependency-job!)
        (testing "premise: the job leaves the question and the test up to date"
          (is (= [0 0] [(dependency-stale :card question-id) (dependency-stale :card-test test-id)])))
        (card/update-cards! [{:id card-id :dataset_query (data-testing.test-util/table-query :venues)}])
        (testing "a change of a card's query marks the card's test for recomputation"
          (is (pos? (dependency-stale :card-test test-id))))
        (testing "and leaves a question built on the card up to date"
          (is (zero? (dependency-stale :card question-id))))))))

(deftest ^:synchronized saved-test-lists-ignore-card-types-test
  (testing "GET /graph/unreferenced lists a test of a model card when the request names only questions"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-temp [:model/Card     {model-id :id} {:type          :model
                                                     :name          "Model qct"
                                                     :dataset_query (data-testing.test-util/table-query :orders)}
                     :model/CardTest {test-id :id}  {:card_id      model-id
                                                     :name         "Model test qct"
                                                     :inputs       []
                                                     :expectations []}]
        (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
          (deps.test/synchronously-run-dependency-job!)
          (let [listed? #(contains? (apply unreferenced :crowberto :query "qct" :types "card-test" %&)
                                    ["card-test" test-id])]
            (testing "control: without card types"
              (is (true? (listed?))))
            (is (true? (listed? :card-types "question")))))))))

(deftest ^:synchronized graph-hides-saved-tests-and-fixtures-from-users-who-cannot-read-them-test
  (data-testing.test-util/with-transforms-enabled (conj data-testing.test-util/data-analyst-features
                                                        :dependencies :transforms)
    (mt/with-temp [:model/Collection    {open :id}         {}
                   :model/Collection    {secret :id}       {}
                   :model/TestFixture   {fixture-id :id
                                         fixture-eid :entity_id} {:name         "Fixture qvis"
                                                                  :columns      id-columns
                                                                  :fixture_rows [{"id" 1}]}
                   :model/Card          {card-id :id}      {:collection_id open
                                                            :dataset_query (data-testing.test-util/table-query :orders)}
                   :model/Card          {model-id :id}     {:type          :model
                                                            :collection_id secret
                                                            :dataset_query (data-testing.test-util/table-query :orders)}
                   :model/Action        {action-id :id}    {:name                   "Action qvis"
                                                            :type                   :implicit
                                                            :model_id               model-id
                                                            :collection_id          secret
                                                            :parameters             []
                                                            :visualization_settings {}}
                   :model/ImplicitAction _                 {:action_id action-id :kind "row/create"}
                   :model/Segment       {segment-id :id}   (data-testing.test-util/from-google-segment)
                   :model/Measure       {measure-id :id}   (data-testing.test-util/from-google-measure)
                   :model/Transform     {transform-id :id} (data-testing.test-util/id-transform :venues)
                   :model/CardTest      {card-test :id}    {:card_id      card-id
                                                            :name         "Card test qvis"
                                                            :inputs       [(fixture-input (table-ref :orders)
                                                                                          fixture-eid)]
                                                            :expectations []}
                   :model/SegmentTest   {segment-test :id} {:segment_id   segment-id
                                                            :name         "Segment test qvis"
                                                            :inputs       [(rows-input (table-ref :orders))]
                                                            :expectations []}
                   :model/MeasureTest   {measure-test :id} {:measure_id   measure-id
                                                            :name         "Measure test qvis"
                                                            :inputs       [(rows-input (table-ref :orders))]
                                                            :expectations []}
                   :model/TransformTest {transform-test :id} {:transform_id transform-id
                                                              :name         "Transform test qvis"
                                                              :inputs       [(rows-input (table-ref :orders))]
                                                              :expectations []}
                   :model/ActionTest    {action-test :id}  {:action_id    action-id
                                                            :name         "Action test qvis"
                                                            :inputs       [(rows-input (table-ref :orders))]
                                                            :expectations []}]
      (mt/with-model-cleanup [:model/Dependency :model/DependencyStatus]
        (deps.test/synchronously-run-dependency-job!)
        (let [hidden     #{["segment-test" segment-test] ["measure-test" measure-test]
                           ["transform-test" transform-test] ["action-test" action-test]}
              test-types ["card-test" "segment-test" "measure-test" "transform-test" "action-test"]
              listed     (fn [user]
                           (unreferenced user :query "qvis" :types test-types))
              dependents (fn [user]
                           (into #{}
                                 (map (juxt :type :id))
                                 (mt/user-http-request user :get 200 "ee/dependencies/graph/dependents"
                                                       :id (mt/id :orders) :type "table"
                                                       :dependent-types test-types)))
              fixture?   (fn [user]
                           (let [{:keys [nodes edges]} (mt/user-http-request user :get 200 "ee/dependencies/graph"
                                                                             :id card-test :type "card-test")]
                             {:node (boolean (some #(= ["test-fixture" fixture-id] ((juxt :type :id) %)) nodes))
                              :edge (boolean (some #(= "test-fixture" (:to_entity_type %)) edges))}))]
          (testing "control: an admin is shown every test"
            (is (= hidden (set/intersection hidden (listed :crowberto))))
            (is (= hidden (set/intersection hidden (dependents :crowberto)))))
          (mt/with-no-data-perms-for-all-users!
            (perms/set-database-permission! (perms/all-users-group) (mt/id) :perms/view-data :unrestricted)
            (perms/set-table-permission! (perms/all-users-group) (mt/id :orders) :perms/create-queries :query-builder)
            (mt/with-non-admin-groups-no-collection-perms secret
              (perms/grant-collection-read-permissions! (perms/all-users-group) open)
              (testing "a plain user who cannot read a test's subject"
                (testing "premise: is refused the test by the test API"
                  (doseq [[entity-type id] hidden]
                    (testing entity-type
                      (mt/user-http-request :rasta :get 403 (str "ee/" entity-type "/" id)))))
                (testing "is not listed the test by GET /graph/unreferenced"
                  (is (= #{} (set/intersection hidden (listed :rasta)))))
                (testing "is not listed the test by GET /graph/dependents"
                  (is (= #{} (set/intersection hidden (dependents :rasta)))))
                (testing "is refused the test's node by GET /graph"
                  (doseq [[entity-type id] hidden]
                    (testing entity-type
                      (mt/user-http-request :rasta :get 403 "ee/dependencies/graph" :id id :type entity-type)))))
              (testing "control: a plain user is listed the test of a card they can read"
                (is (contains? (listed :rasta) ["card-test" card-test])))
              (testing "a plain user is shown no fixture node or edge in the graph of a test they can read"
                (is (= {:node false :edge false} (fixture? :rasta))))
              (mt/with-data-analyst-role! (mt/user->id :lucky)
                (testing "control: a data analyst is shown the fixture node and its edge"
                  (is (= {:node true :edge true} (fixture? :lucky))))))))))))
