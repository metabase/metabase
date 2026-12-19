(ns metabase-enterprise.data-testing.audit-test
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.action-test :as data-testing.models.action-test]
   [metabase-enterprise.data-testing.models.card-test :as data-testing.models.card-test]
   [metabase-enterprise.data-testing.models.data-test-run]
   [metabase-enterprise.data-testing.models.measure-test :as data-testing.models.measure-test]
   [metabase-enterprise.data-testing.models.segment-test :as data-testing.models.segment-test]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.audit-app.events.audit-log]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (java.time OffsetDateTime ZoneOffset)))

(set! *warn-on-reflection* true)

(use-fixtures :once
  (fn [test-fn]
    (mt/with-premium-features #{:audit-app}
      (test-fn))))

(defn- minutes-ago ^OffsetDateTime [^long n]
  (.minusMinutes (OffsetDateTime/now ZoneOffset/UTC) n))

(deftest transform-test-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Transform {transform-id :id} {}]
      (let [{transform-test-id :id} (first (data-testing.models/create-transform-tests! [{:transform_id transform-id
                                                                                          :creator_id   (mt/user->id :crowberto)
                                                                                          :name         "Original"
                                                                                          :description  "Checks output"
                                                                                          :inputs       []
                                                                                          :expectations []}]))]
        (testing "create"
          (is (= {:model_id transform-test-id
                  :user_id  (mt/user->id :crowberto)
                  :details  {:transform_id transform-id
                             :name         "Original"
                             :description  "Checks output"
                             :now          nil}
                  :topic    :transform-test-create
                  :model    "TransformTest"}
                 (mt/latest-audit-log-entry :transform-test-create transform-test-id))))
        (testing "update"
          (data-testing.models/update-transform-tests! [{:id transform-test-id :name "Renamed"}])
          (is (= {:model_id transform-test-id
                  :user_id  (mt/user->id :crowberto)
                  :details  {:transform_id transform-id
                             :name         "Renamed"
                             :description  "Checks output"
                             :now          nil
                             :previous     {:name "Original"}
                             :new          {:name "Renamed"}}
                  :topic    :transform-test-update
                  :model    "TransformTest"}
                 (mt/latest-audit-log-entry :transform-test-update transform-test-id))))
        (testing "delete"
          (data-testing.models/delete-transform-tests! [transform-test-id])
          (is (= {:model_id transform-test-id
                  :user_id  (mt/user->id :crowberto)
                  :details  {:transform_id transform-id
                             :name         "Renamed"
                             :description  "Checks output"
                             :now          nil}
                  :topic    :transform-test-delete
                  :model    "TransformTest"}
                 (mt/latest-audit-log-entry :transform-test-delete transform-test-id))))))))

(deftest transform-test-model-writes-by-user-write-audit-rows-test
  (testing "Inserting, updating and deleting a transform test through the model as a user writes an audit row each"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Transform {transform-id :id} {}]
        (mt/with-model-cleanup [:model/TransformTest]
          (let [{transform-test-id :id} (first (data-testing.models/create-transform-tests! [{:transform_id transform-id
                                                                                              :creator_id   (mt/user->id :rasta)
                                                                                              :name         "Original"
                                                                                              :inputs       []
                                                                                              :expectations []}]))]
            (data-testing.models/update-transform-tests! [{:id transform-test-id :name "Renamed"}])
            (data-testing.models/delete-transform-tests! [transform-test-id])
            (is (= 3 (t2/count :model/AuditLog :model "TransformTest" :model_id transform-test-id)))))))))

