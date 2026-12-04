(ns metabase-enterprise.data-testing.run-retention-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.run-retention :as data-testing.run-retention]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.app-db.core :as mdb]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (metabase_enterprise.data_testing.run_retention PruneTestRuns)))

(set! *warn-on-reflection* true)

;; Each test runs in a worktree of its own: the retention functions reach only the runs of their worktree, so no run
;; another test left behind is pruned or counted.
(use-fixtures :each
  (fn [thunk]
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch (mt/random-name)}]
      (mdb/with-worktree-scope worktree-id
        (thunk)))))

(def ^:private result
  {:message "The query under test failed to run." :error-code "transform-test.query-failed"})

(defn- days-ago
  [days]
  (t/minus (t/offset-date-time) (t/days days)))

(defn- stored-result
  [run-id]
  (t2/select-one-fn :result [:model/DataTestRun :result] :id run-id))

(deftest clear-expired-run-results-test
  (mt/with-temp [:model/DataTestRun {old-id :id}    {:status :error, :start_time (days-ago 8), :result result}
                 :model/DataTestRun {recent-id :id} {:status :error, :start_time (days-ago 6), :result result}]
    (testing "with retention off, every result is kept"
      (mt/with-temporary-setting-values [data-test-run-result-retention-days 0]
        (is (zero? (data-testing.run-retention/clear-expired-run-results!)))
        (is (= result (stored-result old-id)))))
    (testing "the results of the runs older than the retention period are cleared, and the runs stay"
      (mt/with-temporary-setting-values [data-test-run-result-retention-days 7]
        (is (= 1 (data-testing.run-retention/clear-expired-run-results!)))
        (is (nil? (stored-result old-id)))
        (is (= :error (t2/select-one-fn :status :model/DataTestRun :id old-id)))
        (is (= result (stored-result recent-id)))))))

(deftest clear-expired-run-results-in-batches-test
  (mt/with-temp [:model/DataTestRun {first-id :id}  {:status :error, :start_time (days-ago 8), :result result}
                 :model/DataTestRun {second-id :id} {:status :error, :start_time (days-ago 9), :result result}
                 :model/DataTestRun {third-id :id}  {:status :error, :start_time (days-ago 10), :result result}]
    (mt/with-temporary-setting-values [data-test-run-result-retention-days 7]
      (with-redefs [data-testing.run-retention/batch-size 2]
        (is (= 3 (data-testing.run-retention/clear-expired-run-results!)))
        (is (= [nil nil nil] (map stored-result [first-id second-id third-id])))))))

