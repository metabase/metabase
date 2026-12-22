(ns ^:mb/driver-tests metabase-enterprise.data-testing.analysis-test
  "The dependency analysis of saved data tests, through the jobs: a test is reported broken when a change upstream of
  it means it can no longer run as written, and fine again when the change is undone."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.analysis :as data-testing.analysis]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.models.action-test :as action-test]
   [metabase-enterprise.data-testing.models.card-test :as card-test]
   [metabase-enterprise.data-testing.models.test-fixture :as test-fixture]
   [metabase-enterprise.data-testing.test-util :as dt.tu]
   [metabase-enterprise.dependencies.analysis-finding :as deps.analysis-finding]
   [metabase-enterprise.dependencies.events :as deps.events]
   [metabase-enterprise.dependencies.models.analysis-finding :as models.analysis-finding]
   [metabase-enterprise.dependencies.models.dependency :as models.dependency]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase.actions.models :as actions.models]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.dependencies.core :as dependencies]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.measures.models.measure :as measure]
   [metabase.queries.models.card :as card]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.segments.models.segment :as segment]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]
   [metabase.transforms.models.transform :as transform.model]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(def ^:private cleanup-models
  [:model/AnalysisFinding :model/AnalysisFindingError :model/AnalysisFindingStatus
   :model/Dependency :model/DependencyStatus])

(defn- run-jobs!
  "Run the dependency job, then the analysis job, until each has nothing left to do, with the premium features in
  force."
  []
  (deps.test/synchronously-run-dependency-job!)
  (deps.test/run-analysis-finding-job!))

(defn- finding
  "The stored finding of the entity `entity-type` `id`: its result, and its errors as their type, the start of their
  detail, and their cause. Nil when it has none."
  [entity-type id]
  (when-let [{:keys [result]} (t2/select-one :model/AnalysisFinding :entity_type entity-type :entity_id id)]
    {:result result
     :errors (into #{}
                   (map (fn [{:keys [error_type error_detail source_entity_type source_entity_id]}]
                          (cond-> {:type error_type :detail error_detail}
                            source_entity_type (assoc :cause [source_entity_type source_entity_id]))))
                   (t2/select :model/AnalysisFindingError :analyzed_entity_type entity-type :analyzed_entity_id id))}))

(defn- people-query
  "An MBQL query of the people table selecting `id`, filtered by `filters`, each a field key of people and a value
  that field must equal."
  [& {:as filters}]
  (let [mp (mt/metadata-provider)]
    (reduce (fn [query [field-key value]]
              (lib/filter query (lib/= (lib.metadata/field mp (mt/id :people field-key)) value)))
            (lib/with-fields (lib/query mp (lib.metadata/table mp (mt/id :people)))
              [(lib.metadata/field mp (mt/id :people :id))])
            filters)))

(def ^:private no-negative-ids
  {:type :empty :name "no negative ids" :sql "SELECT * FROM {{output}} WHERE id < 0"})

(def ^:private no-negative-people-summary-ids
  {:type :empty :name "no negative ids" :sql "SELECT * FROM public.people_summary WHERE id < 0"})

(defn- refusal-detail?
  "Whether `detail` is the message of a missing-input-columns refusal naming `column`."
  [column detail]
  (and (str/starts-with? detail "Test input(s) lack column(s)")
       (str/includes? detail column)))

