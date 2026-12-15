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

;;; The app DB of the tests holds the metrics of other tests too, so a test that runs the job limits the cleanup to
;;; its own Cards, with [[metrics.tu/with-dimension-list-cleanup-limited-to]].

(defn- run-pending-cleanup! []
  (#'task.dimension-list-cleanup/run-pending-cleanup!))

(defn- edited-default-list!
  "Store for the metric Card with `card-id` the default list with the display name of its first entry edited."
  [card-id]
  (metrics.tu/store-curated-dimensions! card-id (assoc-in (metrics.tu/store-unedited-default-list! card-id)
                                                          [0 :display-name] "Edited")))

(deftest job-cleans-up-once-and-records-its-report-test
  (mt/with-temporary-setting-values [metric-dimension-list-cleanup-finished nil
                                     metric-dimension-list-cleanup-report   nil]
    (let [metric {:type :metric, :dataset_query (metrics.tu/count-metric-query :orders)}]
      (mt/with-temp [:model/Card {unedited-id :id} metric
                     :model/Card {edited-id :id}   metric]
        (metrics.tu/with-dimension-list-cleanup-limited-to [unedited-id edited-id]
          (let [unedited (metrics.tu/store-unedited-default-list! unedited-id)]
            (edited-default-list! edited-id)
            (testing "a run that throws records nothing, so the cleanup is still to do"
              (mt/with-dynamic-fn-redefs [dimension-list-cleanup/clean-up!
                                          (fn [& _] (throw (ex-info "The run failed" {})))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The run failed" (run-pending-cleanup!))))
              (is (false? (metrics.settings/metric-dimension-list-cleanup-finished)))
              (is (nil? (metrics.settings/metric-dimension-list-cleanup-report))))
            (testing "on an instance that has not finished the cleanup, the job clears the unedited list"
              (task.tu/execute-job! (MetricDimensionListCleanup.))
              (is (nil? (metrics.tu/curated-dimensions unedited-id))))
            (testing "the job records that the cleanup finished"
              (is (true? (metrics.settings/metric-dimension-list-cleanup-finished))))
            (testing "the job stores the report of the run, with the time the run finished at"
              (is (=? {:lists        2
                       :cleared      1
                       :kept         1
                       :kept-reasons {:display-name 1}
                       :kept-lists   [{:card-id edited-id, :reason "display-name"}]
                       :finished-at  string?}
                      (metrics.settings/metric-dimension-list-cleanup-report))))
            (testing "once the cleanup has finished, the job leaves a list that the cleanup clears as it is"
              (metrics.tu/store-curated-dimensions! unedited-id unedited)
              (is (nil? (run-pending-cleanup!)))
              (task.tu/execute-job! (MetricDimensionListCleanup.))
              (is (= unedited (metrics.tu/curated-dimensions unedited-id))))))))))

(deftest job-is-scheduled-until-the-cleanup-has-finished-test
  (let [job-key "metabase.task.metric-dimension-list-cleanup.job"
        init!   #(task/init! ::task.dimension-list-cleanup/MetricDimensionListCleanup)]
    (testing (str "an instance that has not finished the cleanup schedules the job to fire once, five minutes after "
                  "the start")
      (mt/with-temporary-setting-values [metric-dimension-list-cleanup-finished nil]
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
    (testing "once the cleanup has finished, a start schedules nothing"
      (mt/with-temporary-setting-values [metric-dimension-list-cleanup-finished true]
        (mt/with-temp-scheduler!
          (init!)
          (is (not (task/job-exists? job-key))))))))

(deftest job-cleans-up-and-reports-every-worktree-test
  (mt/with-temporary-setting-values [metric-dimension-list-cleanup-finished nil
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
              (let [run-report (metrics.tu/with-dimension-list-cleanup-limited-to [default-unedited-id
                                                                                   default-edited-id
                                                                                   worktree-unedited-id
                                                                                   worktree-edited-id]
                                 (mdb/with-default-worktree-scope (run-pending-cleanup!)))]
                (testing "the unedited list of each worktree is cleared"
                  (is (nil? (metrics.tu/curated-dimensions worktree-unedited-id)))
                  (is (nil? (mdb/with-default-worktree-scope
                              (metrics.tu/curated-dimensions default-unedited-id)))))
                (testing "the report lists the kept list of each worktree, the default worktree first"
                  (is (= [default-edited-id worktree-edited-id]
                         (map :card-id (:kept-lists run-report)))))
                ;; Each of the two worktrees has one list that is cleared, and one that is kept for its display name
                ;; and loses the others.
                (testing "the report adds up the counts of the worktrees"
                  (is (= {:lists 4, :default-list 2, :cleared 2, :kept 2, :display-names-removed 2}
                         (into {} (filter (comp pos-int? val)) (dissoc run-report :kept-reasons :kept-lists))))
                  (is (= {:display-name 2}
                         (:kept-reasons run-report))))
                (testing "the stored report is that of every worktree"
                  (is (=? {:lists 4, :cleared 2, :kept 2}
                          (metrics.settings/metric-dimension-list-cleanup-report))))))))))))
