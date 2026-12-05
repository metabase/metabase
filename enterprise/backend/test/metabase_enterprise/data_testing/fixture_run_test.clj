(ns ^:mb/driver-tests metabase-enterprise.data-testing.fixture-run-test
  "Tests whose inputs name a test fixture: a save and a run read the fixture's rows as the same rows written in the test,
  for every test type and for a suite member."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.lib.core :as lib]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- people-columns
  "The `id` and `name` columns of the people table, typed as the current driver spells an integer and a text type."
  []
  (data-testing.test-util/id+name))

(def ^:private people-rows
  [{"id" 1 "name" "abc"}])

(defn- id-column
  "The `id` column of [[people-columns]] alone."
  []
  [(first (people-columns))])

(defn- people-table
  "The people table of the current driver's test data."
  []
  (data-testing.test-util/table-ref :people))

(defn- inline-input
  "An input that writes [[people-rows]] in the test."
  []
  {:table (people-table) :format "rows" :columns (people-columns) :rows people-rows})

(defn- fixture-input
  "An input that names the fixture with `entity-id`, for the people table or for `table`."
  ([entity-id]
   (fixture-input (people-table) entity-id))
  ([table entity-id]
   {:table table :format "fixture" :fixture_id entity-id}))

(def ^:private passing
  "Expectations a card reading `id` and `name` of the people table meets with [[people-rows]]."
  [{:type "empty" :name "no other rows" :sql "SELECT * FROM {{output}} WHERE id <> 1"}])

(defn- native-card
  "A native card reading `id` and `name` of the people table."
  []
  {:name          "People"
   :dataset_query (lib/native-query (mt/metadata-provider)
                                    (str "SELECT id, name FROM " (data-testing.test-util/qualified :people)))})

(defn- card-test-body
  [card-id inputs]
  {:card_id card-id :name "Fixture test" :inputs inputs :expectations passing})