(deftest ^:synchronized card-subject-edit-test
  (testing (str "a card test is reported broken when its card reads a column its inputs lack, and fine again when "
                "the card is restored")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id card-name :name} {:dataset_query (people-query)}
                         :model/CardTest {test-id :id test-eid :entity_id} {:card_id      card-id
                                                                            :inputs
                                                                            [(dt.tu/people-rows-input "id")]
                                                                            :expectations [no-negative-ids]}]
            (run-jobs!)
            (testing "control: the test as written can run"
              (is (= {:result true :errors #{}} (finding :card-test test-id))))
            (testing "a filter on a column the inputs do not declare leaves the card's result columns as they were"
              (card/update-cards! [{:id card-id :dataset_query (people-query :state "TX")}])
              (run-jobs!)
              (let [{:keys [result errors]} (finding :card-test test-id)]
                (is (false? result))
                (is (=? [{:type :test-refusal :cause [:card card-id]}] (vec errors)))
                (is (refusal-detail? "state" (:detail (first errors)))))
              (testing "and the lint report names the test, as an error, with its card as the cause"
                (let [{:keys [results entities rules]} (mt/user-http-request :crowberto :post 200 "ee/lint" {})]
                  (is (=? [{:rule_id "test-refusal"
                            :message (str "The test can no longer run against card \"" card-name "\": ")
                            :cause   {:type "card" :id card-id}}]
                          (mapv #(update % :message subs 0 (+ 44 (count card-name)))
                                (filter #(= test-eid (:entity_id %)) results))))
                  (is (=? {:type "card-test" :id test-id} (get entities (keyword test-eid))))
                  (is (= "error" (get-in rules [:test-refusal :severity]))))))
            (testing "restoring the card clears the finding"
              (card/update-cards! [{:id card-id :dataset_query (people-query)}])
              (run-jobs!)
              (is (= {:result true :errors #{}} (finding :card-test test-id))))))))))

(deftest ^:synchronized archived-subject-test
  (testing "archiving the card of a broken card test clears its finding, and unarchiving the card reports it again"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query :state "TX")}
                         :model/CardTest {test-id :id} {:card_id      card-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (run-jobs!)
            (testing "premise: the test is broken"
              (is (false? (:result (finding :card-test test-id)))))
            (card/update-cards! [{:id card-id :archived true}])
            (run-jobs!)
            (is (= {:result true :errors #{}} (finding :card-test test-id)))
            (card/update-cards! [{:id card-id :archived false}])
            (run-jobs!)
            (is (false? (:result (finding :card-test test-id))))))))))

(defn- check-edit-and-restore!
  "Check, through the jobs, that the saved test `test-id` of `entity-type` can run, that it is broken after `break!`,
  with an error whose detail satisfies `detail?` and whose cause is `cause`, or none, and that it can run again after
  `restore!`."
  [entity-type test-id cause detail? break! restore!]
  (run-jobs!)
  (testing "control: the test as written can run"
    (is (= {:result true :errors #{}} (finding entity-type test-id))))
  (testing "an edit of the subject breaks the test"
    (break!)
    (run-jobs!)
    (is (=? {:result false :errors [(cond-> {:type :test-refusal :detail detail?}
                                      cause (assoc :cause cause))]}
            (update (finding entity-type test-id) :errors vec)))
    (when-not cause
      (is (not-any? :cause (:errors (finding entity-type test-id))))))
  (testing "restoring the subject clears the finding"
    (restore!)
    (run-jobs!)
    (is (= {:result true :errors #{}} (finding entity-type test-id)))))

(defn- transform-source
  "The source of a query transform of [[people-query]] with `filters`."
  [& filters]
  {:type :query :query (apply people-query filters)})

(deftest ^:synchronized transform-subject-edit-test
  (mt/test-driver :postgres
    (dt.tu/with-transforms-enabled #{:dependencies :transforms :transforms-testing}
      (mt/with-model-cleanup cleanup-models
        (mt/with-temp [:model/Transform     {transform-id :id} (assoc (dt.tu/id-transform :people)
                                                                      :source (transform-source))
                       :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                                :inputs       [(dt.tu/people-rows-input "id")]
                                                                :expectations [no-negative-people-summary-ids]}]
          (check-edit-and-restore!
           :transform-test test-id [:transform transform-id]
           #(refusal-detail? "state" %)
           #(transform.model/update-transforms! [{:id transform-id :source (transform-source :state "TX")}])
           #(transform.model/update-transforms! [{:id transform-id :source (transform-source)}])))))))

(deftest ^:synchronized missing-database-test
  (testing "a test whose subject's database no longer exists is reported broken, with a fixed message"
    (mt/test-driver :postgres
      (dt.tu/with-transforms-enabled #{:dependencies :transforms :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Transform     {transform-id :id} (assoc (dt.tu/id-transform :people)
                                                                        :source (transform-source))
                         :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                                  :inputs       [(dt.tu/people-rows-input "id")]
                                                                  :expectations [no-negative-people-summary-ids]}]
            (run-jobs!)
            (testing "control: the test as written can run"
              (is (= {:result true :errors #{}} (finding :transform-test test-id))))
            ;; no write function points a transform at a database without a row
            (t2/query {:update :transform
                       :set    {:source (json/encode {:type  "query"
                                                      :query {:lib/type "mbql/query" :database Integer/MAX_VALUE
                                                              :stages
                                                              [{:lib/type "mbql.stage/native" :native "SELECT 1"}]}})}
                       :where  [:= :id transform-id]})
            (t2/update! :model/AnalysisFindingStatus {:entity_type "transform-test" :entity_id test-id} {:stale 1})
            (run-jobs!)
            (is (= {:result false
                    :errors #{{:type   :test-refusal
                               :detail "The subject of this test, or its database, no longer exists."
                               :cause  [:transform transform-id]}}}
                   (finding :transform-test test-id)))))))))

(defn- people-filter
  "The definition of a segment of the people whose `field-key` is `value`."
  [field-key value]
  (let [mp (mt/metadata-provider)]
    (lib/filter (lib/query mp (lib.metadata/table mp (mt/id :people)))
                (lib/= (lib.metadata/field mp (mt/id :people field-key)) value))))

(deftest ^:synchronized segment-subject-edit-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-model-cleanup cleanup-models
        (mt/with-temp [:model/Segment     {segment-id :id} (dt.tu/from-google-segment)
                       :model/SegmentTest {test-id :id}    {:segment_id   segment-id
                                                            :inputs       (dt.tu/google-segment-inputs-of-driver)
                                                            :expectations dt.tu/google-segment-expectations}]
          (check-edit-and-restore!
           :segment-test test-id [:segment segment-id]
           #(refusal-detail? "state" %)
           #(segment/update-segments! [{:id segment-id :definition (people-filter :state "TX")}])
           #(segment/update-segments! [{:id segment-id :definition (people-filter :source "Google")}])))))))

(deftest ^:synchronized segment-cause-listed-test
  (testing (str "a broken segment test names its segment as the cause, which the breaking list, the segment's broken "
                "dependents and the lint report show")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Segment     {segment-id :id} (assoc (dt.tu/from-google-segment)
                                                                    :definition (people-filter :state "TX"))
                         :model/SegmentTest {test-id :id test-eid :entity_id}
                         {:segment_id   segment-id
                          :inputs       (dt.tu/google-segment-inputs-of-driver)
                          :expectations dt.tu/google-segment-expectations}]
            (run-jobs!)
            (testing "premise: the test is broken"
              (is (false? (:result (finding :segment-test test-id)))))
            (testing "the breaking list, with its default types, holds the segment"
              (is (some #(= {:type "segment" :id segment-id} (select-keys % [:type :id]))
                        (:data (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/breaking")))))
            (testing "the segment's broken dependents are its test"
              (is (= [{:type "segment-test" :id test-id}]
                     (map #(select-keys % [:type :id])
                          (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/broken"
                                                :id segment-id :type "segment")))))
            (testing "the lint report names the segment as the cause"
              (is (=? [{:rule_id "test-refusal" :cause {:type "segment" :id segment-id}}]
                      (filter #(= test-eid (:entity_id %))
                              (:results (mt/user-http-request :crowberto :post 200 "ee/lint" {}))))))))))))

(defn- people-count-where
  "The definition of a measure counting the people whose `field-key` is `value`."
  [field-key value]
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :people)))
                   (lib/count-where (lib/= (lib.metadata/field mp (mt/id :people field-key)) value)))))

(deftest ^:synchronized measure-subject-edit-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-model-cleanup cleanup-models
        (mt/with-temp [:model/Measure     {measure-id :id} (dt.tu/from-google-measure)
                       :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                            :inputs       (dt.tu/google-segment-inputs-of-driver)
                                                            :expectations dt.tu/google-measure-expectations}]
          (check-edit-and-restore!
           :measure-test test-id [:measure measure-id]
           #(refusal-detail? "state" %)
           #(measure/update-measures! [{:id measure-id :definition (people-count-where :state "TX")}])
           #(measure/update-measures! [{:id measure-id :definition (people-count-where :source "Google")}])))))))

(deftest ^:synchronized action-subject-edit-test
  (mt/test-driver :postgres
    (dt.tu/with-actions-test-data-and-a-writable-connection
      (mt/with-additional-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-actions [_                   {:type :model :dataset_query (dt.tu/table-query :categories)}
                            {:keys [action-id]} {}]
            (mt/with-temp [:model/ActionTest {test-id :id} {:action_id    action-id
                                                            :parameters   {"id" 1 "name" "Wood"}
                                                            :inputs       [(dt.tu/categories-input)]
                                                            :expectations
                                                            [(dt.tu/categories-named "Wood Shop" "Food")]}]
              (let [query (:dataset_query (t2/select-one :model/QueryAction :action_id action-id))
                    sql   "UPDATE public.venues SET name = 'x' WHERE id = {{id}}"]
                (check-edit-and-restore!
                 :action-test test-id [:action action-id]
                 #(str/includes? % "venues")
                 #(actions.models/update-action! action-id {:dataset_query (lib/with-native-query query sql)} nil)
                 #(actions.models/update-action! action-id {:dataset_query query} nil))))))))))

(defn- analysis-stale
  "The count of writes that the AnalysisFindingStatus of the entity `entity-type` `id` has not been analyzed since."
  [entity-type id]
  (t2/select-one-fn :stale :model/AnalysisFindingStatus :entity_type entity-type :entity_id id))

(deftest ^:synchronized model-moved-database-implicit-action-analysis-test
  (testing "when a model moves to another database, the analysis of the tests of its implicit actions is marked stale"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-temp [:model/Database {other-db :id}         {:engine :h2 :default_schema "PUBLIC" :details {}}
                       :model/Table    {other-categories :id} {:db_id other-db :schema "PUBLIC" :name "CATEGORIES"
                                                               :active true}]
          (mt/with-actions [{model-id :id}      {:type          :model
                                                 :dataset_query (dt.tu/table-query :categories)}
                            {:keys [action-id]} {:type :implicit :kind "row/create"}]
            (mt/with-temp [:model/ActionTest {test-id :id} {:action_id    action-id
                                                            :name         "implicit action test"
                                                            :inputs       [(dt.tu/categories-input)]
                                                            :expectations []}]
              (mt/with-model-cleanup cleanup-models
                (run-jobs!)
                (testing "premise: the analysis job analyzed the test"
                  (is (zero? (analysis-stale :action-test test-id))))
                (let [mp (lib-be/application-database-metadata-provider other-db)]
                  (card/update-cards! [{:id            model-id
                                        :dataset_query (lib/query mp (lib.metadata/table mp other-categories))}]))
                (is (pos? (analysis-stale :action-test test-id)))
                (testing "and the analysis job analyzes it"
                  (run-jobs!)
                  (is (zero? (analysis-stale :action-test test-id)))
                  (is (some? (finding :action-test test-id))))))))))))

(deftest ^:synchronized own-edit-test
  (testing "an edit of a broken test's inputs that adds no edge re-analyzes it"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query :state "TX")}
                         :model/CardTest {test-id :id} {:card_id      card-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (run-jobs!)
            (testing "control: the test's input lacks a column the card reads"
              (is (false? (:result (finding :card-test test-id)))))
            (testing "declaring the column, an edit that keeps the input's table, clears the finding"
              (card-test/update-card-tests! [{:id test-id :inputs [(dt.tu/people-rows-input "id" "state")]}])
              (run-jobs!)
              (is (= {:result true :errors #{}} (finding :card-test test-id))))))))))

(deftest ^:synchronized own-expectations-edit-test
  (testing "an edit of a test's own expectations or `now` re-analyzes it"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest {test-id :id} {:card_id      card-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (run-jobs!)
            (testing "control: the test as written can run"
              (is (= {:result true :errors #{}} (finding :card-test test-id))))
            (testing "an expectation whose SQL does not parse makes the test broken"
              (card-test/update-card-tests! [{:id test-id
                                              :expectations [(assoc no-negative-ids :sql "SELEC FROM WHERE (")]}])
              (run-jobs!)
              (is (=? {:result false :errors [{:type :test-refusal :cause [:card card-id]}]}
                      (update (finding :card-test test-id) :errors vec))))
            (testing "restoring the expectation clears the finding"
              (card-test/update-card-tests! [{:id test-id :expectations [no-negative-ids]}])
              (run-jobs!)
              (is (= {:result true :errors #{}} (finding :card-test test-id))))
            (testing "an edit of `now` marks the test for analysis"
              (card-test/update-card-tests! [{:id test-id :now "2026-10-13T00:00:00Z"}])
              (is (pos? (analysis-stale :card-test test-id))))))))))

(deftest ^:synchronized own-parameters-edit-test
  (testing "an edit of an action test's parameters marks it for analysis"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [_                   {:type :model :dataset_query (dt.tu/table-query :categories)}
                          {:keys [action-id]} {}]
          (mt/with-temp [:model/ActionTest {test-id :id} {:action_id    action-id
                                                          :parameters   {"id" 1 "name" "Wood"}
                                                          :inputs       [(dt.tu/categories-input)]
                                                          :expectations []}]
            (mt/with-model-cleanup cleanup-models
              (run-jobs!)
              (testing "premise: nothing waits to be analyzed"
                (is (zero? (analysis-stale :action-test test-id))))
              (action-test/update-action-tests! [{:id test-id :parameters {"id" 2 "name" "Wood"}}])
              (is (pos? (analysis-stale :action-test test-id))))))))))

(deftest ^:synchronized transform-target-edit-test
  (testing (str "a transform test is reported broken when its transform's target no longer names the table its "
                "expectations read")
    (mt/test-driver :postgres
      (dt.tu/with-transforms-enabled #{:dependencies :transforms :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Transform     {transform-id :id target :target} (assoc (dt.tu/id-transform :people)
                                                                                       :source (transform-source))
                         :model/TransformTest {test-id :id}
                         {:transform_id transform-id
                          :inputs       [(dt.tu/people-rows-input "id")]
                          :expectations [no-negative-people-summary-ids]}]
            (check-edit-and-restore!
             :transform-test test-id [:transform transform-id]
             #(str/includes? % "public.people_summary")
             #(transform.model/update-transforms! [{:id transform-id :target (assoc target :name "people_summary_2")}])
             #(transform.model/update-transforms! [{:id transform-id :target target}]))))))))

(defn- fixture
  "A fixture named `fixture-name` with the columns named `column-names` and no rows."
  [fixture-name & column-names]
  {:name         fixture-name
   :creator_id   (mt/user->id :crowberto)
   :columns      (mapv (fn [column-name] {:name column-name :cast_type "INTEGER"}) column-names)
   :rows         []})

(defn- fixture-input
  "An input standing in for the people table with the rows of the fixture whose entity id is `fixture-eid`."
  [fixture-eid]
  {:table {:schema "public" :name "people"} :format :fixture :fixture_id fixture-eid})

(deftest ^:synchronized fixture-test
  (mt/test-driver :postgres
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-model-cleanup (into [:model/TestFixture] cleanup-models)
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (people-query)}]
          (let [[{fixture-id :id fixture-eid :entity_id}]
                (test-fixture/create-test-fixtures! [(fixture "people" "id")])]
            (mt/with-temp [:model/CardTest {test-id :id} {:card_id      card-id
                                                          :inputs       [(fixture-input fixture-eid)]
                                                          :expectations [no-negative-ids]}]
              (run-jobs!)
              (testing "control: the test of a fixture that holds every column the card reads can run"
                (is (= {:result true :errors #{}} (finding :card-test test-id))))
              (testing "a fixture whose columns no longer hold one the card reads breaks the test"
                (test-fixture/update-test-fixtures! [{:id fixture-id :columns [{:name "other" :cast_type "INTEGER"}]}])
                (run-jobs!)
                (is (false? (:result (finding :card-test test-id)))))
              (testing "a deleted fixture breaks the test"
                (test-fixture/update-test-fixtures! [{:id fixture-id :columns [{:name "id" :cast_type "INTEGER"}]}])
                (run-jobs!)
                (is (true? (:result (finding :card-test test-id))))
                (test-fixture/delete-test-fixtures! [fixture-id])
                (run-jobs!)
                (is (=? {:result false
                         :errors [{:type :test-refusal :detail #(str/includes? % fixture-eid) :cause [:card card-id]}]}
                        (update (finding :card-test test-id) :errors vec)))))))))))

(deftest ^:synchronized late-fixture-test
  (testing "a test that names a fixture this instance lacks is broken, and fine once the fixture is created"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup (into [:model/TestFixture] cleanup-models)
          (let [fixture-eid "abcdefghijklmnopqrstu"]
            (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                           :model/CardTest {test-id :id} {:card_id      card-id
                                                          :inputs       [(fixture-input fixture-eid)]
                                                          :expectations [no-negative-ids]}]
              (run-jobs!)
              (is (false? (:result (finding :card-test test-id))))
              (test-fixture/create-test-fixtures! [(assoc (fixture "people" "id") :entity_id fixture-eid)])
              (run-jobs!)
              (is (= {:result true :errors #{}} (finding :card-test test-id))))))))))

(deftest ^:synchronized late-fixture-statement-count-test
  (testing "creating fixtures marks the tests that name them with statements that do not grow with the fixtures"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup [:model/TestFixture]
          (let [create! (fn [n]
                          (deps.test/app-db-statements
                           #(test-fixture/create-test-fixtures! (mapv (fn [i] (fixture (str "f" i) "id")) (range n)))))]
            (create! 1)
            (is (= (count (create! 2)) (count (create! 6))))))))))

(deftest ^:synchronized analysis-statement-count!-test
  (testing "the analysis job analyzes saved tests with statements that do not grow with the tests, apart from the
            query processor's read of the remapped databases, which is not counted"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup (into [:model/CardTest] cleanup-models)
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (people-query :state "TX")}]
            (let [statements (fn [n]
                               (t2/delete! :model/CardTest :card_id card-id)
                               (t2/insert! :model/CardTest
                                           (vec (for [i (range n)]
                                                  {:card_id      card-id
                                                   :creator_id   (mt/user->id :crowberto)
                                                   :name         (str "test " i)
                                                   :inputs       [(dt.tu/people-rows-input "id")]
                                                   :expectations [no-negative-ids]})))
                               (deps.test/synchronously-run-dependency-job!)
                               (remove #(re-find #"(?i)table_remapping" %)
                                       (deps.test/app-db-statements deps.test/run-analysis-finding-job!)))]
              (statements 1)
              (is (= (count (statements 2)) (count (statements 6)))))))))))

(deftest ^:synchronized environment-refusal-test
  (testing "a test whose database cannot run tests is not reported broken"
    ;; both cases in the Postgres run, so that the control and the case under test run together
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (let [inputs       [(dt.tu/people-rows-input "id")]
                expectations [no-negative-ids]
                finding-of   (fn []
                               (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query :state "TX")}
                                              :model/CardTest {test-id :id} {:card_id      card-id
                                                                             :inputs       inputs
                                                                             :expectations expectations}]
                                 (run-jobs!)
                                 (finding :card-test test-id)))]
            (testing "control: on Postgres, the test of a card that reads a column the inputs lack is broken"
              (is (false? (:result (finding-of)))))
            (testing "on H2, whose driver runs no test, the same test is not"
              (mt/with-driver :h2
                (is (= {:result true :errors #{}} (finding-of)))))))))))

(defn- analyzed-among!
  "The `[entity-type id]` among `entities` that `thunk` analyzes."
  [entities thunk]
  (let [analyzed (atom #{})
        upsert!  (mt/original-fn #'models.analysis-finding/upsert-analyses!)]
    (mt/with-dynamic-fn-redefs [models.analysis-finding/upsert-analyses!
                                (fn [entity-type id->analysis]
                                  (swap! analyzed into (map (fn [id] [entity-type id])) (keys id->analysis))
                                  (upsert! entity-type id->analysis))]
      (thunk))
    (into #{} (filter (set entities)) @analyzed)))

(deftest ^:synchronized analysis-version-test
  (testing "a new version of the analysis of tests re-analyzes the tests and nothing else"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest {test-id :id} {:card_id      card-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (run-jobs!)
            (let [entities [[:card card-id] [:card-test test-id]]]
              (testing "control: with nothing changed, nothing is analyzed again"
                (is (= #{} (analyzed-among! entities run-jobs!))))
              (let [version (data-testing.analysis/analysis-version)]
                (mt/with-dynamic-fn-redefs [data-testing.analysis/analysis-version (constantly (+ 2 version))]
                  (is (= #{[:card-test test-id]} (analyzed-among! entities run-jobs!))))))))))))

(deftest ^:synchronized feature-test
  (testing (str "while the token lacks the data-testing feature, no test has a finding; when the feature returns, "
                "every test is analyzed again")
    (mt/test-driver :postgres
      (mt/with-model-cleanup cleanup-models
        (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query :state "TX")}
                       :model/CardTest {test-id :id} {:card_id      card-id
                                                      :inputs       [(dt.tu/people-rows-input "id")]
                                                      :expectations [no-negative-ids]}]
          (mt/with-premium-features #{:dependencies :transforms-testing}
            (run-jobs!)
            (is (false? (:result (finding :card-test test-id)))))
          (mt/with-premium-features #{:dependencies}
            (run-jobs!)
            (is (nil? (finding :card-test test-id)))
            (is (not (t2/exists? :model/AnalysisFindingStatus :entity_type "card-test" :entity_id test-id))))
          (mt/with-premium-features #{:dependencies :transforms-testing}
            (run-jobs!)
            (is (false? (:result (finding :card-test test-id))))))))))

(deftest ^:synchronized router-database-test
  (testing "a test that can run, of a card on a Router Database, is not reported broken"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing :database-routing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/DatabaseRouter _             {:database_id (mt/id) :user_attribute "db_name"}
                         :model/Card           {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest       {test-id :id} {:card_id      card-id
                                                              :inputs       [(dt.tu/people-rows-input "id")]
                                                              :expectations [no-negative-ids]}]
            (run-jobs!)
            (is (= {:result true :errors #{}} (finding :card-test test-id)))
            (testing "and the lint report, which drains the analysis as an admin, agrees"
              (mt/user-http-request :crowberto :post 200 "ee/lint" {})
              (is (= {:result true :errors #{}} (finding :card-test test-id))))))))))

(deftest ^:synchronized archived-subject-checked-first-test
  (testing "the test of an archived segment is not reported broken when the segment's table goes inactive"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Segment     {segment-id :id} (assoc (dt.tu/from-google-segment)
                                                                    :archived true)
                         :model/SegmentTest {test-id :id} {:segment_id   segment-id
                                                           :inputs       [(dt.tu/people-rows-input "id" "source")]
                                                           :expectations [no-negative-ids]}]
            (run-jobs!)
            (testing "control: the test of an archived segment is not broken"
              (is (= {:result true :errors #{}} (finding :segment-test test-id))))
            (let [people-id (mt/id :people)
                  after     (try
                              (t2/update! :model/Table :id people-id {:active false})
                              (t2/update! :model/AnalysisFindingStatus {:entity_type "segment-test" :entity_id test-id}
                                          {:stale 1})
                              (deps.test/run-analysis-finding-job!)
                              (finding :segment-test test-id)
                              (finally
                                (t2/update! :model/Table :id people-id {:active true})))]
              (is (= {:result true :errors #{}} after)))))))))

(deftest ^:synchronized lint-leaves-out-tests-of-archived-subjects-test
  (testing "the lint report leaves out a test whose subject is archived, even when the jobs gave up on it"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest {test-id :id test-eid :entity_id} {:card_id      card-id
                                                                            :inputs
                                                                            [(dt.tu/people-rows-input "id")]
                                                                            :expectations [no-negative-ids]}]
            (run-jobs!)
            (t2/update! :model/DependencyStatus {:entity_type "card-test" :entity_id test-id} {:terminal true})
            (let [linted? #(boolean (some (comp #{test-eid} :entity_id)
                                          (:results (mt/user-http-request :crowberto :post 200 "ee/lint" {}))))]
              (testing "control: lint reports the test the jobs gave up on"
                (is (linted?)))
              (card/update-cards! [{:id card-id :archived true}])
              (is (not (linted?))))))))))

(deftest ^:synchronized lint-leaves-out-tests-of-internal-subjects-test
  (testing "the lint report leaves out a test whose subject is internal content, even when the jobs gave up on it"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest {test-id :id test-eid :entity_id} {:card_id      card-id
                                                                            :inputs
                                                                            [(dt.tu/people-rows-input "id")]
                                                                            :expectations [no-negative-ids]}]
            (run-jobs!)
            (t2/update! :model/DependencyStatus {:entity_type "card-test" :entity_id test-id} {:terminal true})
            (let [linted? #(boolean (some (comp #{test-eid} :entity_id)
                                          (:results (mt/user-http-request :crowberto :post 200 "ee/lint" {}))))]
              (testing "control: lint reports the test the jobs gave up on"
                (is (linted?)))
              (t2/update! :model/Card :id card-id {:creator_id config/internal-mb-user-id})
              (is (not (linted?))))))))))

(deftest ^:synchronized newer-analysis-version-test
  (testing (str "the job leaves alone an analysis that a newer version of its logic recorded, as a node not yet "
                "upgraded in a rolling deploy must")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest {test-id :id} {:card_id      card-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (run-jobs!)
            (let [entities [[:card card-id] [:card-test test-id]]]
              (doseq [[entity-type id] entities]
                (t2/update! :model/AnalysisFindingStatus {:entity_type (name entity-type) :entity_id id}
                            {:analysis_version (inc (models.analysis-finding/analysis-version entity-type))}))
              (is (= #{} (analyzed-among! entities run-jobs!))))))))))

(deftest ^:synchronized lint-without-feature-test
  (testing (str "while the token lacks the data-testing feature, the lint report names no saved test, even one the "
                "jobs gave up on")
    (mt/test-driver :postgres
      (mt/with-model-cleanup cleanup-models
        (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query :state "TX")}
                       :model/CardTest {test-id :id test-eid :entity_id} {:card_id      card-id
                                                                          :inputs       [(dt.tu/people-rows-input "id")]
                                                                          :expectations [no-negative-ids]}]
          (let [linted? #(boolean (some (comp #{test-eid} :entity_id)
                                        (:results (mt/user-http-request :crowberto :post 200 "ee/lint" {}))))]
            (mt/with-premium-features #{:dependencies :transforms-testing}
              (run-jobs!)
              (t2/update! :model/DependencyStatus {:entity_type "card-test" :entity_id test-id} {:terminal true})
              (testing "control: with the feature, lint names the test"
                (is (linted?))))
            (mt/with-premium-features #{:dependencies}
              (is (not (linted?))))))))))

(deftest ^:synchronized unreadable-subject-fails-alone-test
  (testing (str "a test whose subject cannot be read gets a failed finding, and the other tests of its batch and of "
                "later types are analyzed")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card        {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest    {bad-id :id}  {:card_id      card-id
                                                           :inputs       [(dt.tu/people-rows-input "id")]
                                                           :expectations [no-negative-ids]}
                         :model/CardTest    {good-id :id} {:card_id      card-id
                                                           :inputs       [(dt.tu/people-rows-input "id")]
                                                           :expectations [no-negative-ids]}
                         :model/Segment     {segment-id :id} (dt.tu/from-google-segment)
                         :model/SegmentTest {segment-test-id :id} {:segment_id   segment-id
                                                                   :inputs
                                                                   [(dt.tu/people-rows-input "id" "source")]
                                                                   :expectations [no-negative-ids]}]
            (deps.test/synchronously-run-dependency-job!)
            (let [with-subjects (mt/original-fn #'data-testing.analysis/with-subjects)]
              (mt/with-dynamic-fn-redefs [data-testing.analysis/with-subjects
                                          (fn [test-spec saved-tests]
                                            (when (some (comp #{bad-id} :id) saved-tests)
                                              (throw (ex-info "Unreadable subject" {})))
                                            (with-subjects test-spec saved-tests))]
                (deps.test/run-analysis-finding-job!)))
            (is (=? {:result false :errors #{{:type :validation-exception-error :detail "Unreadable subject"}}}
                    (finding :card-test bad-id)))
            (is (= {:result true :errors #{}} (finding :card-test good-id)))
            (is (= {:result true :errors #{}} (finding :segment-test segment-test-id)))))))))

(deftest ^:synchronized refusal-detail-for-readers-test
  (testing "a reader of a test's subject who is neither admin nor data analyst sees a fixed message for its refusal"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing :advanced-permissions}
        (mt/with-model-cleanup cleanup-models
          (let [fixture-eid "zyxwvutsrqponmlkjihgf"]
            (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                           :model/CardTest _             {:card_id      card-id
                                                          :inputs       [(fixture-input fixture-eid)]
                                                          :expectations [no-negative-ids]}]
              (run-jobs!)
              (let [breaking (fn [user]
                               (->> (mt/user-http-request user :get 200 "ee/dependencies/graph/breaking" :types "card")
                                    :data
                                    (filter #(= card-id (:id %)))
                                    (mapcat :dependents_errors)
                                    (map :error_detail)))
                    full?    (fn [details] (and (seq details) (every? #(str/includes? % fixture-eid) details)))
                    fixed?   (fn [details] (and (seq details) (not-any? #(str/includes? % fixture-eid) details)))]
                (testing "an admin sees the refusal"
                  (is (full? (breaking :crowberto))))
                (testing "a data analyst sees the refusal"
                  (mt/with-data-analyst-role! (mt/user->id :lucky)
                    (is (full? (breaking :lucky)))))
                (testing "a reader who is neither sees a fixed message"
                  (is (fixed? (breaking :rasta))))))))))))

(deftest ^:synchronized upstream-card-edit-test
  (testing "a card test is reported broken when a card its card reads comes to read a column the inputs lack"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {a-id :id} {:dataset_query (people-query)}
                         :model/Card     {b-id :id} {:dataset_query (let [mp (mt/metadata-provider)]
                                                                      (lib/query mp (lib.metadata/card mp a-id)))}
                         :model/CardTest {test-id :id} {:card_id      b-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (run-jobs!)
            (testing "control: the test as written can run"
              (is (= {:result true :errors #{}} (finding :card-test test-id))))
            (card/update-cards! [{:id a-id :dataset_query (people-query :state "TX")}])
            (run-jobs!)
            (is (false? (:result (finding :card-test test-id))))
            (card/update-cards! [{:id a-id :dataset_query (people-query)}])
            (run-jobs!)
            (is (= {:result true :errors #{}} (finding :card-test test-id)))))))))

(deftest ^:synchronized upstream-edit-walk-test
  (testing (str "an edit of a card walks the dependency graph for the analysis of saved tests only while a saved "
                "test has an analysis status")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (let [walk  (mt/original-fn #'models.dependency/transitive-dependents)
                walks (fn [card-id state]
                        (let [n (atom 0)]
                          (mt/with-dynamic-fn-redefs [models.dependency/transitive-dependents (fn [& args]
                                                                                                (swap! n inc)
                                                                                                (apply walk args))]
                            (card/update-cards! [{:id card-id :dataset_query (people-query :state state)}]))
                          @n))]
            (mt/with-temp [:model/Card {a-id :id} {:dataset_query (people-query)}
                           :model/Card {b-id :id} {:dataset_query (let [mp (mt/metadata-provider)]
                                                                    (lib/query mp (lib.metadata/card mp a-id)))}]
              (run-jobs!)
              (testing "premise: no saved test has an analysis status"
                (is (not (t2/exists? :model/AnalysisFindingStatus :entity_type [:like "%-test"]))))
              (is (zero? (walks a-id "TX")))
              (mt/with-temp [:model/CardTest _ {:card_id      b-id
                                                :inputs       [(dt.tu/people-rows-input "id")]
                                                :expectations [no-negative-ids]}]
                (run-jobs!)
                (testing "control: once a card test has a status, the edit walks the graph"
                  (is (pos? (walks a-id "CA"))))))))))))

(deftest ^:synchronized edits-before-backlog-test
  (testing "a batch takes an edited entity before saved tests that have no status yet, as after the upgrade"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Segment  {segment-id :id} (dt.tu/from-google-segment)
                         :model/Card     {card-id :id}    {:dataset_query (people-query)}
                         :model/CardTest _                {:card_id card-id :inputs [(dt.tu/people-rows-input "id")]
                                                           :expectations [no-negative-ids]}
                         :model/CardTest _                {:card_id card-id :inputs [(dt.tu/people-rows-input "id")]
                                                           :expectations [no-negative-ids]}
                         :model/CardTest _                {:card_id card-id :inputs [(dt.tu/people-rows-input "id")]
                                                           :expectations [no-negative-ids]}]
            (run-jobs!)
            (t2/delete! :model/AnalysisFindingStatus :entity_type "card-test")
            (segment/update-segments! [{:id segment-id :definition (people-filter :state "TX")}])
            (deps.test/synchronously-run-dependency-job!)
            (let [take! #(update-vals (#'deps.analysis-finding/take-pending-statuses! % {}) (partial mapv :entity_id))]
              (testing "premise: the card tests have no status and the segment's counts a write"
                (is (zero? (t2/count :model/AnalysisFindingStatus :entity_type "card-test")))
                (is (pos? (analysis-stale "segment" segment-id))))
              (is (= [segment-id] (:segment (take! 2)))))))))))

(deftest ^:synchronized upstream-segment-edit-test
  (testing "a card test is reported broken when a segment its card filters by comes to read a column the inputs lack"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Segment  {segment-id :id} (assoc (dt.tu/from-google-segment)
                                                                 :definition (people-filter :id 1))
                         :model/Card     {card-id :id}    {:dataset_query
                                                           (let [mp (mt/metadata-provider)]
                                                             (lib/filter (people-query)
                                                                         (lib.metadata/segment mp segment-id)))}
                         :model/CardTest {test-id :id}    {:card_id      card-id
                                                           :inputs       [(dt.tu/people-rows-input "id")]
                                                           :expectations [no-negative-ids]}]
            (run-jobs!)
            (testing "control: the test as written can run"
              (is (= {:result true :errors #{}} (finding :card-test test-id))))
            (segment/update-segments! [{:id segment-id :definition (people-filter :state "TX")}])
            (run-jobs!)
            (is (false? (:result (finding :card-test test-id))))))))))

(deftest ^:synchronized default-schema-change-test
  (testing "a change of a database's default schema re-analyzes the tests on it"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest {test-id :id} {:card_id      card-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (run-jobs!)
            (let [default-schema (t2/select-one-fn :default_schema :model/Database :id (mt/id))]
              (try
                (testing "premise: nothing waits to be analyzed"
                  (is (zero? (analysis-stale :card-test test-id))))
                (database/update-databases! [{:id (mt/id) :default_schema "elsewhere"}])
                (is (pos? (analysis-stale :card-test test-id)))
                (finally
                  (database/update-databases! [{:id (mt/id) :default_schema default-schema}]))))))))))

(deftest ^:synchronized database-settings-change-test
  (testing (str "a change of a database's settings, which hold whether its actions are on, re-analyzes the action "
                "tests on it")
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (mt/with-actions-test-data-and-actions-enabled
        (mt/with-actions [_                   {:type :model :dataset_query (dt.tu/table-query :categories)}
                          {:keys [action-id]} {}]
          (mt/with-temp [:model/ActionTest {test-id :id} {:action_id    action-id
                                                          :parameters   {"id" 1 "name" "Wood"}
                                                          :inputs       [(dt.tu/categories-input)]
                                                          :expectations []}]
            (mt/with-model-cleanup cleanup-models
              (run-jobs!)
              (testing "premise: nothing waits to be analyzed"
                (is (zero? (analysis-stale :action-test test-id))))
              (let [settings (t2/select-one-fn :settings :model/Database :id (mt/id))]
                (database/update-databases! [{:id (mt/id) :settings (assoc settings :database-enable-actions false)}]))
              (is (pos? (analysis-stale :action-test test-id))))))))))

(deftest ^:synchronized table-deactivated-test
  (testing "a segment test is reported broken when its segment's table goes inactive, and fine again when it returns"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Segment     {segment-id :id} (dt.tu/from-google-segment)
                         :model/SegmentTest {test-id :id}    {:segment_id   segment-id
                                                              :inputs       (dt.tu/google-segment-inputs-of-driver)
                                                              :expectations dt.tu/google-segment-expectations}]
            (run-jobs!)
            (testing "control: the test as written can run"
              (is (= {:result true :errors #{}} (finding :segment-test test-id))))
            (let [people-id (mt/id :people)]
              (try
                (table/update-tables! [{:id people-id :active false}])
                (run-jobs!)
                (is (false? (:result (finding :segment-test test-id))))
                (finally
                  (table/update-tables! [{:id people-id :active true}])))
              (run-jobs!)
              (is (= {:result true :errors #{}} (finding :segment-test test-id))))))))))

(defn- analysis-statement-count!
  "The count of app DB statements, apart from the query processor's read of the remapped tables, with which the
  analysis job analyzes `n` saved tests of `model`, the `i`th of them the row `(test-row i)`."
  [model test-row n]
  (let [ids (t2/insert-returning-pks! model (mapv #(merge {:creator_id (mt/user->id :crowberto) :name (str "test " %)}
                                                          (test-row %))
                                                  (range n)))]
    (try
      (deps.test/synchronously-run-dependency-job!)
      ;; Keep the once-a-minute settings poll outside the statement count.
      (setting/restore-cache-if-needed! :force-check? true)
      (u/prog1 (count (remove #(re-find #"(?i)table_remapping" %)
                              (deps.test/app-db-statements deps.test/run-analysis-finding-job!)))
        (is (= (set ids)
               (t2/select-fn-set :entity_id :model/AnalysisFinding
                                 :entity_type (dependencies/model-type model) :entity_id [:in ids]))
            "Every new test has an analysis finding"))
      (finally
        (t2/delete! model :id [:in ids])))))

(defn- check-statements-do-not-grow!
  "Check that the analysis job analyzes 2 and 6 saved tests of `model`, as [[analysis-statement-count!]] makes them,
  with as many statements."
  [model test-row]
  (analysis-statement-count! model test-row 1)
  (is (= (analysis-statement-count! model test-row 2) (analysis-statement-count! model test-row 6))))

(defn- insert-subjects!
  "Insert 6 rows of `model`, the `i`th of them its with-temp defaults merged with `(row i)`, returning their ids."
  [model row]
  (t2/insert-returning-pks! model (mapv #(merge (dissoc (mt/with-temp-defaults model)
                                                        :created_at :updated_at :entity_id)
                                                (row %))
                                        (range 6))))

(deftest ^:synchronized statement-count-per-test-type-test
  (testing "the analysis job analyzes the saved tests of each type, each of its own subject, with statements that do
            not grow with the tests"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup (into [:model/Card :model/Segment :model/Measure :model/TestFixture] cleanup-models)
          (testing "card tests, each naming a fixture of its own"
            (let [card-ids     (insert-subjects! :model/Card (fn [_] {:dataset_query (people-query)}))
                  fixture-eids (mapv :entity_id (test-fixture/create-test-fixtures!
                                                 (mapv #(fixture (str "people " %) "id") (range 6))))]
              (check-statements-do-not-grow!
               :model/CardTest
               (fn [i] {:card_id      (card-ids i)
                        :inputs       [(fixture-input (fixture-eids i))]
                        :expectations [no-negative-ids]}))))
          (testing "segment tests"
            (let [segment-ids (insert-subjects! :model/Segment (fn [_] (dt.tu/from-google-segment)))]
              (check-statements-do-not-grow!
               :model/SegmentTest
               (fn [i] {:segment_id   (segment-ids i)
                        :inputs       (dt.tu/google-segment-inputs-of-driver)
                        :expectations dt.tu/google-segment-expectations}))))
          (testing "measure tests"
            (let [measure-ids (insert-subjects! :model/Measure (fn [_] (dt.tu/from-google-measure)))]
              (check-statements-do-not-grow!
               :model/MeasureTest
               (fn [i] {:measure_id   (measure-ids i)
                        :inputs       (dt.tu/google-segment-inputs-of-driver)
                        :expectations dt.tu/google-measure-expectations})))))))))

(deftest ^:synchronized transform-test-statement-count-test
  (testing "the analysis job analyzes transform tests, each of its own transform, with statements that do not grow
            with the tests"
    (mt/test-driver :postgres
      (dt.tu/with-transforms-enabled #{:dependencies :transforms :transforms-testing}
        (mt/with-model-cleanup (into [:model/Transform] cleanup-models)
          (let [transform-ids (insert-subjects! :model/Transform
                                                (fn [i] (-> (dt.tu/id-transform :people)
                                                            (assoc :name (str "transform " i))
                                                            (assoc-in [:target :name] (str "people_summary_" i)))))]
            (check-statements-do-not-grow!
             :model/TransformTest
             (fn [i] {:transform_id (transform-ids i)
                      :inputs       [(dt.tu/people-rows-input "id")]
                      :expectations [{:type :empty
                                      :name "no negative ids"
                                      :sql  (str "SELECT * FROM public.people_summary_" i " WHERE id < 0")}]}))))))))

(deftest database-edit-marks-action-tests-test
  (testing "an edit of a Database's settings or of its writable connection marks its action tests and triggers the jobs"
    (mt/with-premium-features #{:dependencies :transforms-testing}
      (doseq [[column before after] [[:settings {} {:database-enable-actions true}]
                                     [:write_data_details nil {:db "writable"}]]]
        (testing column
          (let [flushed   (atom [])
                triggered (atom 0)]
            (with-redefs-fn {#'deps.events/flush-marks!  #(swap! flushed conj %)
                             #'deps.events/trigger-jobs! #(swap! triggered inc)}
              #(#'deps.events/mark-events! [{:model           :model/Database
                                             :operation       :update
                                             :previous-object {:id 1 column before}
                                             :object          {:id 1 column after}}]))
            (is (= [#{1}] (keep #(get-in % [:analysis-databases :action-test]) @flushed)))
            (is (= 1 @triggered))))))))

(deftest ^:synchronized action-test-statement-count-test
  (testing "the analysis job analyzes action tests, each of its own action, with statements that do not grow with the
            tests"
    ;; on a driver that runs tests, with actions on and a writable connection, so that the analysis gets past every
    ;; check of the database
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (dt.tu/with-actions-test-data-and-a-writable-connection
          (mt/with-actions [_ {:type :model :dataset_query (dt.tu/table-query :categories)}
                            {a0 :action-id} {} {a1 :action-id} {} {a2 :action-id} {}
                            {a3 :action-id} {} {a4 :action-id} {} {a5 :action-id} {}]
            (mt/with-model-cleanup cleanup-models
              (let [action-ids [a0 a1 a2 a3 a4 a5]]
                (check-statements-do-not-grow!
                 :model/ActionTest
                 (fn [i] {:action_id    (action-ids i)
                          :parameters   {"id" 1 "name" "Wood"}
                          :inputs       [(dt.tu/categories-input)]
                          :expectations []}))))))))))

(deftest ^:synchronized broken-card-tests-by-card-type-test
  (testing "GET /graph/broken lists the broken tests of a card when asked for the tests of cards of its type"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:type :question :dataset_query (people-query :state "TX")}
                         :model/CardTest {test-id :id} {:card_id      card-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (run-jobs!)
            (let [broken (fn [& params]
                           (set (map (juxt :type :id)
                                     (apply mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/broken"
                                            :id card-id :type "card" params))))]
              (testing "control: unfiltered, the broken test is listed"
                (is (= #{["card-test" test-id]} (broken))))
              (is (= #{["card-test" test-id]}
                     (broken :dependent-types "card-test" :dependent-card-test-types "question")))
              (is (= #{} (broken :dependent-types "card-test" :dependent-card-test-types "model")))
              (testing "the card types of cards do not filter card tests"
                (is (= #{["card-test" test-id]}
                       (broken :dependent-types ["card" "card-test"] :dependent-card-types "model"
                               :dependent-card-test-types "question")))))))))))

(deftest ^:synchronized app-db-blip-test
  (testing "a subject that fails to compile while the app DB is unreachable does not make its test broken"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest {test-id :id} {:card_id      card-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (deps.test/synchronously-run-dependency-job!)
            (let [analyze! (fn [reachable?]
                             (mt/with-dynamic-fn-redefs [qp.preprocess/preprocess
                                                         (fn [& _] (throw (java.sql.SQLException. "Connection reset")))
                                                         mdb/can-connect-to-data-source?
                                                         (constantly reachable?)]
                               (try
                                 (deps.test/run-analysis-finding-job!)
                                 (catch Throwable _ nil)))
                             (finding :card-test test-id))]
              (testing "control: with the app DB reachable, the compile failure is the test's refusal"
                (t2/delete! :model/AnalysisFindingStatus :entity_type "card-test" :entity_id test-id)
                (is (=? {:result false :errors [{:type :test-refusal}]} (update (analyze! true) :errors vec))))
              (t2/delete! :model/AnalysisFinding :entity_type "card-test" :entity_id test-id)
              (t2/delete! :model/AnalysisFindingError :analyzed_entity_type "card-test" :analyzed_entity_id test-id)
              (t2/delete! :model/AnalysisFindingStatus :entity_type "card-test" :entity_id test-id)
              (is (nil? (analyze! false))))))))))

(deftest ^:synchronized app-db-blip-leaves-test-pending-test
  (testing (str "a test whose subject fails to compile while the app DB is unreachable stays pending, and a later "
                "run analyzes it")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query :state "TX")}
                         :model/CardTest {test-id :id} {:card_id      card-id
                                                        :inputs       [(dt.tu/people-rows-input "id")]
                                                        :expectations [no-negative-ids]}]
            (deps.test/synchronously-run-dependency-job!)
            (mt/with-dynamic-fn-redefs [qp.preprocess/preprocess
                                        (fn [& _] (throw (java.sql.SQLException. "Connection reset")))
                                        mdb/can-connect-to-data-source?
                                        (constantly false)]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Connection reset"
                                    (deps.test/run-analysis-finding-job!))))
            (is (nil? (finding :card-test test-id)))
            (is (pos? (analysis-stale :card-test test-id)))
            (testing "a run with the app DB reachable reports the test broken"
              (deps.test/run-analysis-finding-job!)
              (is (=? {:result false :errors [{:type :test-refusal :detail #(refusal-detail? "state" %)}]}
                      (update (finding :card-test test-id) :errors vec)))
              (is (zero? (analysis-stale :card-test test-id))))))))))

(deftest ^:synchronized database-setup-hides-no-breakage-test
  (testing "an action test that could not run as written is reported broken also while its database has actions off,
            or has no writable connection"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing :actions}
        (mt/with-model-cleanup cleanup-models
          (let [broken-action-test!
                (fn [thunk]
                  (mt/with-actions [_                   {:type :model :dataset_query (dt.tu/table-query :categories)}
                                    {:keys [action-id]} {}]
                    (let [query (:dataset_query (t2/select-one :model/QueryAction :action_id action-id))]
                      (actions.models/update-action!
                       action-id
                       {:dataset_query
                        (lib/with-native-query query "UPDATE public.venues SET name = 'x' WHERE id = {{id}}")}
                       nil))
                    (mt/with-temp [:model/ActionTest {test-id :id} {:action_id    action-id
                                                                    :parameters   {"id" 1 "name" "Wood"}
                                                                    :inputs       [(dt.tu/categories-input)]
                                                                    :expectations []}]
                      (thunk test-id))))]
            (dt.tu/with-actions-test-data-and-a-writable-connection
              (broken-action-test!
               (fn [test-id]
                 (run-jobs!)
                 (testing "control: with actions on and a writable connection, the test is broken"
                   (is (false? (:result (finding :action-test test-id)))))
                 (let [settings (t2/select-one-fn :settings :model/Database :id (mt/id))]
                   (database/update-databases!
                    [{:id (mt/id) :settings (assoc settings :database-enable-actions false)}])
                   (run-jobs!)
                   (testing "with actions off, it still is"
                     (is (false? (:result (finding :action-test test-id)))))))))
            (mt/with-actions-test-data-and-actions-enabled
              (broken-action-test!
               (fn [test-id]
                 (run-jobs!)
                 (testing "without a writable connection, it still is"
                   (is (false? (:result (finding :action-test test-id))))))))))))))

(deftest ^:synchronized archived-measure-test
  (testing "the test of an archived measure is not reported broken"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Measure     {measure-id :id} (assoc (dt.tu/from-google-measure)
                                                                    :definition (people-count-where :state "TX"))
                         :model/MeasureTest {test-id :id}    {:measure_id   measure-id
                                                              :inputs       (dt.tu/google-segment-inputs-of-driver)
                                                              :expectations dt.tu/google-measure-expectations}]
            (run-jobs!)
            (testing "control: the test of the measure is broken"
              (is (false? (:result (finding :measure-test test-id)))))
            (measure/update-measures! [{:id measure-id :archived true}])
            (run-jobs!)
            (is (= {:result true :errors #{}} (finding :measure-test test-id)))))))))

(defn- filtered-ids-query
  "An MBQL query of `table` selecting `id`, filtered on each of its filterable columns, other than an `id`, of the
  tables `table-keys`."
  [table & table-keys]
  (let [mp        (mt/metadata-provider)
        query     (lib/with-fields (lib/query mp (lib.metadata/table mp (mt/id table)))
                    [(lib.metadata/field mp (mt/id table :id))])
        table-ids (into #{} (map mt/id) table-keys)]
    (reduce (fn [query column] (lib/filter query (lib/not-null column)))
            query
            (filter #(and (table-ids (:table-id %)) (not= "id" (u/lower-case-en (:name %))))
                    (lib/filterable-columns query)))))

(deftest ^:synchronized long-refusal-test
  (testing (str "a refusal naming more undeclared columns than the stored detail holds names as many as fit, the "
                "count of the rest, and the advice")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (let [query  (filtered-ids-query :orders :orders :people)
                advice "Declare each in the input for its table, spelled as the table spells it."]
            (mt/with-temp [:model/Card     {card-id :id} {:dataset_query query}
                           :model/CardTest {test-id :id} {:card_id      card-id
                                                          :inputs       [{:table   {:schema "public" :name "orders"}
                                                                          :format  :rows
                                                                          :columns [{:name "id" :cast_type "VARCHAR"}]
                                                                          :rows    []}
                                                                         (dt.tu/people-rows-input "id")]
                                                          :expectations [no-negative-ids]}]
              (run-jobs!)
              (let [detail (t2/select-one-fn :error_detail :model/AnalysisFindingError
                                             :analyzed_entity_type "card-test" :analyzed_entity_id test-id)
                    [_ listed more] (re-find #"reads: (.*), and (\d+) more column\(s\)\. " (str detail))
                    listed-count    (when listed
                                      (count (mapcat #(str/split (second (str/split % #": " 2)) #", ")
                                                     (str/split listed #"; "))))]
                (testing "premise: the card filters on enough columns that their names alone pass the limit"
                  (is (< 15 (count (lib/filters query)))))
                (is (<= (count detail) 254))
                (is (str/ends-with? (str detail) advice))
                (testing "the columns named and the count of the rest add up to every undeclared column"
                  (is (= (count (lib/filters query))
                         (+ (or listed-count 0) (parse-long (or more "0"))))))))))))))

(deftest ^:parallel unflagged-refusals-test
  (testing "a refusal about the subject's state, its database's setup or who runs the test does not make it broken"
    (let [refusal (fn [error-type]
                    (#'data-testing.analysis/refusal :card 1 (data-testing.errors/ex error-type "refused" {})))]
      (testing "control: a refusal about what the test reads makes it broken"
        (is (=? {:type :test-refusal :message "refused"}
                (refusal ::data-testing.errors/missing-input-columns))))
      ;; the user checks cannot refuse in the analysis, which validates for no user; they are listed in case it ever
      ;; validates for one
      (doseq [error-type [::data-testing.errors/archived-subject
                          ::data-testing.errors/unsupported-driver
                          ::data-testing.errors/actions-disabled
                          ::data-testing.errors/shared-write-login
                          ::data-testing.errors/impersonated-user
                          ::data-testing.errors/unreadable-fixture]]
        (testing error-type
          (is (nil? (refusal error-type))))))))