(deftest transform-test-run-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {transform-test-id :id} {:transform_id transform-id}]
      (let [initiated-by (mt/user->id :rasta)
            {run-id :id} (data-testing.run-tracking/start-run! :transform transform-test-id initiated-by)]
        (try
          (testing "start"
            (is (= {:model_id run-id
                    :user_id  initiated-by
                    :details  {:test_type "transform"
                               :test_id   transform-test-id
                               :status    "started"}
                    :topic    :transform-test-run-start
                    :model    "DataTestRun"}
                   (mt/latest-audit-log-entry :transform-test-run-start run-id))))
          (testing "cluster reaping records the timeout"
            (t2/update! :model/DataTestRun :id run-id {:last_heartbeat (minutes-ago 10)})
            (is (= [run-id] (mapv :id (data-testing.run-tracking/reap-orphaned-runs! 5))))
            (is (= {:model_id run-id
                    :user_id  initiated-by
                    :details  {:test_type "transform"
                               :test_id   transform-test-id
                               :status    "timeout"}
                    :topic    :transform-test-run-timeout
                    :model    "DataTestRun"}
                   (mt/latest-audit-log-entry :transform-test-run-timeout run-id))))
          (finally
            (data-testing.run-tracking/finish-run! run-id :timeout)
            (t2/delete! :model/DataTestRun :id run-id)))))))

(deftest card-test-run-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Card     {card-id :id} {}
                   :model/CardTest {card-test-id :id} {:card_id card-id}]
      (let [initiated-by (mt/user->id :rasta)
            {run-id :id} (data-testing.run-tracking/start-run! :card card-test-id initiated-by)]
        (try
          (testing "start, under the card-test topic"
            (is (= {:model_id run-id
                    :user_id  initiated-by
                    :details  {:test_type "card"
                               :test_id   card-test-id
                               :status    "started"}
                    :topic    :card-test-run-start
                    :model    "DataTestRun"}
                   (mt/latest-audit-log-entry :card-test-run-start run-id))))
          (testing "cluster reaping records the timeout under the card-test topic"
            (t2/update! :model/DataTestRun :id run-id {:last_heartbeat (minutes-ago 10)})
            (is (= [run-id] (mapv :id (data-testing.run-tracking/reap-orphaned-runs! 5))))
            (is (= {:model_id run-id
                    :user_id  initiated-by
                    :details  {:test_type "card"
                               :test_id   card-test-id
                               :status    "timeout"}
                    :topic    :card-test-run-timeout
                    :model    "DataTestRun"}
                   (mt/latest-audit-log-entry :card-test-run-timeout run-id))))
          (finally
            (data-testing.run-tracking/finish-run! run-id :timeout)
            (t2/delete! :model/DataTestRun :id run-id)))))))

(deftest card-test-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [{card-test-id :id} (first (data-testing.models.card-test/create-card-tests! [{:card_id      card-id
                                                                                          :creator_id   (mt/user->id :crowberto)
                                                                                          :name         "Original"
                                                                                          :description  "Checks output"
                                                                                          :inputs       []
                                                                                          :expectations []}]))]
        (testing "create"
          (is (= {:model_id card-test-id
                  :user_id  (mt/user->id :crowberto)
                  :details  {:card_id     card-id
                             :name        "Original"
                             :description "Checks output"
                             :now         nil}
                  :topic    :card-test-create
                  :model    "CardTest"}
                 (mt/latest-audit-log-entry :card-test-create card-test-id))))
        (testing "update"
          (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
          (is (= {:model_id card-test-id
                  :user_id  (mt/user->id :crowberto)
                  :details  {:card_id     card-id
                             :name        "Renamed"
                             :description "Checks output"
                             :now         nil
                             :previous    {:name "Original"}
                             :new         {:name "Renamed"}}
                  :topic    :card-test-update
                  :model    "CardTest"}
                 (mt/latest-audit-log-entry :card-test-update card-test-id))))
        (testing "delete"
          (data-testing.models.card-test/delete-card-tests! [card-test-id])
          (is (= {:model_id card-test-id
                  :user_id  (mt/user->id :crowberto)
                  :details  {:card_id     card-id
                             :name        "Renamed"
                             :description "Checks output"
                             :now         nil}
                  :topic    :card-test-delete
                  :model    "CardTest"}
                 (mt/latest-audit-log-entry :card-test-delete card-test-id))))))))

