(ns metabase.core.core
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.tools.trace :as trace]
   [environ.core :as env]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.api-keys.usage :as api-keys.usage]
   [metabase.api-routes.core :as api-routes]
   [metabase.app-db.core :as mdb]
   [metabase.batch-processing.core :as batch-processing]
   [metabase.classloader.core :as classloader]
   [metabase.cloud-migration.core :as cloud-migration]
   [metabase.config.core :as config]
   [metabase.core.config-from-file :as config-from-file]
   [metabase.core.init]
   [metabase.core.perf :as perf]
   [metabase.driver.mysql]
   [metabase.driver.postgres]
   [metabase.embedding.settings :as embed.settings]
   [metabase.events.core :as events]
   [metabase.global-system.system :as global-system]
   [metabase.initialization-status.core :as init-status]
   [metabase.llm.startup :as llm.startup]
   [metabase.logger.core :as logger]
   [metabase.mcp.http-handler :as mcp.http-handler]
   [metabase.mq.core :as mq]
   [metabase.notification.core :as notification]
   [metabase.oauth-server.api :as oauth-server.api]
   [metabase.plugins.core :as plugins]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.queue-listener.core :as queue-listener]
   [metabase.sample-data.core :as sample-data]
   [metabase.search.embeddings.startup :as embeddings.startup]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.task.search-index :as search.task]
   [metabase.server.core :as server]
   [metabase.settings.core :as setting]
   [metabase.setup.core :as setup]
   [metabase.sso.auth-wrapper :as auth-wrapper]
   [metabase.startup.core :as startup]
   [metabase.system.core :as system]
   [metabase.task.core :as task]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.quick-task :as quick-task]
   [metabase.util.system-info :as u.system-info]
   [metabase.warehouses.models.database :as database])
  (:import
   (java.lang.management ManagementFactory)
   (sun.misc Signal SignalHandler)))

(set! *warn-on-reflection* true)

(comment
  metabase.core.init/keep-me
  ;; Load up the drivers shipped as part of the main codebase, so they will show up in the list of available DB types.
  ;; H2 is intentionally omitted: lazy-loaded on demand so the H2 library can be absent from the classpath.
  metabase.driver.mysql/keep-me
  metabase.driver.postgres/keep-me
  ;; Make sure the custom Metabase logger code gets loaded up so we use our custom logger for performance reasons.
  logger/keep-me)

;; don't i18n this, it's legalese
(log/info
 (format "\nMetabase %s" config/mb-version-string)
 (format "\n\nCopyright © %d Metabase, Inc." (.getYear (java.time.LocalDate/now)))
 (str "\n\n"
      (if config/ee-available?
        (str "Metabase Enterprise Edition extensions are PRESENT."
             "\n\n"
             "Usage of Metabase Enterprise Edition features are subject to the Metabase Commercial License."
             "See https://www.metabase.com/license/commercial for details.")
        "Metabase Enterprise Edition extensions are NOT PRESENT.")))

;;; --------------------------------------------------- Info Metric---------------------------------------------------

(defmethod analytics.core/known-labels :metabase-info/build
  [_]
  ;; We need to update the labels configured for this metric before we expose anything new added to `mb-version-info`
  [(merge (select-keys config/mb-version-info [:tag :hash :date])
          {:version       config/mb-version-string
           :major-version (config/current-major-version)})])

(defmethod analytics.core/initial-value :metabase-info/build [_ _] 1)

;;; --------------------------------------------------- Lifecycle ----------------------------------------------------

(defn- print-setup-url
  "Print the setup url during instance initialization."
  []
  (let [hostname  (or (config/config-str :mb-jetty-host) "localhost")
        port      (config/config-int :mb-jetty-port)
        site-url  (or (system/site-url)
                      (str "http://"
                           hostname
                           (when-not (= 80 port) (str ":" port))))
        setup-url (str site-url "/setup/")]
    (log/info (u/format-color 'green
                              (str "Please use the following URL to setup your Metabase installation:"
                                   "\n\n"
                                   setup-url
                                   "\n\n")))))

(defn- create-setup-token-and-log-setup-url!
  "Create and set a new setup token and log it."
  []
  (setup/create-token!)   ; we need this here to create the initial token
  (print-setup-url))

