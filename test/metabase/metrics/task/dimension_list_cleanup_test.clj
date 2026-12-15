(ns metabase.metrics.task.dimension-list-cleanup-test
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.metrics.dimension-list-cleanup :as dimension-list-cleanup]
   [metabase.metrics.settings :as metrics.settings]
   [metabase.metrics.task.dimension-list-cleanup :as task.dimension-list-cleanup]
   [metabase.metrics.test-util :as metrics.tu]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.core :as task]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u])
  (:import
   (java.util Date)
   (metabase.metrics.task.dimension_list_cleanup MetricDimensionListCleanup)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(defn- run-pending-cleanup! []
  (#'task.dimension-list-cleanup/run-pending-cleanup!))

(deftest dry-run-comes-first-and-does-not-count-as-the-real-run-test
  (mt/with-temporary-setting-values [metric-dimension-list-cleanup-mode     nil
                                     metric-dimension-list-cleanup-finished nil
                                     metric-dimension-list-cleanup-report   nil]
    (mt/with-temp [:model/Card {card-id :id} {:type :metric, :dataset_query (metrics.tu/count-metric-query :orders)}]
      (let [stored (metrics.tu/store-unedited-default-list! card-id)]
        (testing "on an instance that was not switched, the pending run is a dry run"
          (is (=? {:dry-run true, :cleared pos-int?}
                  (run-pending-cleanup!)))
          (is (= stored (metrics.tu/curated-dimensions card-id)))
          (is (= :dry-run (metrics.settings/metric-dimension-list-cleanup-finished))))
        (testing "the report of the run is kept, with the time the run finished at"
          (is (=? {:dry-run true, :cleared pos-int?, :kept-lists vector?, :finished-at string?}
                  (metrics.settings/metric-dimension-list-cleanup-report))))
        (testing "a finished dry run is not run again"
          (is (nil? (run-pending-cleanup!))))
        (testing "a run that throws records nothing, so the real run stays pending"
          (mt/with-temporary-setting-values [metric-dimension-list-cleanup-mode :clear]
            (mt/with-dynamic-fn-redefs [dimension-list-cleanup/clean-up!
                                        (fn [_options] (throw (ex-info "The run failed" {})))]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The run failed" (run-pending-cleanup!))))
            (is (= :dry-run (metrics.settings/metric-dimension-list-cleanup-finished)))
            (is (=? {:dry-run true} (metrics.settings/metric-dimension-list-cleanup-report)))))
        (testing "once the instance is switched to :clear, the real run is pending although the dry run finished"
          (mt/with-temporary-setting-values [metric-dimension-list-cleanup-mode :clear]
            (task.tu/execute-job! (MetricDimensionListCleanup.))
            (is (nil? (metrics.tu/curated-dimensions card-id)))
            (is (= :clear (metrics.settings/metric-dimension-list-cleanup-finished)))
            (is (=? {:dry-run false} (metrics.settings/metric-dimension-list-cleanup-report)))
            (testing "and is not run again"
              (is (nil? (run-pending-cleanup!))))))
        (testing "after the real run nothing is pending, whatever the mode"
          (is (= :dry-run (metrics.settings/metric-dimension-list-cleanup-mode)))
          (is (nil? (run-pending-cleanup!))))))))

(deftest mode-other-than-clear-is-a-dry-run-test
  (mt/with-temporary-setting-values [metric-dimension-list-cleanup-mode :clear]
    (is (= :clear (metrics.settings/metric-dimension-list-cleanup-mode))))
  (mt/with-temporary-setting-values [metric-dimension-list-cleanup-mode :cleared]
    (is (= :dry-run (metrics.settings/metric-dimension-list-cleanup-mode)))))

(deftest job-is-scheduled-only-while-a-run-is-pending-test
  (let [job-key "metabase.task.metric-dimension-list-cleanup.job"
        init!   #(task/init! ::task.dimension-list-cleanup/MetricDimensionListCleanup)]
    (testing "an instance with a run to finish schedules the job to fire once, five minutes after the start"
      (mt/with-temporary-setting-values [metric-dimension-list-cleanup-mode     nil
                                         metric-dimension-list-cleanup-finished nil]
        (mt/with-temp-scheduler!
          (let [five-minutes           (* 5 60 1000)
                before                 (u/now-epoch-ms)
                _                      (init!)
                after                  (u/now-epoch-ms)
                [trigger :as triggers] (:triggers (task/job-info job-key))]
            (is (= 1 (count triggers)))
            (is (= "metabase.task.metric-dimension-list-cleanup.trigger" (:key trigger)))
            (is (<= (+ before five-minutes)
                    (.getTime ^Date (:next-fire-time trigger))
                    (+ after five-minutes)))
            (is (= (:next-fire-time trigger) (:final-fire-time trigger)))))))
    (testing "once the real run has finished, a start schedules nothing"
      (mt/with-temporary-setting-values [metric-dimension-list-cleanup-finished :clear]
        (mt/with-temp-scheduler!
          (init!)
          (is (not (task/job-exists? job-key))))))))

(defn- edited-default-list!
  "Store for the metric Card with `card-id` the default list with the display name of its first entry edited."
  [card-id]
  (metrics.tu/store-curated-dimensions! card-id (assoc-in (metrics.tu/store-unedited-default-list! card-id)
                                                          [0 :display-name] "Edited")))

(deftest job-cleans-up-and-reports-every-worktree-test
  (mt/with-temporary-setting-values [metric-dimension-list-cleanup-mode     :clear
                                     metric-dimension-list-cleanup-finished nil
                                     metric-dimension-list-cleanup-report   nil]
    (let [metric {:type :metric, :dataset_query (metrics.tu/count-metric-query :orders)}]
      (mt/with-temp [:model/Card {default-unedited-id :id} metric
                     :model/Card {default-edited-id :id}   metric]
        (metrics.tu/store-unedited-default-list! default-unedited-id)
        (edited-default-list! default-edited-id)
        (worktree.tu/with-worktree [worktree-id]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/Card {worktree-unedited-id :id} metric
                           :model/Card {worktree-edited-id :id}   metric]
              (metrics.tu/store-unedited-default-list! worktree-unedited-id)
              (edited-default-list! worktree-edited-id)
              (testing "premise: the metrics of the worktree store lists, and are not in the default worktree"
                (is (some? (metrics.tu/curated-dimensions worktree-unedited-id)))
                (is (nil? (mdb/with-default-worktree-scope
                            (metrics.tu/curated-dimensions worktree-unedited-id)))))
              (let [;; What a real run would do in each worktree alone, to add up by hand.
                    worktree-reports (let [reports (atom [])]
                                       (mdb/with-default-worktree-scope
                                         (task/run-in-each-worktree
                                          #(swap! reports conj (dimension-list-cleanup/clean-up!))))
                                       @reports)
                    run-report       (mdb/with-default-worktree-scope (run-pending-cleanup!))
                    kept-ids         (set (map :card-id (:kept-lists run-report)))]
                (testing "the unedited list of each worktree is cleared"
                  (is (nil? (metrics.tu/curated-dimensions worktree-unedited-id)))
                  (is (nil? (mdb/with-default-worktree-scope
                              (metrics.tu/curated-dimensions default-unedited-id)))))
                (testing "the report lists the kept list of each worktree"
                  (is (contains? kept-ids default-edited-id))
                  (is (contains? kept-ids worktree-edited-id)))
                (testing "premise: at least two worktrees have a list to clear and a list to keep"
                  (is (<= 2 (count (filter #(and (pos? (:cleared %)) (pos? (:kept %))) worktree-reports)))))
                (testing "the report adds up the counts of the worktrees"
                  (doseq [k [:lists :cleared :kept :display-names-removed]]
                    (testing k
                      (is (= (apply + (map k worktree-reports))
                             (get run-report k)))))
                  (is (= (apply merge-with + (map :kept-reasons worktree-reports))
                         (:kept-reasons run-report))))))))))))
