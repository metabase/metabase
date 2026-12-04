(ns metabase.change-log.task.truncate-change-log
  "Deletes `change_log` entries older than 30 days. Like `metabase.audit-app.task.truncate-audit-tables`, it runs
  every 12 hours and deletes in batches of 50,000, with the same statements."
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.change-log.db :as change-log.db]
   [metabase.task.core :as task]))

(set! *warn-on-reflection* true)

(def ^:private retention-days 30)

(def ^:private batch-size 50000)

(def ^:private job-key (jobs/key "metabase.change-log.task.truncate-change-log.job"))

(def ^:private trigger-key (triggers/key "metabase.change-log.task.truncate-change-log.trigger"))

(defn- truncate-change-log! [batch-size]
  (let [cutoff (t/minus (t/offset-date-time) (t/days retention-days))]
    (loop []
      (when (= batch-size (case (mdb/db-type)
                            (:postgres :h2) (change-log.db/delete-before-by-id-subquery! cutoff batch-size)
                            :mysql          (change-log.db/delete-before-with-limit! cutoff batch-size)))
        (recur)))))

(task/defjob TruncateChangeLog
  "Deletes the entries of `change_log` older than 30 days, in each remote sync worktree."
  {:saved-class    "metabase.change_log.task.truncate_change_log.TruncateChangeLog"
   :worktree-scope :each}
  [_]
  (truncate-change-log! batch-size))

(defmethod task/init! ::TruncateChangeLog [_]
  (task/schedule-task!
   (jobs/build
    (jobs/of-type TruncateChangeLog)
    (jobs/with-identity job-key))
   (triggers/build
    (triggers/with-identity trigger-key)
    (triggers/start-now)
    (triggers/with-schedule
     (cron/schedule
      (cron/cron-schedule "0 0 */12 * * ? *")
      (cron/with-misfire-handling-instruction-do-nothing))))))