;; Named here because no one module can see both sides of an edge: the web server's requests, for one, run queries on
;; warehouse pools and record traces and metrics.
;; The halt orders only what it stops. While a step in [[shutdown-steps]] stops a component before the halt, that list's
;; order decides for it, so these edges take effect as steps move into the halt.
(def ^:private system-dependencies
  "Component key -> the keys of the components it uses, each of which [[global-system/halt!]] and
  [[global-system/suspend!]] stop after it."
  {;; requests record analytics events, schedule jobs and queue search updates
   :metabase.server.instance/server #{:metabase.analytics.metaplow/workers
                                      :metabase.app-db.connection/application-db
                                      :metabase.analytics.prometheus/system
                                      ::background-work
                                      :metabase.driver.sql-jdbc.connection/pools
                                      :metabase.queue-listener.core/listeners
                                      :metabase.task.impl/scheduler
                                      :metabase.tracing.core/otel-sdk}
   ;; notifications run queries and record traces and metrics, and messages go to the scheduler, which must not name
   ;; this in turn: a suspend lets the running jobs finish before it stops anything
   ::background-work #{:metabase.analytics.metaplow/workers
                       :metabase.analytics.prometheus/system
                       :metabase.app-db.connection/application-db
                       :metabase.driver.sql-jdbc.connection/pools
                       :metabase.search.lease/coordination-pool
                       :metabase.task.impl/scheduler
                       :metabase.tracing.core/otel-sdk}
   :metabase.search.core/engine-refresh #{:metabase.analytics.prometheus/system
                                          :metabase.app-db.connection/application-db}
   :metabase.search.lease/coordination-pool #{:metabase.app-db.connection/application-db}
   :metabase.search.worktree/build-executor #{:metabase.app-db.connection/application-db}
   :metabase.search.worktree/rebuild-executor #{:metabase.app-db.connection/application-db}
   :metabase.change-log.numbering/numbering #{:metabase.app-db.connection/application-db}
   :metabase.premium-features.token-check/refresher #{:metabase.app-db.connection/application-db}
   ;; scrapes collect from the app DB
   :metabase.analytics.prometheus/system #{:metabase.app-db.connection/application-db}
   ;; scheduled jobs run queries, feed the queue listeners, and record traces and metrics
   :metabase.task.impl/scheduler    #{:metabase.analytics.prometheus/system
                                      :metabase.app-db.connection/application-db
                                      :metabase.driver.sql-jdbc.connection/pools
                                      :metabase.queue-listener.core/listeners
                                      :metabase.tracing.core/otel-sdk}
   ;; the field-value listener runs warehouse queries, and the search listener records traces and metrics
   :metabase.queue-listener.core/listeners #{:metabase.analytics.prometheus/system
                                             :metabase.app-db.connection/application-db
                                             :metabase.driver.sql-jdbc.connection/pools
                                             :metabase.tracing.core/otel-sdk}
   ;; each send records metrics
   :metabase.analytics.metaplow/workers    #{:metabase.analytics.prometheus/system}
   ;; locale-change reindexes request worktree index rebuilds
   :metabase.search.appdb.core/locale-reindex-executor #{:metabase.search.worktree/rebuild-executor}})

;; Named here because only this namespace sees every step. Each entry says which other steps' stops a step's work still
;; needs. Requests queue search updates, MQ messages, API key usage and notifications, and schedule jobs.
;; Queue listeners and notification sends record metrics and traces, MQ runs on the scheduler, and scheduled jobs send
;; notifications and run queries.
;; [[shutdown-steps]] must run each step before every step it uses, which a test checks.
;; Public only so the test can read it; nothing else should.
(def shutdown-step-uses
  "Shutdown step label -> the labels of the steps whose stops it uses, each of which must run after it."
  {;; scheduled jobs feed the queue listeners, MQ and notifications, so no job may start once those stop
   "put the scheduler in standby" #{"stop queue listeners" "run shutdown logic" "shut down notifications"}
   "stop the web server"          #{"stop queue listeners"
                                    "run shutdown logic"
                                    "stop the scheduler"
                                    "shut down notifications"
                                    "shut down tracing"
                                    "shut down analytics"
                                    "halt the global system"}
   ;; the field-value listener runs warehouse queries on pools the halt closes
   "stop queue listeners"         #{"shut down tracing" "shut down analytics" "halt the global system"}
   "stop the token refresher"     #{"shut down analytics"}
   "run shutdown logic"           #{"stop the scheduler"}
   "stop the scheduler"           #{"shut down notifications"
                                    "shut down tracing"
                                    "shut down analytics"
                                    "halt the global system"}
   "shut down notifications"      #{"shut down tracing" "shut down analytics" "halt the global system"}
   "release migration locks"      #{"halt the global system"}})