(deftest card-test-with-a-fixture-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (mt/with-temp [:model/Card        {card-id :id}     (native-card)
                     :model/TestFixture {fixture-eid :entity_id} {:name         "people one row"
                                                                  :columns      (people-columns)
                                                                  :fixture_rows people-rows}
                     :model/TestFixture {narrow-eid :entity_id}  {:name         "people ids only"
                                                                  :columns      (id-column)
                                                                  :fixture_rows [{"id" 1}]}]
        (mt/with-model-cleanup [:model/CardTest]
          (testing "control: the same rows written in the test save and pass"
            (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                                      (card-test-body card-id [(inline-input)]))]
              (is (= "passed" (:status (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" test-id "/run")))))))
          (testing "a test whose input names a fixture saves, keeps the reference, and passes"
            (let [{test-id :id :as created} (mt/user-http-request :crowberto :post 200 "ee/card-test"
                                                                  (card-test-body card-id [(fixture-input fixture-eid)]))]
              (is (= [{:table (people-table) :format "fixture" :fixture_id fixture-eid}] (:inputs created)))
              (is (= "passed" (:status (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" test-id "/run")))))))
          (testing "a fixture that lacks a column the card reads is refused as the same rows written in the test are"
            (is (= "card-test.missing-input-columns"
                   (:error-code (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                                      (card-test-body card-id [{:table   (people-table)
                                                                                :format  "rows"
                                                                                :columns (id-column)
                                                                                :rows    [{"id" 1}]}]))))
                "premise: the inline rows are refused")
            (is (= "card-test.missing-input-columns"
                   (:error-code (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                                      (card-test-body card-id [(fixture-input narrow-eid)])))))))))))

(deftest missing-fixture-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (let [missing-eid (u/generate-nano-id)]
        (mt/with-temp [:model/Card     {card-id :id} (native-card)
                       :model/CardTest {test-id :id} (card-test-body card-id [(fixture-input missing-eid)])]
          (testing "saving a test whose input names a fixture this instance lacks is refused, naming the fixture"
            (let [response (mt/user-http-request :crowberto :post 400 "ee/card-test"
                                                 (card-test-body card-id [(fixture-input missing-eid)]))]
              (is (= "card-test.missing-fixture" (:error-code response)))
              (is (str/includes? (:message response) missing-eid))))
          (testing "running a saved test whose fixture is missing is refused, naming the fixture"
            (let [response (mt/user-http-request :crowberto :post 400 (str "ee/card-test/" test-id "/run"))]
              (is (= "card-test.missing-fixture" (:error-code response)))
              (is (str/includes? (:message response) missing-eid)))))))))

(deftest segment-test-with-a-fixture-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (let [[{:keys [columns rows]}] (data-testing.test-util/google-segment-inputs-of-driver)]
        (mt/with-temp [:model/Segment     {segment-id :id}         (data-testing.test-util/from-google-segment)
                       :model/TestFixture {fixture-eid :entity_id} {:name "google and twitter" :columns columns :fixture_rows rows}]
          (mt/with-model-cleanup [:model/SegmentTest]
            (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/segment-test"
                                                      {:segment_id   segment-id
                                                       :name         "Fixture test"
                                                       :inputs       [(fixture-input fixture-eid)]
                                                       :expectations data-testing.test-util/google-segment-expectations})]
              (testing "a segment test whose input names a fixture passes"
                (is (= "passed" (:status (mt/user-http-request :crowberto :post 200
                                                               (str "ee/segment-test/" test-id "/run")))))))))))))

(deftest measure-test-with-a-fixture-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (let [[{:keys [columns rows]}] (data-testing.test-util/google-segment-inputs-of-driver)
            measure-expectations     data-testing.test-util/google-measure-expectations]
        (mt/with-temp [:model/Measure     {measure-id :id}         (data-testing.test-util/from-google-measure)
                       :model/TestFixture {fixture-eid :entity_id}
                       {:name "google and twitter" :columns columns :fixture_rows rows}]
          (mt/with-model-cleanup [:model/MeasureTest]
            (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/measure-test"
                                                      {:measure_id   measure-id
                                                       :name         "Fixture test"
                                                       :inputs       [(fixture-input fixture-eid)]
                                                       :expectations measure-expectations})]
              (testing "a measure test whose input names a fixture passes"
                (is (= "passed" (:status (mt/user-http-request :crowberto :post 200
                                                               (str "ee/measure-test/" test-id "/run")))))))))))))

(deftest measure-test-fixture-read-access-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (let [[{:keys [columns rows]}] (data-testing.test-util/google-segment-inputs-of-driver)]
        (mt/with-temp [:model/Measure     {measure-id :id}                   (data-testing.test-util/from-google-measure)
                       :model/TestFixture {fixture-eid :entity_id}
                       {:name "secret google and twitter" :columns columns :fixture_rows rows}]
          (mt/with-model-cleanup [:model/MeasureTest :model/DataTestRun]
            (let [body       (fn [inputs]
                               {:measure_id   measure-id
                                :name         "Fixture test"
                                :inputs       inputs
                                :expectations data-testing.test-util/google-measure-expectations})
                  {fixture-test-id :id} (mt/user-http-request :crowberto :post 200 "ee/measure-test"
                                                              (body [(fixture-input fixture-eid)]))
                  {inline-test-id :id}  (mt/user-http-request :crowberto :post 200 "ee/measure-test"
                                                              (body (data-testing.test-util/google-segment-inputs-of-driver)))]
              (testing "control: rasta runs a saved measure test whose input does not name a fixture"
                (is (= "passed" (:status (mt/user-http-request :rasta :post 200
                                                               (str "ee/measure-test/" inline-test-id "/run"))))))
              (testing "rasta may not run a saved measure test whose input names a fixture"
                (let [response (mt/user-http-request :rasta :post 403 (str "ee/measure-test/" fixture-test-id "/run"))]
                  (is (= "measure-test.unreadable-fixture" (:error-code response)))))
              (testing "control: crowberto, who reads fixtures, runs the same saved test"
                (is (= "passed" (:status (mt/user-http-request :crowberto :post 200
                                                               (str "ee/measure-test/" fixture-test-id "/run")))))))))))))

