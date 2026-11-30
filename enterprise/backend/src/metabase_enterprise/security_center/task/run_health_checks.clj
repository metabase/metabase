(ns metabase-enterprise.security-center.task.run-health-checks
  "Quartz task that refreshes the background health checks, runs every health check and sets the health check
  gauges, and [[start-recheck!]], which does the same on demand in the background."
  (:require
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.triggers :as triggers]
   [java-time.api :as t]
   [metabase-enterprise.security-center.health-checks :as health-checks]
   [metabase-enterprise.security-center.metrics :as metrics]
   [metabase.global-system.system :as global-system]
   [metabase.premium-features.core :as premium-features]
   [metabase.task.core :as task]
   [metabase.util :as u]
   [metabase.util.log :as log])
  (:import
   (java.util.concurrent ExecutorService Executors TimeUnit)
   (java.util.concurrent.atomic AtomicBoolean)
   (org.apache.commons.lang3.concurrent BasicThreadFactory)))

(set! *warn-on-reflection* true)

(def ^:private job-key "metabase.task.security-center.run-health-checks.job")
(def ^:private trigger-key "metabase.task.security-center.run-health-checks.trigger")

(defn- refresh-and-set-gauges!
  [opts]
  (let [timer  (u/start-timer)
        checks (health-checks/refresh-and-run-checks opts)]
    (metrics/set-health-check-gauges! checks)
    (metrics/set-health-checks-last-run!)
    (log/infof "Ran %d health checks in %sms: %s"
               (count checks) (u/since-ms timer) (frequencies (map :status checks)))))

(defn run-health-checks!
  "Refreshes every background health check unless a refresh ran in the last 5 minutes, runs every health check and
  sets the gauges. Does nothing when Security Center is off."
  []
  (when (premium-features/security-center-enabled?)
    ;; every node that starts before the first refresh has stored a result triggers this job; one refresh among them
    ;; is enough
    (refresh-and-set-gauges! {:skip-if-refreshed-within (t/minutes 5)})))

(def ^:private recheck-component
  "The thread that runs rechecks, started on the first one, so halting the system stops it."
  (global-system/mutable-component-handle ::recheck (constantly nil)))

(defn- start-recheck-component
  []
  {:executor (Executors/newSingleThreadExecutor
              (.build
               (doto (BasicThreadFactory/builder)
                 (.namingPattern "security-center-recheck-%d")
                 (.daemon true))))
   ;; set from the submit until the recheck ends, so [[refreshing?]] is true before the refresh takes its lock
   :pending  (AtomicBoolean. false)})

(defn- stop-recheck-component
  [{:keys [^ExecutorService executor]}]
  ;; interrupts a running refresh, which counts the databases it has not checked as timed out
  (.shutdownNow executor)
  (when-not (.awaitTermination executor 5 TimeUnit/SECONDS)
    (log/warn "The health check recheck did not stop within 5s")))

(defn refreshing?
  "Whether a refresh of the background health checks is running or about to run."
  []
  (or (some-> ^AtomicBoolean (:pending @recheck-component) .get)
      (health-checks/refreshing?)))

(defn start-recheck!
  "Starts a refresh of every background health check on a background thread, then runs every health check and sets the
  gauges, as the scheduled job does. Nonblocking. Returns true while a refresh is running, false when no background
  check applies."
  []
  (when (health-checks/background-checks?)
    (let [{:keys [^ExecutorService executor ^AtomicBoolean pending]}
          (global-system/ensure-started! recheck-component start-recheck-component stop-recheck-component)]
      (when (.compareAndSet pending false true)
        (try
          (.submit executor
                   ^Runnable (fn []
                               (try
                                 (refresh-and-set-gauges! {})
                                 (catch Throwable e
                                   (log/error e "Health check recheck failed"))
                                 (finally
                                   (.set pending false)))))
          (catch Throwable e
            (.set pending false)
            (throw e))))))
  (refreshing?))

(task/defjob RunHealthChecks
  "Periodically refresh the background health checks and set the health check gauges."
  {:saved-class "metabase_enterprise.security_center.task.run_health_checks.RunHealthChecks"
   :concurrent? false
   :worktree-scope :main}
  [_]
  (run-health-checks!))

(defmethod task/init! ::RunHealthChecks [_]
  (when (premium-features/security-center-enabled?)
    (let [minute   (rand-int 60)
          ;; Run at a random minute past 0:00, 6:00, 12:00, 18:00 UTC
          cron-str (format "0 %d 0/6 * * ? *" minute)
          job      (jobs/build
                    (jobs/of-type RunHealthChecks)
                    (jobs/with-identity (jobs/key job-key)))
          trigger  (triggers/build
                    (triggers/with-identity (triggers/key trigger-key))
                    (triggers/start-now)
                    (triggers/with-schedule
                     (cron/schedule
                      (cron/cron-schedule cron-str)
                      (cron/with-misfire-handling-instruction-do-nothing))))]
      (task/schedule-task! job trigger)
      ;; a background check shows "Not checked yet" until its first refresh, so do not wait up to six hours for it
      (when (health-checks/background-check-without-result?)
        (task/trigger-now! (jobs/key job-key))))))
