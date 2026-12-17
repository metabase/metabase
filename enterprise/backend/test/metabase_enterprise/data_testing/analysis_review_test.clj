(ns ^:mb/driver-tests metabase-enterprise.data-testing.analysis-review-test
  "When the dependency analysis of saved data tests re-analyzes a test, and what it reports while the token lacks the
  data-testing feature."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase-enterprise.dependencies.analysis-finding :as deps.analysis-finding]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.queries.models.card :as card]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private cleanup-models
  [:model/AnalysisFinding :model/AnalysisFindingError :model/AnalysisFindingStatus
   :model/Dependency :model/DependencyStatus])

(defn- run-jobs! []
  (deps.test/synchronously-run-dependency-job!)
  (deps.test/run-analysis-finding-job!))

(defn- finding
  "The stored finding of the entity `entity-type` `id`, as its result and its errors' types and causes, or nil."
  [entity-type id]
  (when-let [{:keys [result]} (t2/select-one :model/AnalysisFinding :entity_type entity-type :entity_id id)]
    {:result result
     :errors (into #{}
                   (map (fn [{:keys [error_type source_entity_type source_entity_id]}]
                          (cond-> {:type error_type}
                            source_entity_type (assoc :cause [source_entity_type source_entity_id]))))
                   (t2/select :model/AnalysisFindingError :analyzed_entity_type entity-type :analyzed_entity_id id))}))

(defn- status [entity-type id]
  (t2/select-one [:model/AnalysisFindingStatus :stale :fail_count :terminal]
                 :entity_type (name entity-type) :entity_id id))

(defn- people-query
  "An MBQL query of the people table selecting `id`, filtered by `filters`, each a field key and the value it must
  equal."
  [& {:as filters}]
  (let [mp (mt/metadata-provider)]
    (reduce (fn [query [field-key value]]
              (lib/filter query (lib/= (lib.metadata/field mp (mt/id :people field-key)) value)))
            (lib/with-fields (lib/query mp (lib.metadata/table mp (mt/id :people)))
              [(lib.metadata/field mp (mt/id :people :id))])
            filters)))

(defn- card-query [card-id]
  (let [mp (mt/metadata-provider)]
    (lib/query mp (lib.metadata/card mp card-id))))

(def ^:private no-negative-ids
  {:type :empty :name "no negative ids" :sql "SELECT * FROM {{output}} WHERE id < 0"})

(defn- id-only-test [card-id]
  {:card_id      card-id
   :inputs       [(data-testing.test-util/people-rows-input "id")]
   :expectations [no-negative-ids]})

(defn- breaking-lists? [entity-type id]
  (boolean (some #(= {:type (name entity-type) :id id} (select-keys % [:type :id]))
                 (:data (mt/user-http-request :crowberto :get 200 "ee/dependencies/graph/breaking")))))

(deftest ^:synchronized deleted-upstream-card-breaks-test-test
  (testing "deleting a card that a card test's card reads reports the test broken"
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {a-id :id}    {:dataset_query (people-query)}
                         :model/Card     {b-id :id}    {:dataset_query (card-query a-id)}
                         :model/CardTest {test-id :id} (id-only-test b-id)]
            (run-jobs!)
            (testing "control: the test as written can run"
              (is (= {:result true :errors #{}} (finding :card-test test-id))))
            (card/delete-cards! [a-id])
            (run-jobs!)
            (testing "premise: the jobs ran, and report the deleted card missing from the card that read it"
              (is (=? {:result false :errors #{{:type :missing-card :cause [:card a-id]}}} (finding :card b-id))))
            (is (=? {:result false :errors [{:type :test-refusal :cause [:card b-id]}]}
                    (update (finding :card-test test-id) :errors vec)))))))))

(deftest ^:synchronized breaking-without-feature-before-batch-test
  (testing (str "once the token lacks the data-testing feature, Broken dependencies does not list a subject for its "
                "broken test, before any analysis batch runs")
    (mt/test-driver :postgres
      (mt/with-model-cleanup cleanup-models
        (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query :state "TX")}
                       :model/CardTest _             (id-only-test card-id)]
          (mt/with-premium-features #{:dependencies :transforms-testing}
            (run-jobs!)
            (testing "control: with the feature, the card is listed for its broken test"
              (is (breaking-lists? :card card-id))))
          (mt/with-premium-features #{:dependencies}
            (is (not (breaking-lists? :card card-id)))))))))