(deftest transform-test-with-a-fixture-test
  (mt/test-driver :postgres
    (data-testing.test-util/with-transforms-enabled data-testing.test-util/data-analyst-features
      (mt/with-temp [:model/Transform   {transform-id :id}      (data-testing.test-util/id-transform :people)
                     :model/TestFixture {fixture-eid :entity_id} {:name         "people ids"
                                                                  :columns      (id-column)
                                                                  :fixture_rows [{"id" 1}]}]
        (mt/with-model-cleanup [:model/TransformTest]
          (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/transform-test"
                                                    {:transform_id transform-id
                                                     :name         "Fixture test"
                                                     :inputs       [(fixture-input fixture-eid)]
                                                     :expectations [{:type "empty"
                                                                     :name "only the fixture's row"
                                                                     :sql  (str "SELECT * FROM " (data-testing.test-util/qualified "public" "people_summary") " WHERE id <> 1")}]})]
            (testing "a transform test whose input names a fixture passes"
              (is (= "passed" (:status (mt/user-http-request :crowberto :post 200
                                                             (str "ee/transform-test/" test-id "/run"))))))))))))

(deftest suite-member-with-a-fixture-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (let [missing-eid (u/generate-nano-id)]
        (mt/with-temp [:model/Card        {card-id :id}            (native-card)
                       :model/TestFixture {fixture-eid :entity_id} {:name         "people one row"
                                                                    :columns      (people-columns)
                                                                    :fixture_rows people-rows}
                       :model/CardTest    {pass-id :id pass-eid :entity_id}    (card-test-body card-id [(fixture-input fixture-eid)])
                       :model/CardTest    {broken-id :id broken-eid :entity_id}  (card-test-body card-id [(fixture-input missing-eid)])
                       :model/TestSuite   {suite-id :id}           {}]
          (data-testing.test-util/add-members! suite-id [[:card pass-eid] [:card broken-eid]])
          (try
            (testing "a member that uses a fixture passes, and one whose fixture is missing is refused"
              (is (=? {:status  "failed"
                       :members [{:status "passed" :test_entity_id pass-eid}
                                 {:status "refused" :test_entity_id broken-eid
                                  :error  {:error_code "card-test.missing-fixture"
                                           :message    #(str/includes? % missing-eid)}}]}
                      (mt/user-http-request :crowberto :post 200 (str "ee/test-suite/" suite-id "/run")))))
            (finally
              (t2/delete! :model/DataTestRun :test_type "card" :test_id [:in [pass-id broken-id]]))))))))

(deftest fixture-read-access-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:transforms-testing}
      (mt/with-temp [:model/Card        {card-id :id}                      (native-card)
                     :model/TestFixture {fixture-id :id fixture-eid :entity_id} {:name         "secret people"
                                                                                 :columns      (people-columns)
                                                                                 :fixture_rows [{"id" 1 "name" "SECRET-ALICE"}]}
                     :model/CardTest    {saved-id :id}                     (card-test-body card-id [(fixture-input fixture-eid)])]
        (mt/with-model-cleanup [:model/CardTest :model/DataTestRun]
          (testing "premise: rasta, who cannot enter Data Studio, is refused the fixture by its API"
            (mt/user-http-request :rasta :get 403 (str "ee/test-fixture/" fixture-id)))
          (testing "control: rasta saves and runs a test with the same rows written in it"
            (let [{test-id :id} (mt/user-http-request :rasta :post 200 "ee/card-test"
                                                      (card-test-body card-id [(inline-input)]))]
              (mt/user-http-request :rasta :post 200 (str "ee/card-test/" test-id "/run"))))
          (testing "rasta may not save a test whose input names a fixture"
            (let [response (mt/user-http-request :rasta :post 403 "ee/card-test"
                                                 (card-test-body card-id [(fixture-input fixture-eid)]))]
              (is (= "card-test.unreadable-fixture" (:error-code response)))
              (is (not (str/includes? (str response) "SECRET-ALICE")))))
          (testing "rasta gets the same refusal for a fixture that does not exist, so a refusal does not tell which exist"
            (is (= "card-test.unreadable-fixture"
                   (:error-code (mt/user-http-request :rasta :post 403 "ee/card-test"
                                                      (card-test-body card-id [(fixture-input "no-such-fixture-xxxx")]))))))
          (testing "rasta may not run a saved test whose input names a fixture"
            (let [response (mt/user-http-request :rasta :post 403 (str "ee/card-test/" saved-id "/run"))]
              (is (= "card-test.unreadable-fixture" (:error-code response)))
              (is (not (str/includes? (str response) "SECRET-ALICE")))))
          (testing "control: crowberto, who reads fixtures, runs the same saved test"
            (is (= "passed" (:status (mt/user-http-request :crowberto :post 200 (str "ee/card-test/" saved-id "/run")))))))))))

