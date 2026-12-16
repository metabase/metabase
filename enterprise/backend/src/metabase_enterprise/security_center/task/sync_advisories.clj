(ns metabase-enterprise.security-center.task.sync-advisories
  "Quartz task that periodically fetches advisories from HM, re-evaluates
   matching queries against the appdb, and sends repeat notifications for
   unacknowledged active/error advisories."
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [java-time.api :as t]
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase-enterprise.security-center.fetch :as fetch]
   [metabase-enterprise.security-center.matching :as matching]
   [metabase-enterprise.security-center.metrics :as metrics]
   [metabase-enterprise.security-center.notification :as notification]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase-enterprise.security-center.version :as version]
   [metabase.config.core :as config]
   [metabase.premium-features.core :as premium-features]
   [metabase.settings.core :as setting]
   [metabase.task.core :as task]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(def ^:private job-key "metabase.task.security-center.sync-advisories.job")
(def ^:private trigger-key "metabase.task.security-center.sync-advisories.trigger")

;;; ----------------------------------------- Repeat notifications --------------------------------------------------

(defn- due-for-notification?
  "True if enough time has passed since `last_notified_at` for this advisory's
   severity cadence. Always true if never notified."
  [{:keys [severity last_notified_at]}]
  (if (nil? last_notified_at)
    true
    (let [days   (settings/repeat-days-for-severity severity)
          cutoff (t/minus (t/offset-date-time) (t/days days))]
      (t/before? (t/offset-date-time last_notified_at) cutoff))))

(defn- unacknowledged-active-advisories
  "Return all unacknowledged advisories whose match status for the running version is one of
  [[version/impacting-statuses]]."
  []
  (version/impacting-advisories
   (security-center.db/unacknowledged-advisories-with-statuses version/impacting-statuses)))

(defn send-repeat-notifications!
  "Check all unacknowledged active/error advisories and send repeat notifications
   for those that are due based on their severity cadence."
  []
  (doseq [advisory (unacknowledged-active-advisories)
          :when (due-for-notification? advisory)]
    (try
      (notification/notify-advisory! advisory)
      (catch Exception e
        (log/errorf "Failed to send repeat notification for advisory %s: %s"
                    (:advisory_id advisory) (ex-message e))))))

;;; ----------------------------------------- Sync + evaluate + notify -----------------------------------------------

(defn sync-and-evaluate!
  "Fetch advisories, re-evaluate all, and send repeat notifications. Records the outcome of the run in
   `security-center-last-sync-attempted-at` and `security-center-last-sync-error`, moves
   `security-center-last-synced-at` and `security-center-fetched-engine-version` only when the fetch succeeds, and
   records the running version in `security-center-last-evaluated-version` when the version has a tag."
  []
  (when (premium-features/security-center-enabled?)
    (log/info "Syncing security advisories")
    (let [tag          (:tag config/mb-version-info)
          attempted-at (t/offset-date-time)
          sync-error   (try
                         (fetch/sync-advisories!)
                         nil
                         (catch Exception e
                           (log/error e "Error syncing advisories from HM")
                           (or (ex-message e) (str e))))]
      (try
        (matching/evaluate-all-advisories!)
        (catch Exception e
          (log/warnf "Error re-evaluating advisories: %s" (ex-message e))))
      (try
        (send-repeat-notifications!)
        (catch Exception e
          (log/errorf "Error sending repeat notifications: %s" (ex-message e))))
      (setting/set-many!
       (cond-> {:security-center-last-sync-attempted-at attempted-at
                :security-center-last-sync-error        sync-error}
         (nil? sync-error) (assoc :security-center-last-synced-at         attempted-at
                                  :security-center-fetched-engine-version matching/engine-version)
         tag               (assoc :security-center-last-evaluated-version tag))))
    (metrics/refresh-metrics!)))

(task/defjob SyncAdvisories
  "Periodically fetch and re-evaluate security advisories."
  {:saved-class "metabase_enterprise.security_center.task.sync_advisories.SyncAdvisories"
   :concurrent? false
   :worktree-scope :main}
  [_]
  (sync-and-evaluate!))

(defmethod task/init! ::SyncAdvisories [_]
  (when (premium-features/security-center-enabled?)
    (let [minute  (rand-int 60)
          ;; Run at a random minute past 0:00, 6:00, 12:00, 18:00 UTC
          cron-str (format "0 %d 0/6 * * ? *" minute)
          job     (jobs/build
                   (jobs/of-type SyncAdvisories)
                   (jobs/with-identity (jobs/key job-key)))
          trigger (triggers/build
                   (triggers/with-identity (triggers/key trigger-key))
                   (triggers/start-now)
                   (triggers/with-schedule
                    (cron/schedule
                     (cron/cron-schedule cron-str)
                     (cron/with-misfire-handling-instruction-do-nothing))))]
      (task/schedule-task! job trigger)
      (let [tag (:tag config/mb-version-info)]
        (cond
          ;; first run of the feature: sync right away to seed advisories
          (not (settings/security-center-last-synced-at))
          (task/trigger-now! (jobs/key job-key))

          ;; stored matching queries were chosen for another engine: fetch them all again, which also re-evaluates
          (not= matching/engine-version (settings/security-center-fetched-engine-version))
          (task/trigger-now! (jobs/key job-key))

          ;; statuses were computed for another version: re-evaluate on this node, which runs the new version. A build
          ;; without a tag skips this, so it neither re-evaluates on every start nor clears the stored version.
          (and tag (not= tag (settings/security-center-last-evaluated-version)))
          (do (matching/evaluate-all-advisories!)
              (settings/security-center-last-evaluated-version! tag))))
      ;; Populate metrics from existing appdb state so freshness and vulnerability
      ;; gauges survive restarts without waiting for the next scheduled sync.
      (metrics/refresh-metrics!))))