;; how long the halt waits for a start in flight, out of the 30 seconds the process has to shut down
(def ^:private halt-options {:start-timeout-ms 5000})

(defn- halt-global-system!
  "Halt the global system with [[system-dependencies]], or with none if they form a cycle."
  []
  (try
    (global-system/halt! system-dependencies halt-options)
    (catch clojure.lang.ExceptionInfo e
      ;; a test fails on a cycle, but shutdown must not skip the halt if one ships anyway
      (if (= :weavejester.dependency/circular-dependency (:reason (ex-data e)))
        (do (log/error e "Shutdown dependencies form a cycle, so halting with none")
            (global-system/halt! {} halt-options))
        (throw e)))))

;; TODO (Chris 2026-11-13) -- Move these stops into the halt one component at a time, until the halt stops them all.
;; A component can move once it is started through the global system and what it uses is in [[system-dependencies]],
;; since the halt takes its order from those edges and not from this list.
;; Keep the web server stop before the flushes until the flushes are also part of the halt.
;; Requests can still add work for those steps until the server stops.
;; Two limits of the halt matter more as steps move in.
;; It does not wait for a stop already running on another thread.
;; It waits only a few seconds for a start in flight, then leaves that component running.
(defn- shutdown-steps
  "The steps [[destroy!]] runs, in order, as `[label thunk]` pairs."
  []
  [;; a running scheduler starts no new job from here on, so none starts against what the steps below stop
   ["put the scheduler in standby" #(task/standby-scheduler!)]
   ;; before the steps that flush what requests produce, such as queued messages and API key usage, so nothing
   ;; arrives after its flush; the requests in flight get up to MB_JETTY_STOP_TIMEOUT to finish
   ["stop the web server"          #(server/stop-web-server!)]
   ["stop queue listeners"         #(queue-listener/stop-listeners!)]
   ["stop the token refresher"     #(premium-features/stop-refresher!)]
   ["run shutdown logic"           #(startup/run-shutdown-logic!)]
   ["stop the scheduler"           #(task/stop-scheduler!)]
   ["shut down notifications"      #(notification/shutdown!)]
   ;; after notifications, whose sends record traces and metrics while they drain
   ["shut down tracing"            #(tracing/shutdown!)]
   ["shut down analytics"          #(analytics.core/shutdown!)]
   ;; This timeout was chosen based on a 30s default termination grace period in Kubernetes.
   ["release migration locks"      #(mdb/release-migration-locks! 20)]
   ;; whatever else the global system started, such as warehouse connection pools, each before the components it uses;
   ;; after the migration locks are released, since a component this halts could be one that release needs
   ["halt the global system"       #(halt-global-system!)]
   ["stop performance monitoring"  #(perf/stop-monitoring!)]
   ["shut down agents"             shutdown-agents]])

;; Every step runs even when an earlier one throws, so one failed stop skips neither the web server nor the locks.
;; Each failure is logged as it happens, so a later step that outlasts the shutdown time cannot lose it.
;;
;; No test runs these steps or a real halt, since a halt stops what the test JVM shares, like its web server.
;; Check a change to them by sending SIGTERM to a running server that has a warehouse pool open.
;; TODO (Chris 2026-11-13) -- Make that check a CI step that fails unless the log shows a complete shutdown with no
;; failed step.
(defn- destroy!
  "General application shutdown function which should be called once at application shutdown."
  []
  (log/info "Metabase Shutting Down ...")
  ;; the steps need components that a suspend stops
  (let [steps    (when-not (global-system/suspended?)
                   (shutdown-steps))
        failures (u/run-each! (for [[step thunk] steps]
                                [step (fn []
                                        (try
                                          (thunk)
                                          (catch Throwable e
                                            (log/errorf e "Shutdown step failed: %s" step)
                                            (throw e))))]))]
    (if (seq failures)
      (log/warnf "Metabase Shutdown COMPLETE, with %d failed steps" (count failures))
      (log/info "Metabase Shutdown COMPLETE"))))

(def ^:private running-work-timeout-ms (u/minutes->ms 1))

(defn- finish-in-time!
  "Call `thunk`, which finishes `what`. Throws if that takes over `timeout-ms`, or if `thunk` returns false."
  [what timeout-ms thunk]
  (let [result (future (thunk))]
    (when (contains? #{false ::timed-out} (deref result timeout-ms ::timed-out))
      (future-cancel result)
      (throw (ex-info (format "Cannot suspend, because %s did not finish within %d ms" what timeout-ms) {})))))

(defn- finish-background-work!
  "Finish the work that Metabase has accepted and keeps only in memory, all of which needs the app DB.
  Throws if any one kind takes over a minute.
  Leaves out what runs on a `future` or on an executor of its own, such as a search index rebuild or an email about an
  alert: those threads go on after a resume, but fail if they use the app DB before it."
  []
  (let [timeout-ms running-work-timeout-ms]
    ;; each kind can add work of the kinds after it
    (doseq [[what thunk] [["syncing databases"           #(quick-task/await-idle timeout-ms)]
                          ["sending notifications"       #(notification/await-idle timeout-ms)]
                          ["writing batches"             #(batch-processing/flush-all!)]
                          ["recording API key usage"     #(api-keys.usage/flush-pending-writes!)]
                          ["handling queued messages"    #(mq/await-idle! timeout-ms)]
                          ;; stopping the queue listener drops the updates that it has taken and not yet applied
                          ["updating the search index"   #(search.ingestion/await-pending-updates! timeout-ms)]]]
      (finish-in-time! what timeout-ms thunk))))

;; Holds nothing. It exists for its stop, which a suspend runs between those of the components that add background work
;; and those of the components that the work uses. A shutdown has steps of its own for that work.
(def ^:private background-work-component
  (global-system/mutable-component-handle ::background-work (constantly nil)))

(defn- finish-background-work-on-suspend! []
  (global-system/ensure-started! background-work-component
                                 (constantly true)
                                 (fn [_] (finish-background-work!))
                                 {:suspend-only? true}))

(defn suspend!
  "Stop the web server, the app DB pools and everything else the global system runs, until [[resume!]].
  Loaded code, caches and an in-memory app DB stay in the process.
  Scheduled jobs already running, database syncs, notifications, queued messages and search updates each get a minute to
  finish first, and requests get MB_JETTY_STOP_TIMEOUT.
  No endpoint or setting may call this.
  Throws and leaves Metabase running if the system has halted, or if that work does not finish in time.
  Work that a request adds after that gets another minute, once the web server has stopped. If it does not finish, or a
  component fails to stop, this throws once the rest have stopped, and [[resume!]] can start them all again. By then no
  component can start, so work that is the first to need one fails: send no requests during a suspend."
  []
  ;; checked first, since a refused suspend could not take the scheduler out of standby
  (global-system/check-can-suspend!)
  (log/info "Suspending Metabase ...")
  (finish-in-time! "the first build of the search index" running-work-timeout-ms search.task/wait-for-init!)
  ;; stopping the scheduler does not wait for running jobs
  (task/standby-scheduler!)
  (try
    (finish-in-time! "running scheduled jobs" running-work-timeout-ms
                     #(task/await-running-jobs running-work-timeout-ms))
    ;; now, while the work can still start a component that it needs; the suspend does it again for the last requests
    (finish-background-work!)
    (catch Throwable e
      (task/start-scheduler!)
      (throw e)))
  (global-system/suspend! system-dependencies)
  (log/info "Metabase is suspended"))

(def ^:private resume-option->component
  {:web-server :metabase.server.instance/server
   :app-db     :metabase.app-db.connection/application-db
   :prometheus :metabase.analytics.prometheus/system})

(defn resume!
  "Start again what [[suspend!]] stopped, with the settings of this copy of the process. Options:

  - `:web-server` is a map with the `:port` to listen on.
  - `:app-db` is a map of `:mb-db-*` keys, such as `:mb-db-dbname`, that replace the environment variables of those
    names. That app DB must be of the same type, and have the contents the suspended one had.
  - `:prometheus` is a map with the `:port` to serve metrics on.

  What an option leaves out comes from the environment, and not from an earlier resume.
  If a start throws, Metabase is suspended again, and can be resumed with the same options or others."
  [& [options]]
  (when-let [unknown (seq (remove resume-option->component (keys options)))]
    (throw (ex-info (str "Unknown resume options: " (pr-str unknown)) {:unknown unknown})))
  (log/info "Resuming Metabase ...")
  (global-system/resume! (set/rename-keys options resume-option->component))
  ;; the metrics registry is a new one
  (analytics.core/observe-initial-values)
  (log/info "Metabase has resumed"))

(defenterprise ensure-audit-db-installed!
  "OSS implementation of `audit-db/ensure-db-installed!`, which is an enterprise feature, so does nothing in the OSS
  version."
  metabase-enterprise.audit-app.audit []
  (log/info "Not installing EE audit app DB")
  ::noop)

(defn- signal-handler
  "Create a signal handler that logs the received signal and then delegates to the original handler."
  [^String signal-name ^SignalHandler original-handler]
  (reify SignalHandler
    (handle [_ sig]
      (log/warnf "Received system signal: SIG%s" (.getName sig))
      (when original-handler
        (try
          (.handle original-handler sig)
          (catch Exception e
            (log/errorf "Error calling original signal handler for SIG%s: %s" signal-name (ex-message e))))))))

(defn- init-signal-logging!
  "Set up signal handlers to log system signals like SIGTERM, SIGINT, etc."
  []
  (let [signals-to-log ["TERM" "INT" "HUP" "QUIT"]]
    (log/debug "Setting up signal logging...")
    (doseq [signal-name signals-to-log]
      (try
        (let [signal (Signal. signal-name)
              ;; Capture the current handler before replacing it
              original-handler (try
                                 (Signal/handle signal SignalHandler/SIG_DFL)
                                 (catch Exception _ nil))
              ;; Create our logging handler that delegates to the original
              logging-handler (signal-handler signal-name original-handler)]
          (Signal/handle signal logging-handler)
          (log/debugf "Signal handler registered for SIG%s" signal-name))
        (catch IllegalArgumentException e
          (log/debugf "Ignoring invalid signal SIG%s: %s" signal-name (.getMessage e)))
        (catch Exception e
          (log/warnf "Failed to register signal handler for SIG%s: %s" signal-name (ex-message e)))))))

(defn- reconcile-sample-database!
  "Bring the sample database into line with the bundled one, adding it on a new install if there is none.

  Keyed on whether a sample database row is present rather than on whether this is a new install: the
  `CreateSampleContentV2` migration seeds that row before this runs, and an instance with no users reports a
  new install on every boot, so keying on the install leaves a seeded sample database unreconciled forever -
  including across a change of bundled engine. A missing row is only re-added on a new install, so a sample
  database deleted by an admin stays deleted."
  [new-install?]
  (if (sample-data/sample-database-id)
    (sample-data/update-sample-database-if-needed!)
    (when (and new-install? (config/load-sample-content?))
      (sample-data/extract-and-sync-sample-database!))))

(defn- init!*
  "General application initialization function which should be run once at application startup."
  []
  (log/infof "Starting Metabase version %s ..." config/mb-version-string)
  (log/infof "System info:\n %s" (pr-str (u.system-info/system-info)))
  (perf/maybe-enable-monitoring!)
  (init-signal-logging!)
  (init-status/set-progress! 0.1)
  ;; First of all, lets register a shutdown hook that will tidy things up for us on app exit
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable destroy!))
  (init-status/set-progress! 0.2)
  ;; Ensure the classloader is installed as soon as possible.
  (classloader/the-classloader)
  ;; Set up Prometheus
  (log/info "Setting up prometheus metrics")
  (analytics.core/setup!)
  ;; Initialize OpenTelemetry tracing early (before plugins, no DB dependency)
  (tracing/init!)
  ;; load any plugins as needed
  (plugins/load-plugins!)
  (embeddings.startup/ensure-in-process-provider!)
  (init-status/set-progress! 0.3)
  (setting/validate-settings-formatting!)
  ;; startup database.  validates connection & runs any necessary migrations
  (log/info "Setting up and migrating Metabase DB. Please sit tight, this may take a minute...")
  ;; Cal 2024-04-03:
  ;; we have to skip creating sample content if we're running tests, because it causes some tests to timeout
  ;; and the test suite can take 2x longer. this is really unfortunate because it could lead to some false
  ;; negatives, but for now there's not much we can do
  (mdb/setup-db! :create-sample-content? (not config/is-test?))
  (mdb/encrypt-plaintext-columns!)
  ;; fetch the premium token status now, so that everything below sees this instance's features
  (premium-features/refresh-at-startup!)
  (premium-features/start-refresher!)
  ;; Disable read-only mode if its on during startup.
  ;; This can happen if a cloud migration process dies during h2 dump.
  (when (cloud-migration/read-only-mode)
    (cloud-migration/read-only-mode! false))
  (init-status/set-progress! 0.4)
  (analytics.core/observe-initial-values)
  (init-status/set-progress! 0.5)
  (task/init-scheduler!)
  (analytics.core/add-listeners-to-scheduler!)
  ;; run a very quick check to see if we are doing a first time installation
  ;; the test we are using is if there is at least 1 User in the database
  (let [new-install? (not (setup/has-user-setup))]
    (config-from-file/boot-initialize!)
    (init-status/set-progress! 0.6)
    (if new-install?
      (do
        (log/info "Looks like this is a new installation ... preparing setup wizard")
        ;; create setup token
        (create-setup-token-and-log-setup-url!)
        ;; publish install event
        (events/publish-event! :event/install {}))
      ;; The instance is already set up. Clear out any stale setup token.
      (setup/clear-token!))
    (init-status/set-progress! 0.7)
    (reconcile-sample-database! new-install?)
    (init-status/set-progress! 0.8))
  (ensure-audit-db-installed!)
  (notification/seed-notification!)

  (init-status/set-progress! 0.85)
  (embed.settings/check-and-sync-settings-on-startup! env/env)
  (llm.startup/check-and-sync-settings-on-startup!)
  (init-status/set-progress! 0.9)
  (database/check-health!)
  (startup/run-startup-logic!)
  (setting/log-deprecated-env-var-usage!)
  (init-status/set-progress! 0.95)
  (task/start-scheduler!)
  (queue-listener/start-listeners!)
  (finish-background-work-on-suspend!)
  (init-status/set-complete!)
  (log/info "Metabase Initialization COMPLETE"))

(defn init!
  "General application initialization function which should be run once at application startup. Calls [[init!*]] and
  records the duration of startup."
  []
  (let [timer          (u/start-timer)
        jvm-start-time (.getStartTime (ManagementFactory/getRuntimeMXBean))]
    (init!*)
    (let [init-duration-ms   (u/since-ms timer)
          jvm-to-complete-ms (u/since-ms-wall-clock jvm-start-time)]
      (log/infof "Metabase Initialization COMPLETE in %s (JVM uptime: %s)"
                 (u/format-milliseconds init-duration-ms)
                 (u/format-milliseconds jvm-to-complete-ms))
      (system/startup-time-millis! init-duration-ms)
      (analytics/set-gauge! :metabase-startup/init-duration-millis init-duration-ms)
      (analytics/set-gauge! :metabase-startup/jvm-to-complete-millis jvm-to-complete-ms))))

;;; -------------------------------------------------- Normal Start --------------------------------------------------

(defn- start-normally []
  (log/info "Starting Metabase in STANDALONE mode")
  (try
    ;; launch embedded webserver
    (let [server-routes (server/make-routes {:api        #'api-routes/routes
                                             :auth       #'auth-wrapper/routes
                                             :oauth      #'oauth-server.api/oauth-routes
                                             :well-known #'oauth-server.api/well-known-routes})
          handler       (server/make-handler server-routes #'mcp.http-handler/options)]
      (server/start-web-server! handler))
    ;; run our initialization process
    (init!)
    ;; Ok, now block forever while Jetty does its thing
    (when (config/config-bool :mb-jetty-join)
      (.join (server/instance)))
    (catch Throwable e
      (log/error e "Metabase Initialization FAILED")
      (System/exit 1))))

(defn- run-cmd [cmd init-fn args]
  ((requiring-resolve 'metabase.cmd.core/run-cmd) cmd init-fn args))

;;; -------------------------------------------------- Tracing -------------------------------------------------------

(defn- maybe-enable-tracing
  []
  (let [mb-trace-str (config/config-str :mb-ns-trace)]
    (when (not-empty mb-trace-str)
      (log/warn "WARNING: You have enabled namespace tracing, which could log sensitive information like db passwords.")
      (doseq [namespace (map symbol (str/split mb-trace-str #",\s*"))]
        ;; tracing namespaces are supplied by the user at runtime
        #_{:clj-kondo/ignore [:metabase/modules]}
        (try (require namespace)
             (catch Throwable _
               (throw (ex-info "A namespace you specified with MB_NS_TRACE could not be required" {:namespace namespace}))))
        (trace/trace-ns namespace)))))

;;; ------------------------------------------------ App Entry Point -------------------------------------------------

(defn entrypoint
  "Launch Metabase in standalone mode. (Main application entrypoint is [[metabase.core.bootstrap/-main]].)"
  [& [cmd & args]]
  (maybe-enable-tracing)
  (if cmd
    ;; run a command like `java --add-opens java.base/java.nio=ALL-UNNAMED -jar metabase.jar migrate release-locks` or
    ;; `clojure -M:run migrate release-locks`
    (run-cmd cmd init! args)
    ;; with no command line args just start Metabase normally
    (start-normally)))