(deftest action-test-with-a-fixture-test
  (mt/with-premium-features #{:transforms-testing}
    (mt/test-driver :postgres
      (data-testing.test-util/with-actions-test-data-and-a-writable-connection
        (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                          {:keys [action-id]} {}]
          (mt/with-temp [:model/TestFixture {toy-and-food-eid :entity_id} {:name         "toy and food"
                                                                           :columns      (data-testing.test-util/id+name)
                                                                           :fixture_rows [{"id" 1 "name" "Toy"}
                                                                                          {"id" 2 "name" "Food"}]}
                         :model/TestFixture {toy-and-drink-eid :entity_id} {:name         "toy and drink"
                                                                            :columns      (data-testing.test-util/id+name)
                                                                            :fixture_rows [{"id" 1 "name" "Toy"}
                                                                                           {"id" 2 "name" "Drink"}]}]
            (mt/with-model-cleanup [:model/ActionTest :model/DataTestRun]
              (let [categories (data-testing.test-util/table-ref :categories)
                    body       (fn [inputs]
                                 {:action_id    action-id
                                  :name         "Fixture test"
                                  :parameters   {"id" 1 "name" "Wood"}
                                  :inputs       inputs
                                  ;; The action renames category 1 to `Wood Shop`; category 2 must still be `Food`.
                                  :expectations [(data-testing.test-util/categories-named "Wood Shop" "Food")]})
                    run-status (fn [inputs]
                                 (let [{test-id :id} (mt/user-http-request :crowberto :post 200 "ee/action-test" (body inputs))]
                                   (:status (mt/user-http-request :crowberto :post 200
                                                                  (str "ee/action-test/" test-id "/run")))))]
                (testing "control: the same rows written in the test save and pass"
                  (is (= "passed" (run-status [(data-testing.test-util/categories-input)]))))
                (testing "an action test whose input names a fixture saves and keeps the reference"
                  (is (= [{:table categories :format "fixture" :fixture_id toy-and-food-eid}]
                         (:inputs (mt/user-http-request :crowberto :post 200 "ee/action-test"
                                                        (body [(fixture-input categories toy-and-food-eid)]))))))
                (testing "an action test whose input names a fixture runs on the fixture's rows"
                  (is (= "passed" (run-status [(fixture-input categories toy-and-food-eid)])))
                  (is (= "failed" (run-status [(fixture-input categories toy-and-drink-eid)]))
                      "a fixture whose category 2 is not `Food` fails the expectation"))
                (testing "the runs left the real table alone"
                  (is (= [] (data-testing.test-util/renamed-categories "Wood Shop"))))))))))))
