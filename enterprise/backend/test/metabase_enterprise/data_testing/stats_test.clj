(ns metabase-enterprise.data-testing.stats-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.stats :as data-testing.stats]
   [metabase-enterprise.data-testing.test-util :as data-testing.test-util]
   [metabase.analytics.stats :as stats]
   [metabase.app-db.core :as mdb]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

(deftest data-test-metrics-test
  (testing "counts saved card and segment tests, and the runs of the last 24 hours, with no premium features"
    (mt/with-premium-features #{}
      (let [before (#'stats/data-test-metrics)
            run    (fn [test-type test-id hours-ago]
                     {:test_type  test-type
                      :test_id    test-id
                      :start_time (t/minus (t/offset-date-time) (t/hours hours-ago))})]
        (mt/with-temp [:model/Card        {card-id :id}         {}
                       :model/Segment     {segment-id :id}      {}
                       :model/CardTest    {card-test-id :id}    {:card_id card-id}
                       :model/SegmentTest {segment-test-id :id} {:segment_id segment-id}
                       :model/DataTestRun _                     (run :card    card-test-id    1)
                       :model/DataTestRun _                     (run :card    card-test-id    2)
                       :model/DataTestRun _                     (run :segment segment-test-id 23)
                       :model/DataTestRun _                     (run :card    card-test-id    25)]
          (is (= (merge-with + before {:data_tests 2 :data_test_runs_last_24h 3})
                 (#'stats/data-test-metrics))))))))

(deftest every-saved-test-type-is-counted-test
  (testing "the saved tests of transforms, cards, actions, segments and measures are each counted"
    (let [before (:tests (data-testing.stats/data-test-counts (t/offset-date-time)))]
      (mt/with-temp [:model/Transform     {transform-id :id} {}
                     :model/Card          {card-id :id}      {}
                     :model/Segment       {segment-id :id}   (data-testing.test-util/from-google-segment)
                     :model/Measure       {measure-id :id}   (data-testing.test-util/from-google-measure)
                     :model/TransformTest _                  {:transform_id transform-id}
                     :model/CardTest      _                  {:card_id card-id}
                     :model/SegmentTest   _                  {:segment_id segment-id}
                     :model/MeasureTest   _                  {:measure_id measure-id}]
        (mt/with-actions-enabled
          (mt/with-actions [_ {:type :model :dataset_query (data-testing.test-util/table-query :categories)}
                            {:keys [action-id]} {}]
            (mt/with-temp [:model/ActionTest _ {:action_id action-id}]
              (is (= (+ before 5)
                     (:tests (data-testing.stats/data-test-counts (t/offset-date-time))))))))))))

(deftest run-started-at-the-cutoff-is-counted-test
  (testing "a run that started exactly at `since` is counted, and one that started a second earlier is not"
    (let [since  (t/truncate-to (t/minus (t/offset-date-time) (t/hours 1)) :seconds)
          before (:runs (data-testing.stats/data-test-counts since))]
      (mt/with-temp [:model/Card        {card-id :id}      {}
                     :model/CardTest    {card-test-id :id} {:card_id card-id}
                     :model/DataTestRun _                  {:test_type :card :test_id card-test-id :start_time since}
                     :model/DataTestRun _                  {:test_type :card :test_id card-test-id
                                                            :start_time (t/minus since (t/seconds 1))}]
        (is (= (inc before)
               (:runs (data-testing.stats/data-test-counts since))))))))

(deftest rows-of-other-worktrees-are-left-out-test
  (testing "tests and runs saved in a branch worktree are not counted in the main app"
    (let [before (#'stats/data-test-metrics)]
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch (mt/random-name)}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Card        {card-id :id}      {}
                         :model/CardTest    {card-test-id :id} {:card_id card-id}
                         :model/DataTestRun _                  {:test_type :card :test_id card-test-id
                                                                :start_time (t/offset-date-time)}]
            (testing "premise: the branch worktree counts them"
              (is (= {:data_tests 1 :data_test_runs_last_24h 1}
                     (merge-with - (#'stats/data-test-metrics)
                                 (mdb/with-default-worktree-scope (#'stats/data-test-metrics))))))
            (testing "the main app does not"
              (is (= before (mdb/with-default-worktree-scope (#'stats/data-test-metrics)))))))))))
