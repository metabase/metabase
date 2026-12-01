(ns metabase-enterprise.data-testing.run-retention
  "Prunes the history of test runs. The stored result of a run is kept for a shorter time than the run itself, since
  it is by far the larger part of the row."
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [java-time.api :as t]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.models.data-test-run :as data-testing.models.data-test-run]
   [metabase-enterprise.data-testing.models.test-suite-run :as data-testing.models.test-suite-run]
   [metabase-enterprise.data-testing.settings :as data-testing.settings]
   [metabase.task.core :as task]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(def ^:private batch-size 1000)

(mu/defn- cutoff :- [:maybe ms/TemporalInstant]
  "The instant `retention-days` days ago, or nil when `retention-days` is 0 and nothing expires."
  [retention-days :- :int]
  (when (pos-int? retention-days)
    (t/minus (t/offset-date-time) (t/days retention-days))))

(mu/defn- in-batches! :- :int
  "Call `batch-ids` for a set of at most [[batch-size]] ids and `handle-batch!` on them, until no ids are left. Stops
  when a batch comes back unchanged, since `handle-batch!` then left its rows as they were and would never finish.
  Returns how many ids were handled."
  [batch-ids     :- [:=> [:cat] [:maybe [:set ms/PositiveInt]]]
   handle-batch! :- [:=> [:cat [:sequential ms/PositiveInt]] :any]]
  (loop [total 0, previous nil]
    (let [ids (batch-ids)]
      (if (or (empty? ids) (= ids previous))
        total
        (do
          (handle-batch! (vec ids))
          (recur (+ total (count ids)) ids))))))

(mu/defn clear-expired-run-results! :- :int
  "Clear the stored result of every run that started more than `data-test-run-result-retention-days` days ago, and
  return how many were cleared. The runs stay. Clears nothing when the setting is 0."
  []
  (if-let [cutoff (cutoff (data-testing.settings/data-test-run-result-retention-days))]
    (in-batches! #(data-testing.db/test-run-ids-with-result-before cutoff batch-size)
                 data-testing.models.data-test-run/clear-results-of-runs!)
    0))

(mu/defn delete-expired-runs! :- :int
  "Delete every finished run that started more than `data-test-run-retention-days` days ago, except the newest run of
  each test that still exists, and return how many were deleted. Deletes nothing when the setting is 0."
  []
  (if-let [cutoff (cutoff (data-testing.settings/data-test-run-retention-days))]
    (in-batches! #(data-testing.db/expired-test-run-ids cutoff batch-size)
                 data-testing.models.data-test-run/delete-data-test-runs!)
    0))

(mu/defn delete-expired-suite-runs! :- :int
  "Delete every finished suite run that started more than `data-test-run-retention-days` days ago, and return how many
  were deleted. Deletes nothing when the setting is 0.

  A suite run names the runs of its members, and starts no later than they do. Run before [[delete-expired-runs!]]
  with the same retention period, this leaves no suite run that names a deleted run."
  []
  (if-let [cutoff (cutoff (data-testing.settings/data-test-run-retention-days))]
    (in-batches! #(data-testing.db/expired-suite-run-ids cutoff batch-size)
                 data-testing.models.test-suite-run/delete-test-suite-runs!)
    0))

(defn- logging-failure
  "Call `prune!` and return what it returns, or log why it failed and return 0. An `InterruptedException` is rethrown,
  so that the thread can be stopped."
  [description prune!]
  (try
    (prune!)
    (catch InterruptedException e
      (throw e))
    (catch Throwable e
      (log/errorf e "Failed to %s" description)
      0)))

(task/defjob PruneTestRuns
  "Delete the test runs older than their retention period, and clear the stored results of those older than theirs."
  {:saved-class    "metabase_enterprise.data_testing.run_retention.PruneTestRuns"
   :worktree-scope :each}
  [_]
  (let [suite-runs (logging-failure "delete expired suite runs" delete-expired-suite-runs!)
        deleted    (logging-failure "delete expired test runs" delete-expired-runs!)
        cleared    (logging-failure "clear expired test run results" clear-expired-run-results!)]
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