(deftest card-test-model-writes-by-user-write-audit-rows-test
  (testing "Inserting, updating and deleting a card test through the model as a user writes an audit row each"
    (mt/with-current-user (mt/user->id :crowberto)
      (mt/with-temp [:model/Card {card-id :id} {}]
        (mt/with-model-cleanup [:model/CardTest]
          (let [{card-test-id :id} (first (data-testing.models.card-test/create-card-tests! [{:card_id      card-id
                                                                                              :creator_id   (mt/user->id :rasta)
                                                                                              :name         "Original"
                                                                                              :inputs       []
                                                                                              :expectations []}]))]
            (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
            (data-testing.models.card-test/delete-card-tests! [card-test-id])
            (is (= 3 (t2/count :model/AuditLog :model "CardTest" :model_id card-test-id)))))))))

(deftest card-test-audit-events-name-the-acting-user-test
  (testing "The rows of the create, update and delete of a card test name the user who acts, who is its creator"
    (mt/with-current-user (mt/user->id :rasta)
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [{card-test-id :id} (first (data-testing.models.card-test/create-card-tests! [{:card_id      card-id
                                                                                            :creator_id   (mt/user->id :rasta)
                                                                                            :name         "Original"
                                                                                            :inputs       []
                                                                                            :expectations []}]))]
          (testing "create"
            (is (=? {:user_id (mt/user->id :rasta)}
                    (mt/latest-audit-log-entry :card-test-create card-test-id))))
          (testing "update"
            (data-testing.models.card-test/update-card-tests! [{:id card-test-id :name "Renamed"}])
            (is (=? {:user_id (mt/user->id :rasta)}
                    (mt/latest-audit-log-entry :card-test-update card-test-id))))
          (testing "delete"
            (data-testing.models.card-test/delete-card-tests! [card-test-id])
            (is (=? {:user_id (mt/user->id :rasta)}
                    (mt/latest-audit-log-entry :card-test-delete card-test-id)))))))))

(deftest action-test-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                      {:keys [action-id]} {}]
      (let [{action-test-id :id} (first (data-testing.models.action-test/create-action-tests!
                                         [{:action_id    action-id
                                           :creator_id   (mt/user->id :crowberto)
                                           :name         "Original"
                                           :description  "Checks the table"
                                           :inputs       []
                                           :expectations []}]))]
        (testing "create"
          (is (= {:model_id action-test-id
                  :user_id  (mt/user->id :crowberto)
                  :details  {:action_id   action-id
                             :name        "Original"
                             :description "Checks the table"}
                  :topic    :action-test-create
                  :model    "ActionTest"}
                 (mt/latest-audit-log-entry :action-test-create action-test-id))))
        (testing "update"
          (data-testing.models.action-test/update-action-tests! [{:id action-test-id :name "Renamed"}])
          (is (=? {:details {:previous {:name "Original"} :new {:name "Renamed"}}
                   :topic   :action-test-update
                   :model   "ActionTest"}
                  (mt/latest-audit-log-entry :action-test-update action-test-id))))
        (testing "delete"
          (data-testing.models.action-test/delete-action-tests! [action-test-id])
          (is (=? {:details {:name "Renamed"} :topic :action-test-delete :model "ActionTest"}
                  (mt/latest-audit-log-entry :action-test-delete action-test-id))))))))