(defn- finding-after-upstream-edit!
  "The finding of a card test of card B, which reads card A, after card A is edited, in a thread whose premium
  features are `edit-features`, to filter on a column the test's inputs lack, and the jobs run with the feature."
  [edit-features]
  (mt/with-temp [:model/Card     {a-id :id}    {:dataset_query (people-query)}
                 :model/Card     {b-id :id}    {:dataset_query (card-query a-id)}
                 :model/CardTest {test-id :id} (id-only-test b-id)]
    (run-jobs!)
    (let [before (finding :card-test test-id)]
      (mt/with-premium-features edit-features
        (card/update-cards! [{:id a-id :dataset_query (people-query :state "TX")}]))
      (run-jobs!)
      {:before before :after (update (finding :card-test test-id) :errors vec)})))

(deftest ^:synchronized upstream-edit-without-feature-breaks-test-test
  (testing (str "an upstream edit made where the token lacks the data-testing feature is analyzed for the tests "
                "downstream once the jobs run with it")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (testing "control: an edit made with the feature reports the test broken"
            (is (=? {:before {:result true} :after {:result false :errors [{:type :test-refusal}]}}
                    (finding-after-upstream-edit! #{:dependencies :transforms-testing}))))
          (is (=? {:before {:result true} :after {:result false :errors [{:type :test-refusal}]}}
                  (finding-after-upstream-edit! #{:dependencies}))))))))

(deftest ^:synchronized cleanup-during-batch-leaves-no-findings-test
  (testing (str "a feature-off cleanup that commits during a feature-on batch leaves no test finding listed while "
                "the feature stays off")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query :state "TX")}
                         :model/CardTest {test-1 :id}  (id-only-test card-id)
                         :model/CardTest {test-2 :id}  (id-only-test card-id)]
            (deps.test/synchronously-run-dependency-job!)
            (let [tests    [test-1 test-2]
                  findings #(t2/count :model/AnalysisFinding :entity_type "card-test" :entity_id [:in tests])
                  analyze! (mt/original-fn #'deps.analysis-finding/analyze-entity)
                  cleared  (atom nil)]
              (mt/with-dynamic-fn-redefs [deps.analysis-finding/analyze-entity
                                          (fn [entity]
                                            (when (compare-and-set! cleared nil 0)
                                              (reset! cleared
                                                      (mt/with-premium-features #{:dependencies}
                                                        (#'deps.analysis-finding/remove-unanalyzed-findings! 500))))
                                            (analyze! entity))]
                (#'deps.analysis-finding/analyze-batch! 500 {}))
              (testing "premise: the cleanup ran between the taking of the statuses and the storing of the findings"
                (is (= 2 @cleared))
                (is (= 2 (findings))))
              (mt/with-premium-features #{:dependencies}
                (dotimes [_ 3] (#'deps.analysis-finding/analyze-batch! 500 {}))
                (is (not (breaking-lists? :card card-id)))))))))))

(deftest ^:synchronized transient-analysis-error-is-retried-test
  (testing (str "an exception that is not a refusal during a test's analysis does not settle its finding, and a "
                "later run analyzes it")
    (mt/test-driver :postgres
      (mt/with-premium-features #{:dependencies :transforms-testing}
        (mt/with-model-cleanup cleanup-models
          (mt/with-temp [:model/Card     {card-id :id} {:dataset_query (people-query)}
                         :model/CardTest {test-id :id} (id-only-test card-id)]
            (run-jobs!)
            (testing "control: the test as written can run"
              (is (= {:result true :errors #{}} (finding :card-test test-id))))
            (t2/update! :model/AnalysisFindingStatus {:entity_type "card-test" :entity_id test-id} {:stale 1})
            (mt/with-dynamic-fn-redefs [data-testing.runner/validate-test-for-no-user
                                        (fn [& _]
                                          (throw (java.sql.SQLTransientConnectionException.
                                                  "Connections could not be acquired from the underlying database!")))]
              (#'deps.analysis-finding/analyze-batch! 500 {}))
            (testing "after the error, the test's analysis is still pending or its failure is counted"
              (is (=? {:terminal false} (status :card-test test-id)))
              (is (let [{:keys [stale fail_count]} (status :card-test test-id)]
                    (or (pos? stale) (pos? fail_count)))))
            (run-jobs!)
            (testing "once the error is gone, the test is analyzed again"
              (is (= {:result true :errors #{}} (finding :card-test test-id))))))))))
