(ns metabase-enterprise.data-testing.stats-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.analytics.stats :as stats]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(use-fixtures :once (fixtures/initialize :db))

(deftest data-test-metrics-test
  (testing "the stats ping counts saved tests of every type and the runs of the last 24 hours, without the feature too"
    (mt/with-premium-features #{}
      (let [before    (#'stats/data-test-metrics)
            hours-ago #(t/minus (t/offset-date-time) (t/hours %))]
        (mt/with-temp [:model/Card        {card-id :id}         {}
                       :model/Segment     {segment-id :id}      {}
                       :model/CardTest    {card-test-id :id}    {:card_id card-id}
                       :model/SegmentTest {segment-test-id :id} {:segment_id segment-id}
                       :model/DataTestRun _ {:test_type :card    :test_id card-test-id    :start_time (hours-ago 1)}
                       :model/DataTestRun _ {:test_type :segment :test_id segment-test-id :start_time (hours-ago 23)}
                       :model/DataTestRun _ {:test_type :card    :test_id card-test-id    :start_time (hours-ago 25)}]
          (is (= (merge-with + before {:data_tests 2 :data_test_runs_last_24h 2})
                 (#'stats/data-test-metrics))))))))
