(ns metabase-enterprise.dependencies.task.analysis-finding-test
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [environ.core :as env]
   [metabase-enterprise.dependencies.task.analysis-finding :as task.analysis-finding]
   [metabase-enterprise.dependencies.task.util :as task.util]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2])
  (:import
   (org.quartz JobDetail)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest ^:synchronized batch-size-zero-disables-job-test
  (testing "a batch size that isn't positive keeps the job from being scheduled by writes or at startup"
    (let [scheduled    (atom [])
          scheduled-by (fn [thunk]
                         (reset! scheduled [])
                         (thunk)
                         (count @scheduled))]
      (mt/with-dynamic-fn-redefs [task/schedule-task! (fn [& args] (swap! scheduled conj args) nil)]
        (with-redefs [env/env (assoc env/env :mb-dependency-entity-check-batch-size "0")]
          (is (zero? (scheduled-by task.analysis-finding/trigger-analysis-finding-job!)))
          (is (zero? (scheduled-by #(task/init! ::task.analysis-finding/UpdateAnalysisFindings)))))
        (testing "a positive batch size schedules from the event trigger"
          (with-redefs [env/env (assoc env/env :mb-dependency-entity-check-batch-size "5")]
            (is (= 1 (scheduled-by task.analysis-finding/trigger-analysis-finding-job!)))))))))

(deftest ^:synchronized run-stops-without-feature-test
  (testing "a run without the dependencies feature schedules no next run, since the next write or token update triggers one"
    (let [scheduled (atom [])]
      (mt/with-dynamic-fn-redefs [task/schedule-task! (fn [& args] (swap! scheduled conj args) nil)]
        (mt/with-premium-features #{}
          (task.util/run-and-reschedule! nil @#'task.analysis-finding/job))
        (is (empty? @scheduled))))))

(def ^:private job-key "metabase.dependencies.task.entity-check.job")

(defn- scheduled-job-names
  "Job names from captured [[task/schedule-task!]] calls, since a token update schedules every dependency job."
  [calls]
  (into #{} (map (fn [args] (.getName (.getKey ^JobDetail (nth args 1))))) calls))

(deftest ^:synchronized token-update-restarts-job-test
  (testing "Setting a premium token must restart the analysis finding job, or enabling the feature on an idle instance
           leaves the periodic checker dead until the next process restart."
    (let [scheduled (atom [])]
      (mt/with-dynamic-fn-redefs [task/schedule-task! (fn [& args] (swap! scheduled conj args) nil)]
        (mt/with-premium-features #{:dependencies}
          (events/publish-event! :event/premium-token-update {})
          (is (contains? (scheduled-job-names @scheduled) job-key)))))))

(deftest ^:synchronized analyzing-entities-logs-nothing-above-debug-test
  (testing "a batch that analyzes entities leaves no info-level log line, so an idle instance does not fill its logs"
    (mt/with-premium-features #{:dependencies}
      (let [mp (mt/metadata-provider)]
        (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :products)))}]
          (mt/with-log-messages-for-level [messages [metabase-enterprise.dependencies :info]]
            (deps.test/synchronously-run-dependency-job!)
            (is (deps.test/analysis-finding-pending? :card card-id))
            (deps.test/run-analysis-finding-job!)
            (is (not (deps.test/analysis-finding-pending? :card card-id)))
            (is (empty? (messages)))))))))

(deftest ^:synchronized router-database-native-entities-analyzed-test
  (testing "the job, which runs with no user bound, analyzes native entities on a router database (#73438)"
    (mt/with-premium-features #{:dependencies :database-routing}
      (let [mp    (mt/metadata-provider)
            query (lib/native-query mp "SELECT ID, TOTAL FROM ORDERS")]
        (mt/with-temp [:model/DatabaseRouter _ {:database_id    (mt/id)
                                                :user_attribute "db_name"}
                       :model/Database _ {:name               "destination-db"
                                          :router_database_id (mt/id)}
                       :model/Card {card-id :id} {:dataset_query query}
                       :model/Transform {transform-id :id} {:source {:type :query :query query}
                                                            :target {:type "table" :name (mt/random-name)}}]
          (deps.test/synchronously-run-dependency-job!)
          (deps.test/run-analysis-finding-job!)
          (is (=? {:result true}
                  (t2/select-one :model/AnalysisFinding :entity_type :card :entity_id card-id)))
          (is (=? {:result true}
                  (t2/select-one :model/AnalysisFinding :entity_type :transform :entity_id transform-id))))))))
