(ns metabase-enterprise.data-testing.run-retention
  "Prunes the history of test runs and suite runs. Stored results have a retention setting of their own, shorter by
  default, since they are most of a row's size."
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.models.data-test-run :as data-testing.models.data-test-run]
   [metabase-enterprise.data-testing.models.test-suite-run :as data-testing.models.test-suite-run]
   [metabase-enterprise.data-testing.run-tracking :as run-tracking]
   [metabase-enterprise.data-testing.settings :as data-testing.settings]
   [metabase.app-db.core :as app-db]
   [metabase.task.core :as task]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(def ^:private batch-size app-db/update-partition-size)

(mu/defn- cutoff :- [:maybe ms/TemporalInstant]
  "The instant `retention-days` days ago, or nil when it is 0 and nothing expires."
  [retention-days :- :int]
  (when (pos-int? retention-days)
    (t/minus (t/offset-date-time) (t/days retention-days))))

(mu/defn- in-batches! :- :int
  "Call `handle-batch!` on each set of ids `batch-ids` returns, until one is empty or equals the one before, which
  means `handle-batch!` changed nothing. Returns the sum of what `handle-batch!` returned."
  [batch-ids     :- [:=> [:cat] [:maybe [:set ms/PositiveInt]]]
   handle-batch! :- [:=> [:cat [:sequential ms/PositiveInt]] :int]]
  (loop [total 0, previous nil]
    (let [ids (batch-ids)]
      (if (or (empty? ids) (= ids previous))
        total
        (recur (+ total (long (handle-batch! (vec ids)))) ids)))))

(mu/defn clear-expired-run-results! :- :int
  "Clear the stored result of every run older than `data-test-run-result-retention-days`, and return how many were
  cleared. Clears nothing when the setting is 0."
  []
  (if-let [result-cutoff (cutoff (data-testing.settings/data-test-run-result-retention-days))]
    (in-batches! #(data-testing.db/test-run-ids-with-result-before result-cutoff batch-size)
                 data-testing.models.data-test-run/clear-results-of-runs!)
    0))

(mu/defn- retention-cutoff :- [:maybe ms/TemporalInstant]
  "The instant `data-test-run-retention-days` days ago, or nil when it is 0."
  []
  (cutoff (data-testing.settings/data-test-run-retention-days)))

(mu/defn delete-expired-runs! :- :int
  "Delete every finished run that started before `run-cutoff`, except the newest run of each test that still exists,
  and return how many were deleted. `run-cutoff` defaults to [[retention-cutoff]]; nil deletes nothing."
  ([]
   (delete-expired-runs! (retention-cutoff)))
  ([run-cutoff :- [:maybe ms/TemporalInstant]]
   (if run-cutoff
     (in-batches! #(data-testing.db/expired-test-run-ids run-cutoff batch-size)
                  data-testing.models.data-test-run/delete-data-test-runs!)
     0)))

(mu/defn delete-expired-suite-runs! :- :int
  "Delete every finished suite run that started before `run-cutoff`, and return how many were deleted. `run-cutoff`
  defaults to [[retention-cutoff]]; nil deletes nothing.

  A suite run starts no later than the runs it names. Called before [[delete-expired-runs!]] with the same
  `run-cutoff`, this leaves no finished suite run naming a deleted run."
  ([]
   (delete-expired-suite-runs! (retention-cutoff)))
  ([run-cutoff :- [:maybe ms/TemporalInstant]]
   (if run-cutoff
     (in-batches! #(data-testing.db/expired-suite-run-ids run-cutoff batch-size)
                  data-testing.models.test-suite-run/delete-test-suite-runs!)
     0)))

(task/defjob PruneTestRuns
  "Delete the test runs and suite runs older than `data-test-run-retention-days`, and clear the stored results of runs
  older than `data-test-run-result-retention-days`. A failed step does not stop the others, except that no test run is
  deleted when deleting suite runs failed: a kept suite run names its runs in JSON, which the run delete cannot read."
  {:saved-class    "metabase_enterprise.data_testing.run_retention.PruneTestRuns"
   :worktree-scope :each}
  [_]
  ;; one cutoff for both steps, so that no run is deleted that a kept finished suite run names
  (let [run-cutoff (retention-cutoff)
        suite-runs (run-tracking/call-or-log-failure "delete expired suite runs"
                                                     #(delete-expired-suite-runs! run-cutoff))
        deleted    (if suite-runs
                     (run-tracking/call-or-log-failure "delete expired test runs"
                                                       #(delete-expired-runs! run-cutoff))
                     (log/warn "Skipped deleting expired test runs, since deleting expired suite runs failed"))
        cleared    (run-tracking/call-or-log-failure "clear expired test run results" clear-expired-run-results!)
        [suite-runs deleted cleared] (map #(or % 0) [suite-runs deleted cleared])]
    (when (pos? (+ suite-runs deleted cleared))
      (log/infof "Deleted %d suite runs and %d test runs, and cleared the stored results of %d test runs"
                 suite-runs deleted cleared))))

(def ^:private job-key     "metabase.data-testing.run-retention.job")
(def ^:private trigger-key "metabase.data-testing.run-retention.trigger")

(defmethod task/init! ::PruneTestRuns [_]
  (let [job     (jobs/build
                 (jobs/of-type PruneTestRuns)
                 (jobs/with-identity (jobs/key job-key)))
        trigger (triggers/build
                 (triggers/with-identity (triggers/key trigger-key))
                 (triggers/start-now)
                 (triggers/with-schedule
                  (cron/cron-schedule "0 0 0 * * ? *")))]
    (task/schedule-task! job trigger)))