(deftest delete-expired-runs-test
  (mt/with-temp [:model/Transform     {transform-id :id} {}
                 :model/TransformTest {active-id :id}    {:transform_id transform-id, :created_at (days-ago 60)}
                 :model/TransformTest {idle-id :id}      {:transform_id transform-id, :created_at (days-ago 60)}
                 :model/DataTestRun   {old-id :id}       {:test_id active-id, :status :failed, :start_time (days-ago 9)}
                 :model/DataTestRun   {older-id :id}     {:test_id active-id, :status :passed, :start_time (days-ago 20)}
                 :model/DataTestRun   {recent-id :id}    {:test_id active-id, :status :passed, :start_time (days-ago 6)}
                 :model/DataTestRun   {idle-old-id :id}  {:test_id idle-id, :status :passed, :start_time (days-ago 30)}
                 :model/DataTestRun   {idle-last-id :id} {:test_id idle-id, :status :failed, :start_time (days-ago 9)}
                 :model/DataTestRun   {orphan-id :id}    {:test_id nil, :status :failed, :start_time (days-ago 9)}
                 :model/DataTestRun   {started-id :id}   {:test_id active-id, :status :started, :start_time (days-ago 9)}]
    (let [remaining (fn []
                      (t2/select-pks-set :model/DataTestRun
                                         :id [:in [old-id older-id recent-id idle-old-id idle-last-id orphan-id
                                                   started-id]]))]
      (testing "with retention off, every run is kept"
        (mt/with-temporary-setting-values [data-test-run-retention-days 0]
          (is (zero? (data-testing.run-retention/delete-expired-runs!)))
          (is (= 7 (count (remaining))))))
      (testing "runs older than the retention period are deleted"
        (mt/with-temporary-setting-values [data-test-run-retention-days 7]
          (is (= 4 (data-testing.run-retention/delete-expired-runs!)))
          (testing "but not a recent run, the newest run of a test that has not run since the cutoff, or a run still started"
            (is (= #{recent-id idle-last-id started-id} (remaining)))))))))

(deftest delete-expired-runs-of-deleted-tests-test
  (mt/with-temp [:model/Transform {transform-id :id} {}
                 :model/Card      {card-id :id}      {}
                 :model/Segment   {segment-id :id}   (data-testing.test-util/from-google-segment)]
    (doseq [[test-type model test-attrs] [[:transform :model/TransformTest {:transform_id transform-id}]
                                          [:card :model/CardTest {:card_id card-id}]
                                          [:segment :model/SegmentTest {:segment_id segment-id}]]]
      (testing test-type
        (mt/with-temp [model              {test-id :id}    (assoc test-attrs :created_at (days-ago 5))
                       :model/DataTestRun {gone-id :id}    {:test_type  test-type
                                                            :test_id    Integer/MAX_VALUE
                                                            :status     :failed
                                                            :start_time (days-ago 9)}
                       :model/DataTestRun {earlier-id :id} {:test_type  test-type
                                                            :test_id    test-id
                                                            :status     :failed
                                                            :start_time (days-ago 9)}]
          (mt/with-temporary-setting-values [data-test-run-retention-days 7]
            (with-redefs [data-testing.run-retention/batch-size 1]
              (is (= 2 (data-testing.run-retention/delete-expired-runs!))))
            (testing "the newest run of a test that no longer exists is deleted"
              (is (not (t2/exists? :model/DataTestRun :id gone-id))))
            (testing "and so is a run that started before the test with its id was created"
              (is (not (t2/exists? :model/DataTestRun :id earlier-id))))))))))

(deftest expired-run-counts-are-rows-deleted-test
  (mt/with-temporary-setting-values [data-test-run-retention-days 7]
    (testing "ids that match no row are not counted"
      (mt/with-dynamic-fn-redefs [data-testing.db/expired-test-run-ids (constantly #{Integer/MAX_VALUE})]
        (is (= 0 (data-testing.run-retention/delete-expired-runs!)))))))

(deftest delete-expired-runs-keeps-one-of-two-runs-that-started-together-test
  (let [start-time (days-ago 9)]
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                            :created_at   (days-ago 30)}
                   :model/DataTestRun   {first-id :id}     {:test_id test-id, :status :failed, :start_time start-time}
                   :model/DataTestRun   {second-id :id}    {:test_id test-id, :status :failed, :start_time start-time}]
      (mt/with-temporary-setting-values [data-test-run-retention-days 7]
        (is (= 1 (data-testing.run-retention/delete-expired-runs!)))
        (is (= #{(max first-id second-id)}
               (t2/select-pks-set :model/DataTestRun :id [:in [first-id second-id]])))))))

(deftest delete-expired-suite-runs-test
  (mt/with-temp [:model/TestSuite    {suite-id :id}   {}
                 :model/TestSuiteRun {old-id :id}     {:suite_id suite-id, :status :failed, :start_time (days-ago 9)}
                 :model/TestSuiteRun {recent-id :id}  {:suite_id suite-id, :status :passed, :start_time (days-ago 6)}
                 :model/TestSuiteRun {started-id :id} {:suite_id suite-id, :status :started, :start_time (days-ago 9)}
                 :model/TestSuiteRun {orphan-id :id}  {:suite_id nil, :status :passed, :start_time (days-ago 9)}]
    (let [remaining #(t2/select-pks-set :model/TestSuiteRun :id [:in [old-id recent-id started-id orphan-id]])]
      (testing "with retention off, every suite run is kept"
        (mt/with-temporary-setting-values [data-test-run-retention-days 0]
          (is (zero? (data-testing.run-retention/delete-expired-suite-runs!)))
          (is (= 4 (count (remaining))))))
      (testing "finished suite runs older than the retention period are deleted, the only run of a suite included"
        (mt/with-temporary-setting-values [data-test-run-retention-days 7]
          (is (= 2 (data-testing.run-retention/delete-expired-suite-runs!)))
          (is (= #{recent-id started-id} (remaining))))))))

(deftest init-schedules-the-prune-job-test
  (mt/with-temp-scheduler!
    (task/init! ::data-testing.run-retention/PruneTestRuns)
    (is (= [{:class    PruneTestRuns
             :triggers [{:key           "metabase.data-testing.run-retention.trigger"
                         :cron-schedule "0 0 0 * * ? *"}]}]
           (for [job   (mt/scheduler-current-tasks)
                 :when (= "metabase.data-testing.run-retention.job" (:key job))]
             {:class    (:class job)
              :triggers (mapv #(select-keys % [:key :cron-schedule]) (:triggers job))})))))

(defn- run-job!
  []
  (.execute (PruneTestRuns.) nil))

(deftest prune-job-prunes-the-runs-of-every-worktree-test
  (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "test-branch"}]
    (doseq [id [mdb/default-worktree-id worktree-id]]
      (testing (str "worktree " id)
        (mdb/with-worktree-scope id
          (mt/with-temp [:model/Transform     {transform-id :id} {}
                         :model/TransformTest {test-id :id}      {:transform_id transform-id
                                                                  :created_at   (days-ago 60)}
                         :model/DataTestRun   {last-id :id}      {:test_id    test-id
                                                                  :status     :error
                                                                  :start_time (days-ago 9)
                                                                  :result     result}
                         :model/DataTestRun   {orphan-id :id}    {:test_id    nil
                                                                  :status     :error
                                                                  :start_time (days-ago 9)}]
            (mt/with-temporary-setting-values [data-test-run-retention-days        7
                                               data-test-run-result-retention-days 7]
              (mdb/with-default-worktree-scope
                (run-job!)))
            (testing "the last run of a test stays without its result"
              (is (= [nil] (t2/select-fn-vec :result [:model/DataTestRun :result] :id last-id))))
            (testing "an expired run is deleted"
              (is (not (t2/exists? :model/DataTestRun :id orphan-id))))))))))

(deftest prune-job-goes-on-when-a-step-fails-test
  (mt/with-temp [:model/Transform     {transform-id :id} {}
                 :model/TransformTest {test-id :id}      {:transform_id transform-id, :created_at (days-ago 60)}]
    (doseq [[failing-step runs-deleted? results-cleared?]
            [[#'data-testing.run-retention/delete-expired-suite-runs! false true]
             [#'data-testing.run-retention/clear-expired-run-results! true false]]]
      (testing (str "when " (:name (meta failing-step)) " throws")
        (mt/with-temp [:model/DataTestRun {last-id :id}   {:test_id    test-id
                                                           :status     :error
                                                           :start_time (days-ago 9)
                                                           :result     result}
                       :model/DataTestRun {orphan-id :id} {:test_id    nil
                                                           :status     :error
                                                           :start_time (days-ago 9)}]
          (mt/with-temporary-setting-values [data-test-run-retention-days        7
                                             data-test-run-result-retention-days 7]
            (with-redefs-fn {failing-step (fn [& _] (throw (ex-info "step failed" {})))}
              #(mdb/with-default-worktree-scope
                 (run-job!)))
            (testing "the runs are deleted, unless the suite runs could not be"
              (is (= (not runs-deleted?) (t2/exists? :model/DataTestRun :id orphan-id))))
            (testing "the stored results are cleared, unless that step failed"
              (is (= (not results-cleared?) (some? (stored-result last-id)))))))))))

(deftest prune-job-uses-one-cutoff-for-every-step-test
  (let [boundary (days-ago 7)
        calls    (atom {})]
    (mt/with-temp [:model/Transform     {transform-id :id} {}
                   :model/TransformTest {test-id :id}      {:transform_id transform-id, :created_at (days-ago 60)}
                   :model/TestSuite     {suite-id :id}     {}
                   :model/DataTestRun   {member-id :id}    {:test_id    test-id
                                                            :status     :failed
                                                            :start_time (t/plus boundary (t/seconds 2))}
                   :model/DataTestRun   _                  {:test_id test-id, :status :passed, :start_time (days-ago 1)}
                   :model/TestSuiteRun  {suite-run-id :id} {:suite_id   suite-id
                                                            :status     :failed
                                                            :start_time (t/plus boundary (t/seconds 1))
                                                            :members    [{:test_type        :transform
                                                                          :test_entity_id   "x"
                                                                          :position         0
                                                                          :status           :failed
                                                                          :data_test_run_id member-id}]}]
      (mt/with-temporary-setting-values [data-test-run-retention-days 7]
        ;; in each worktree, every call to the cutoff is 3 seconds later than the one before, as if the steps ran apart
        (mt/with-dynamic-fn-redefs [data-testing.run-retention/retention-cutoff
                                    #(let [id (mdb/worktree-id)
                                           n  (get (swap! calls update id (fnil inc 0)) id)]
                                       (t/plus boundary (t/seconds (* 3 (dec n)))))]
          (mdb/with-default-worktree-scope
            (run-job!))))
      (testing "no suite run is kept without the run it names"
        (is (= (t2/exists? :model/TestSuiteRun :id suite-run-id)
               (t2/exists? :model/DataTestRun :id member-id)))))))