(deftest a-refused-write-of-an-action-test-is-logged-with-the-test-s-action-and-name-test
  (data-testing.test-util/with-test-features #{:audit-app :transforms-testing}
    (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                      {:keys [action-id]} {}]
      (mt/with-temp [:model/ActionTest {action-test-id :id} {:action_id   action-id
                                                             :name        "Refused"
                                                             :description "Checks the table"}]
        (data-testing.test-util/with-data-actions-root-read-access
          (let [path     (str "ee/action-test/" action-test-id)
                expected {:action_id action-id :name "Refused" :description "Checks the table"}]
            (testing "premise: the user reads the test"
              (mt/user-http-request :rasta :get 200 path))
            (testing "a refused update"
              (mt/user-http-request :rasta :put 403 path {:name "Renamed"})
              (is (= expected (:details (mt/latest-audit-log-entry :update-permission-failure action-test-id)))))
            (testing "a refused delete"
              (mt/user-http-request :rasta :delete 403 path)
              (is (= expected (:details (mt/latest-audit-log-entry :write-permission-failure action-test-id)))))))))))

(deftest action-test-run-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-actions [_                   {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                      {:keys [action-id]} {}]
      (mt/with-temp [:model/ActionTest {action-test-id :id} {:action_id action-id}]
        (let [initiated-by (mt/user->id :rasta)
              {run-id :id} (data-testing.run-tracking/start-run! :action action-test-id initiated-by)]
          (try
            (testing "start, under the action-test topic"
              (is (= {:model_id run-id
                      :user_id  initiated-by
                      :details  {:test_type "action"
                                 :test_id   action-test-id
                                 :status    "started"}
                      :topic    :action-test-run-start
                      :model    "DataTestRun"}
                     (mt/latest-audit-log-entry :action-test-run-start run-id))))
            (testing "cluster reaping records the timeout under the action-test topic"
              (t2/update! :model/DataTestRun :id run-id {:last_heartbeat (minutes-ago 10)})
              (is (= [run-id] (mapv :id (data-testing.run-tracking/reap-orphaned-runs! 5))))
              (is (=? {:details {:test_type "action" :status "timeout"} :topic :action-test-run-timeout}
                      (mt/latest-audit-log-entry :action-test-run-timeout run-id))))
            (finally
              (data-testing.run-tracking/finish-run! run-id :timeout)
              (t2/delete! :model/DataTestRun :id run-id))))))))

(deftest segment-test-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Segment {segment-id :id} (data-testing.test-util/segment-on (mt/id :people) "A segment")]
      (mt/with-model-cleanup [:model/SegmentTest]
        (let [{segment-test-id :id} (first (data-testing.models.segment-test/create-segment-tests!
                                            [{:segment_id   segment-id
                                              :creator_id   (mt/user->id :crowberto)
                                              :name         "Original"
                                              :description  "Checks output"
                                              :inputs       []
                                              :expectations []}]))
              entry (fn [topic details]
                      {:model_id segment-test-id
                       :user_id  (mt/user->id :crowberto)
                       :details  details
                       :topic    topic
                       :model    "SegmentTest"})
              full  (fn [test-name] {:segment_id segment-id :name test-name :description "Checks output" :now nil})]
          (testing "create"
            (is (= (entry :segment-test-create (full "Original"))
                   (mt/latest-audit-log-entry :segment-test-create segment-test-id))))
          (testing "update"
            (data-testing.models.segment-test/update-segment-tests! [{:id segment-test-id :name "Renamed"}])
            (is (= (entry :segment-test-update (assoc (full "Renamed") :previous {:name "Original"} :new {:name "Renamed"}))
                   (mt/latest-audit-log-entry :segment-test-update segment-test-id))))
          (testing "delete"
            (data-testing.models.segment-test/delete-segment-tests! [segment-test-id])
            (is (= (entry :segment-test-delete (full "Renamed"))
                   (mt/latest-audit-log-entry :segment-test-delete segment-test-id)))))))))

(deftest segment-test-run-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Segment     {segment-id :id}      (data-testing.test-util/segment-on (mt/id :people) "A segment")
                   :model/SegmentTest {segment-test-id :id} {:segment_id segment-id}]
      (let [initiated-by (mt/user->id :rasta)
            {run-id :id} (data-testing.run-tracking/start-run! :segment segment-test-id initiated-by)
            entry        (fn [topic status]
                           {:model_id run-id
                            :user_id  initiated-by
                            :details  {:test_type "segment" :test_id segment-test-id :status status}
                            :topic    topic
                            :model    "DataTestRun"})]
        (try
          (testing "start, under the segment-test topic"
            (is (= (entry :segment-test-run-start "started")
                   (mt/latest-audit-log-entry :segment-test-run-start run-id))))
          (testing "cluster reaping records the timeout under the segment-test topic"
            (t2/update! :model/DataTestRun :id run-id {:last_heartbeat (minutes-ago 10)})
            (is (= [run-id] (mapv :id (data-testing.run-tracking/reap-orphaned-runs! 5))))
            (is (= (entry :segment-test-run-timeout "timeout")
                   (mt/latest-audit-log-entry :segment-test-run-timeout run-id))))
          (finally
            (data-testing.run-tracking/finish-run! run-id :timeout)
            (t2/delete! :model/DataTestRun :id run-id)))))))

(deftest measure-test-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Measure {measure-id :id} (data-testing.test-util/measure-on (mt/id :people) "A measure")]
      (mt/with-model-cleanup [:model/MeasureTest]
        (let [{measure-test-id :id} (first (data-testing.models.measure-test/create-measure-tests!
                                            [{:measure_id   measure-id
                                              :creator_id   (mt/user->id :crowberto)
                                              :name         "Original"
                                              :description  "Checks output"
                                              :inputs       []
                                              :expectations []}]))
              entry (fn [topic details]
                      {:model_id measure-test-id
                       :user_id  (mt/user->id :crowberto)
                       :details  details
                       :topic    topic
                       :model    "MeasureTest"})
              full  (fn [test-name] {:measure_id measure-id :name test-name :description "Checks output" :now nil})]
          (testing "create"
            (is (= (entry :measure-test-create (full "Original"))
                   (mt/latest-audit-log-entry :measure-test-create measure-test-id))))
          (testing "update"
            (data-testing.models.measure-test/update-measure-tests! [{:id measure-test-id :name "Renamed"}])
            (is (= (entry :measure-test-update (assoc (full "Renamed") :previous {:name "Original"} :new {:name "Renamed"}))
                   (mt/latest-audit-log-entry :measure-test-update measure-test-id))))
          (testing "delete"
            (data-testing.models.measure-test/delete-measure-tests! [measure-test-id])
            (is (= (entry :measure-test-delete (full "Renamed"))
                   (mt/latest-audit-log-entry :measure-test-delete measure-test-id)))))))))

(deftest measure-test-run-audit-events-test
  (mt/with-current-user (mt/user->id :crowberto)
    (mt/with-temp [:model/Measure     {measure-id :id}      (data-testing.test-util/measure-on (mt/id :people) "A measure")
                   :model/MeasureTest {measure-test-id :id} {:measure_id measure-id}]
      (mt/with-model-cleanup [:model/DataTestRun]
        (let [initiated-by (mt/user->id :rasta)
              {run-id :id} (data-testing.run-tracking/start-run! :measure measure-test-id initiated-by)
              entry        (fn [topic status]
                             {:model_id run-id
                              :user_id  initiated-by
                              :details  {:test_type "measure" :test_id measure-test-id :status status}
                              :topic    topic
                              :model    "DataTestRun"})]
          (try
            (testing "start, under the measure-test topic"
              (is (= (entry :measure-test-run-start "started")
                     (mt/latest-audit-log-entry :measure-test-run-start run-id))))
            (testing "cluster reaping records the timeout under the measure-test topic"
              (t2/update! :model/DataTestRun :id run-id {:last_heartbeat (minutes-ago 10)})
              (is (= [run-id] (mapv :id (data-testing.run-tracking/reap-orphaned-runs! 5))))
              (is (= (entry :measure-test-run-timeout "timeout")
                     (mt/latest-audit-log-entry :measure-test-run-timeout run-id))))
            (finally
              (data-testing.run-tracking/finish-run! run-id :timeout))))))))
