(ns metabase.task.impl
  "Background task scheduling via Quartzite. Individual tasks are defined in `metabase.<module>.task.*`.

  ## Regarding Task Initialization:

  The most appropriate way to initialize tasks in any `metabase.<module>.task.*` namespace is to implement
  the [[init!]] multimethod in your `<module>.task.<task>` namespace, then add that namespace to `<module>.init`, and
  add `<module>.init` to `core.init` (as needed). All implementations of this method are called when the application
  goes through normal startup procedures. Inside this function you can do any work needed and add your task to the
  scheduler as usual via `schedule-task!`.

  ## Documentation

  For more detailed information about using Quartz in Metabase, including examples and best practices,
  see the [QUARTZ.md](src/metabase/task/QUARTZ.md) documentation.

  ## Quartz JavaDoc

  Find the JavaDoc for Quartz here: http://www.quartz-scheduler.org/api/2.3.0/index.html"
  (:require
   [clojure.string :as str]
   [clojurewerkz.quartzite.scheduler :as qs]
   [environ.core :as env]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.quartz]
   [metabase.classloader.core :as classloader]
   [metabase.global-system.system :as system]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.task.job-factory :as job-factory]
   [metabase.task.secure-delegate.core :as secure-delegate]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.deserialization-allowlist :as deserialization-allowlist]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io InvalidClassException)
   (java.sql SQLException)
   (java.util List Map)
   (org.quartz CronTrigger JobDetail JobExecutionContext JobExecutionException JobKey JobListener
               JobPersistenceException ObjectAlreadyExistsException Scheduler SchedulerException Trigger TriggerKey
               TriggerListener)))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               SCHEDULER INSTANCE                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

;; There is no scheduler until [[init-scheduler!]] makes one, but the component exists from load time, so reads
;; return nil rather than throwing.
(def ^:private scheduler-component
  (system/mutable-component-handle ::scheduler (constantly nil)))

(defn scheduler-handle
  "The [[metabase.global-system.mutable-component/MutableComponentHandle]] for the Quartz scheduler.
  Bind it to run code against another scheduler; deref it, or use [[scheduler]], for the one this thread sees."
  []
  scheduler-component)

(defn scheduler
  "The Quartz scheduler this thread sees, or nil before [[init-scheduler!]] and after [[stop-scheduler!]]."
  ^Scheduler []
  @scheduler-component)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                            FINDING & LOADING TASKS                                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmulti init!
  "Initialize (i.e., schedule) Job(s) with a given name. All implementations of this method are called once and only
  once when the Quartz task scheduler is initialized. Task namespaces (`metabase.<module>.task.*`) should add new
  implementations of this method to schedule the jobs they define (i.e., with a call to `schedule-task!`.)

  The dispatch value for this function can be any unique keyword, but by convention is a namespaced keyword version of
  the name of the Job being initialized; for sake of consistency with the Job name itself, the keyword should be left
  CamelCased.

    (defmethod task/init! ::SendPulses [_]
      (task/schedule-task! my-job my-trigger))"
  {:arglists '([job-name-string])}
  keyword)

(defn- init-tasks!
  "Call all implementations of `init!`"
  []
  (doseq [[k f] (methods init!)]
    (try
      ;; don't bother logging namespace for now, maybe in the future if there's tasks of the same name in multiple
      ;; namespaces we can log it
      (log/info "Initializing task" (u/format-color 'green (name k)) (u/emoji "📆"))
      (f k)
      (catch Throwable e
        (log/errorf e "Error initializing task %s" k)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          STARTING/STOPPING SCHEDULER                                           |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- set-jdbc-backend-properties! []
  (metabase.app-db.quartz/set-jdbc-backend-properties! (mdb/db-type)))

(defn- fails-on-every-node?
  "Whether reading job data failed with `e` the same way on every node running this version.
  An allow-list refusal anywhere in the cause chain does, and so does any failure that comes from the bytes alone, such
  as corrupt data, data that is not a map, or nesting that exhausts the stack.
  A missing class, a class that cannot link, another `InvalidClassException`, or a failure reading from the database
  does not."
  [^Throwable e]
  (let [chain (u/full-exception-chain e)]
    (or (boolean (some deserialization-allowlist/refusal? chain))
        (not-any? #(or (instance? ClassNotFoundException %)
                       (instance? LinkageError %)
                       ;; a `serialVersionUID` mismatch, or a rejection by this node's JVM-wide filter: another node
                       ;; may have the class version that wrote the bytes, or another filter
                       (instance? InvalidClassException %)
                       ;; the delegates read the whole BLOB before deserializing, so a database failure is a
                       ;; `SQLException`, and says nothing about the bytes
                       (instance? SQLException %))
                  chain))))

(defn- failed-read
  "The result of [[read-trigger-job-data]] for the failure `e`."
  [^Throwable e]
  {:verdict (if (fails-on-every-node? e) :unreadable :maybe-readable)
   :error   e})

(defn- read-trigger-job-data
  "Read the job data bytes `bs` the way Quartz reads a trigger's: through the BLOB allow-list, into a map.
  Returns `{:verdict :readable}`, or `{:verdict v, :error e}` where `v` is `:unreadable` when every node running this
  version fails the same way, as [[fails-on-every-node?]] decides, and `:maybe-readable` otherwise."
  [^bytes bs]
  (try
    (let [data (deserialization-allowlist/read-object-bytes bs secure-delegate/blob-allowed-prefixes)]
      ;; Quartz casts what it reads to a `Map`.
      (if (or (nil? data) (instance? Map data))
        {:verdict :readable}
        (failed-read (ClassCastException. (str (.getName (class data)) " cannot be cast to java.util.Map")))))
    (catch Exception e
      (failed-read e))
    ;; Errors from reading job data that the read can recover from; others, such as running out of memory, propagate.
    (catch StackOverflowError e
      (failed-read e))
    (catch LinkageError e
      (failed-read e))))

(defn- delete-job-at-startup!
  "Delete the job `job-key`, or log why it could not be deleted and leave it."
  [^Scheduler scheduler job-key]
  ;; Quartz deletes a job without reading its own job data, but it reads each of its triggers', so an unreadable trigger
  ;; makes the delete fail. [[check-triggers-at-startup!]] handles that trigger next.
  (let [leave! #(log/warnf % "Could not delete Quartz job %s at startup; leaving it" job-key)]
    (try
      (qs/delete-job scheduler job-key)
      (catch Exception e
        (leave! e))
      ;; Quartz lets an Error from reading a trigger through, such as exhausted stack or a class that cannot link.
      (catch StackOverflowError e
        (leave! e))
      (catch LinkageError e
        (leave! e)))))

(defn- leave-or-delete-job!
  "Delete the job `job-key`, which failed to load with `e`, when its class or a class its job data names is missing, or
  when no node can read its job data, as [[fails-on-every-node?]] decides.
  Otherwise log why it failed and leave it."
  [^Scheduler scheduler job-key ^Throwable e]
  ;; Quartz wraps a failed read in a `JobPersistenceException`, and lets an Error through
  (let [cause (if (instance? JobPersistenceException e) (ex-cause e) e)]
    (cond
      (instance? ClassNotFoundException cause)
      (do
        (log/warnf "Deleting Quartz job %s due to class not found (%s)" job-key (ex-message cause))
        (delete-job-at-startup! scheduler job-key))

      (and cause (fails-on-every-node? cause))
      (do
        (log/errorf e "Deleting Quartz job %s: no node can read its job data" job-key)
        (delete-job-at-startup! scheduler job-key))

      :else
      (log/warnf e "Could not load Quartz job %s at startup; leaving it" job-key))))

(defn- delete-unreadable-jobs!
  "Delete any jobs in the default group that this node cannot load because its class, or a class its job data names,
  is missing, or because no node can read its job data, as [[fails-on-every-node?]] decides.
  Log and leave a job whose job data another node may read, such as one naming a class this node cannot link, and one
  whose read may have failed in the database.
  [[init-tasks!]] schedules a deleted Metabase task again, with new job data."
  []
  (when-let [scheduler (scheduler)]
    (doseq [job-key (.getJobKeys scheduler nil)]
      (try
        (qs/get-job scheduler job-key)
        (catch JobPersistenceException e
          (leave-or-delete-job! scheduler job-key e))
        (catch StackOverflowError e
          (leave-or-delete-job! scheduler job-key e))
        (catch LinkageError e
          (leave-or-delete-job! scheduler job-key e))))))

(defn- task-will-not-run-note
  "The end of a log line about the unreadable trigger `trigger-key` of the job `job-name`.
  For a Metabase task's trigger, in the default group, it names the task that will not run."
  [^TriggerKey trigger-key job-name]
  (if (= Scheduler/DEFAULT_GROUP (.getGroup trigger-key))
    (format "; task %s will not run until its trigger's job data can be read" job-name)
    ""))

(defn- set-trigger-to-error!
  "Set a waiting or blocked trigger to `ERROR` if its current job data is still unreadable."
  [^Scheduler scheduler ^TriggerKey trigger-key]
  (if-let [{:keys [job-name error]}
           (mdb/set-quartz-trigger-error-state! (.getSchedulerName scheduler) (.getName trigger-key) (.getGroup trigger-key)
                                                (fn [job-data]
                                                  (let [{:keys [verdict error]} (read-trigger-job-data job-data)]
                                                    (when (= :unreadable verdict)
                                                      error))))]
    (log/errorf error "Set Quartz trigger %s to ERROR: its job data cannot be read%s"
                trigger-key (task-will-not-run-note trigger-key job-name))
    (log/warnf "Quartz trigger %s changed after the startup scan; left it in its current state" trigger-key)))

(defn- check-trigger!
  "Act on one trigger the startup pass found, in `state`, whose job data read as `verdict`."
  [^Scheduler scheduler {:keys [trigger-key job-name state verdict error]}]
  (let [^TriggerKey trigger-key trigger-key]
    (try
      (case [state verdict]
        (["WAITING" :unreadable] ["BLOCKED" :unreadable])
        (set-trigger-to-error! scheduler trigger-key)

        ["ERROR" :unreadable]
        (log/errorf error "Leaving Quartz trigger %s in ERROR: its job data still cannot be read%s"
                    trigger-key (task-will-not-run-note trigger-key job-name))

        ["ERROR" :readable]
        (.resetTriggerFromErrorState scheduler trigger-key)

        ;; This node cannot tell, so the trigger goes back to waiting, where a node that reads it can run it.
        ["ERROR" :maybe-readable]
        (do
          (log/warnf error "Resetting Quartz trigger %s from ERROR, though this node cannot read its job data"
                     trigger-key)
          (.resetTriggerFromErrorState scheduler trigger-key))

        (log/warnf error "Could not read Quartz trigger %s at startup; leaving it as it is" trigger-key))
      (catch Exception e
        (log/warnf e "Could not update Quartz trigger %s at startup; leaving it as it is" trigger-key)))))

(defn- check-triggers-at-startup!
  "Read the job data of every `ERROR`, `WAITING` and `BLOCKED` trigger, in every group, as Quartz would.
  Set a waiting or blocked trigger whose job data no node can read to `ERROR`, which trigger acquisition skips.
  Reset an `ERROR` trigger to `WAITING`, unless no node can read its job data.
  Log any other failure to read a trigger, and leave that trigger as it is."
  [^Scheduler scheduler]
  ;; A trigger whose job data cannot be read fails Quartz's trigger acquisition, or its misfire scan, on every pass,
  ;; which stops every trigger on this node from firing.
  ;;
  ;; Quartz also sets a trigger to ERROR when a node cannot build its job, say an older node in a rolling update that
  ;; lacks a new job class. Nothing else resets such a trigger, so this does, unless its job data is the reason.
  ;;
  ;; The few rows that need action are acted on after the scan, so no write runs while a page is being read.
  (let [to-check (into []
                       (keep (fn [{trigger-name  :trigger_name
                                   trigger-group :trigger_group
                                   state         :trigger_state
                                   job-name      :job_name
                                   job-data      :job_data}]
                               (let [{:keys [verdict error]} (read-trigger-job-data job-data)]
                                 (when (or (= "ERROR" state) (not= :readable verdict))
                                   {:trigger-key (TriggerKey. trigger-name trigger-group)
                                    :job-name    job-name
                                    :state       state
                                    :verdict     verdict
                                    :error       error}))))
                       (mdb/reducible-quartz-trigger-job-data (.getSchedulerName scheduler)))]
    (run! #(check-trigger! scheduler %) to-check)))

(defn- shut-down-scheduler!
  "Shut `scheduler` down without waiting for the jobs still running, which are logged."
  [^Scheduler scheduler]
  (try
    (when-let [running (seq (.getCurrentlyExecutingJobs scheduler))]
      (log/warnf "Stopping the scheduler while %d jobs are still running: %s"
                 (count running)
                 (str/join ", " (map #(str (.getKey (.getJobDetail ^JobExecutionContext %))) running))))
    (finally
      (qs/shutdown scheduler))))

(defn- new-scheduler
  "A Quartz scheduler in standby, with our job factory attached. Shuts it down and throws if it cannot be readied."
  ^Scheduler []
  (set-jdbc-backend-properties!)
  (let [quartz (qs/initialize)]
    ;; Readied before [[system/start!]] publishes it, so nothing that finds it, such as [[start-scheduler!]], can run it
    ;; without our job factory. Until then nothing can reach it, [[stop-scheduler!]] included, so a failure here shuts
    ;; it down.
    (try
      (qs/standby quartz)
      (job-factory/add-to-scheduler quartz)
      quartz
      (catch Throwable e
        (try
          (qs/shutdown quartz)
          (catch Throwable shutdown-error
            (when-not (identical? e shutdown-error)
              (.addSuppressed e shutdown-error))))
        (throw e)))))

(defn- copy-listeners!
  "Add the job and trigger listeners of the scheduler `from` to `to`, replacing any of the same name."
  [^Scheduler from ^Scheduler to]
  (let [from (.getListenerManager from)
        to   (.getListenerManager to)]
    (doseq [^JobListener listener (.getJobListeners from)]
      (.addJobListener to listener ^List (vec (.getJobListenerMatchers from (.getName listener)))))
    (doseq [^TriggerListener listener (.getTriggerListeners from)]
      (.addTriggerListener to listener ^List (vec (.getTriggerListenerMatchers from (.getName listener)))))))

(defn- resume-scheduler
  "A new scheduler in place of `stopped`, with its listeners, and running if `stopped` had been started.
  Defines no task and repairs no job, since the app DB has what the stopped scheduler left in it."
  ^Scheduler [^Scheduler stopped _settings]
  (let [resumed (new-scheduler)]
    (try
      (copy-listeners! stopped resumed)
      (when (.getRunningSince (.getMetaData stopped))
        (qs/start resumed))
      resumed
      (catch Throwable e
        (qs/shutdown resumed)
        (throw e)))))

(defonce ^:private ^{:doc "Held for the whole of [[init-scheduler!]]."} init-lock (Object.))

(defn init-scheduler!
  "Initialize our Quartzite scheduler which allows jobs to be submitted and triggers to scheduled. Puts scheduler in
  standby mode. Call [[start-scheduler!]] to begin running scheduled tasks.
  The scheduler is a global-system component, so halting the system stops it too.
  Throws if there is no scheduler and the global system has halted, until [[system/reopen!]]."
  []
  (classloader/the-classloader)
  ;; one start at a time, which [[system/start!]] ensures: Quartz hands every caller the same default scheduler, so two
  ;; racing inits would attach our job factory and trigger listener to it twice
  ;; The lock also covers the steps after the start: the start publishes the scheduler, and a caller that found it
  ;; before they finish could start Quartz with jobs not yet cleaned up and tasks not yet defined.
  (locking init-lock
    (let [[started-scheduler started?] (system/start! scheduler-component
                                                       new-scheduler
                                                       #(shut-down-scheduler! %)
                                                       {:resume resume-scheduler})]
      (when started?
        (log/info "Task scheduler initialized into standby mode.")
        ;; TODO (Chris 2026-11-13) -- If a step below throws, the scheduler stays published and a later call skips
        ;; them all, so unreadable jobs and triggers are left as they are.
        ;; At startup the throw ends the process, so only a caller that survives it, such as a test, makes that call.
        (delete-unreadable-jobs!)
        (check-triggers-at-startup! started-scheduler)
        (init-tasks!)))))

(defn scheduler-disabled?
  "Whether the task scheduler is explicitly disabled via the `MB_DISABLE_SCHEDULER` env var. When true the
  scheduler is still initialized (in standby mode, so the Quartz job store stays writable) but is never
  started, so no triggers ever fire on this node."
  []
  (boolean (some-> (env/env :mb-disable-scheduler) Boolean/parseBoolean)))

(defn start-scheduler!
  "Start the task scheduler. Tasks do not run before calling this function."
  []
  (if (scheduler-disabled?)
    (log/warn  "Metabase task scheduler disabled. Scheduled tasks will not be ran.")
    (do (init-scheduler!)
        (qs/start (scheduler))
        (log/info "Task scheduler started"))))

(defn standby-scheduler!
  "Stop the scheduler firing triggers, and leave the jobs already running to finish.
  Does nothing when there is no scheduler."
  []
  (some-> (scheduler) .standby))

(defn await-running-jobs!
  "Wait up to `timeout-ms` for the jobs already running on this node to finish, and return whether they did."
  [timeout-ms]
  (boolean (u/poll {:thunk       #(if-let [scheduler (scheduler)]
                                    (empty? (.getCurrentlyExecutingJobs scheduler))
                                    true)
                    :done?       true?
                    :timeout-ms  timeout-ms
                    :interval-ms 50})))

(defn stop-scheduler!
  "Stop our Quartzite scheduler without waiting for the jobs still running, which are logged.
  Stops the scheduler every thread shares, even when called inside a binding of the scheduler, which it leaves alone.
  Halting the global system stops it too."
  []
  (system/stop! scheduler-component)
  nil)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           SCHEDULING/DELETING TASKS                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- schedule-trigger!
  "Schedule `trigger` for `job`, scheduling `job` with it when Quartz deleted the job since it was registered."
  [^Scheduler scheduler ^JobDetail job ^Trigger trigger]
  (try
    (.scheduleJob scheduler trigger)
    (catch JobPersistenceException _
      (.scheduleJob scheduler job trigger))))

(mu/defn- reschedule-task!
  "Assuming that [[job]] is already registered, ensure that [[new-trigger]] is scheduled to trigger it."
  [^Scheduler scheduler   :- (ms/InstanceOfClass Scheduler)
   job         :- (ms/InstanceOfClass JobDetail)
   new-trigger :- (ms/InstanceOfClass Trigger)]
  (try
    (let [job-key          (.getKey ^JobDetail job)
          new-trigger-key  (.getKey ^Trigger new-trigger)
          triggers         (try (qs/get-triggers-of-job scheduler job-key) (catch Exception _))
          matching-trigger (first (filter (comp #{new-trigger-key} #(.getKey ^Trigger %)) triggers))
          replaced-trigger (or matching-trigger (first triggers))]
      (log/debugf "Rescheduling job %s" (.getName job-key))
      (if-not replaced-trigger
        (schedule-trigger! scheduler job new-trigger)
        (let [replaced-key (.getKey ^Trigger replaced-trigger)]
          (when-not matching-trigger
            (log/warnf "Replacing trigger %s with trigger %s%s"
                       (.getName replaced-key)
                       (.getName new-trigger-key)
                       (when (> (count triggers) 1)
                         ;; We probably want more intuitive rescheduling semantics for multi-trigger jobs...
                         ;; Ideally we would pass *all* the new triggers at once, so we can match them up atomically.
                         ;; The current behavior is especially confounding if replacing N triggers with M ones.
                         (str " (chosen randomly from " (count triggers) " existing ones)"))))
          (when-not (.rescheduleJob scheduler replaced-key new-trigger)
            (schedule-trigger! scheduler job new-trigger)))))
    (catch Throwable e
      (log/errorf "Error rescheduling job: %s" (ex-message e)))))

(mu/defn reschedule-trigger!
  "Reschedule a trigger with the same key as the given trigger.

  Used to update trigger properties like priority."
  [trigger :- (ms/InstanceOfClass Trigger)]
  (when-let [scheduler (scheduler)]
    (.rescheduleJob scheduler (.getKey ^Trigger trigger) trigger)))

(mu/defn schedule-task!
  "Add a given job and trigger to our scheduler."
  ([job     :- (ms/InstanceOfClass JobDetail)
    trigger :- (ms/InstanceOfClass Trigger)]
   (schedule-task! (scheduler) job trigger))
  ([scheduler :- [:maybe (ms/InstanceOfClass Scheduler)]
    job       :- (ms/InstanceOfClass JobDetail)
    trigger   :- (ms/InstanceOfClass Trigger)]
   (when scheduler
     (try
       (qs/schedule scheduler job trigger)
       (catch ObjectAlreadyExistsException _
         (log/debug "Job already exists:" (-> ^JobDetail job .getKey .getName))
         (reschedule-task! scheduler job trigger))))))

(mu/defn trigger-now!
  "Immediately trigger execution of task"
  [job-key :- (ms/InstanceOfClass JobKey)]
  (try
    (when-let [scheduler (scheduler)]
      (.triggerJob scheduler job-key))
    (catch Throwable e
      (log/errorf "Failed to trigger immediate execution of task %s: %s" job-key (ex-message e)))))

(def metrics-job-name-key
  "The key of a job data entry that names the job in metrics in place of its job key, for jobs with a key per target."
  "metrics-job-name")

(mu/defn schedule-once! :- [:maybe :boolean]
  "Store the one-shot `trigger` of `job` in place of a stored trigger with its key, whether that one waits or its run is
  in progress, and return true, or nil when this node has no running scheduler or Quartz refuses the trigger."
  [job     :- (ms/InstanceOfClass JobDetail)
   trigger :- (ms/InstanceOfClass Trigger)]
  (when-let [scheduler (scheduler)]
    (when-not (.isInStandbyMode scheduler)
      (try
        (.scheduleJob scheduler ^JobDetail job ^java.util.Set (hash-set trigger) true)
        true
        (catch SchedulerException e
          (log/warnf "Could not schedule trigger %s: %s" (.getName (.getKey ^Trigger trigger)) (ex-message e)))))))

(defn- running-scheduler
  "The scheduler, or nil when there is none or it has been shut down, which leaves nothing to remove from it."
  ^Scheduler []
  (when-let [^Scheduler s (scheduler)]
    (when-not (.isShutdown s)
      s)))

(mu/defn delete-task!
  "Delete a task from the scheduler"
  [job-key :- (ms/InstanceOfClass JobKey) trigger-key :- (ms/InstanceOfClass TriggerKey)]
  (when-let [scheduler (running-scheduler)]
    (qs/delete-trigger scheduler trigger-key)
    (qs/delete-job scheduler job-key)))

(mu/defn add-job!
  "Add a job separately from a trigger, replace if the job is already there"
  [job :- (ms/InstanceOfClass JobDetail)]
  (when-let [scheduler (scheduler)]
    (qs/add-job scheduler job true)))

(mu/defn add-trigger!
  "Add a trigger. Assumes the trigger is already associated to a job (i.e. `trigger/for-job`)"
  [trigger :- (ms/InstanceOfClass Trigger)]
  (when-let [scheduler (scheduler)]
    (qs/add-trigger scheduler trigger)))

(mu/defn delete-trigger!
  "Remove `trigger-key` from the scheduler"
  [trigger-key :- (ms/InstanceOfClass TriggerKey)]
  (when-let [scheduler (running-scheduler)]
    (qs/delete-trigger scheduler trigger-key)))

(mu/defn delete-all-triggers-of-job!
  "Delete all triggers for a given job key."
  [job-key :- (ms/InstanceOfClass JobKey)]
  (when-let [scheduler (scheduler)]
    (qs/delete-triggers scheduler (map #(.getKey ^Trigger %) (qs/get-triggers-of-job scheduler job-key)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 Scheduler Info                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- job-detail->info [^JobDetail job-detail]
  {:key                              (-> (.getKey job-detail) .getName)
   :class                            (-> (.getJobClass job-detail) .getCanonicalName)
   :description                      (.getDescription job-detail)
   :concurrent-execution-disallowed? (.isConcurrentExectionDisallowed job-detail)
   :durable?                         (.isDurable job-detail)
   :requests-recovery?               (.requestsRecovery job-detail)})

(defmulti ^:private trigger->info
  {:arglists '([trigger])}
  class)

(defmethod trigger->info Trigger
  [^Trigger trigger]
  {:description        (.getDescription trigger)
   :end-time           (.getEndTime trigger)
   :final-fire-time    (.getFinalFireTime trigger)
   :key                (-> (.getKey trigger) .getName)
   :state              (some->> (.getKey trigger) (.getTriggerState (scheduler)) str)
   :next-fire-time     (.getNextFireTime trigger)
   :previous-fire-time (.getPreviousFireTime trigger)
   :priority           (.getPriority trigger)
   :start-time         (.getStartTime trigger)
   :may-fire-again?    (.mayFireAgain trigger)
   :data               (into {} (.getJobDataMap trigger))})

(defmethod trigger->info CronTrigger
  [^CronTrigger trigger]
  (assoc
   ((get-method trigger->info Trigger) trigger)
   :schedule
   (.getCronExpression trigger)
   :timezone
   (.getID (.getTimeZone trigger))
   :misfire-instruction
   ;; not 100% sure why `case` doesn't work here...
   (condp = (.getMisfireInstruction trigger)
     CronTrigger/MISFIRE_INSTRUCTION_IGNORE_MISFIRE_POLICY "IGNORE_MISFIRE_POLICY"
     CronTrigger/MISFIRE_INSTRUCTION_SMART_POLICY          "SMART_POLICY"
     CronTrigger/MISFIRE_INSTRUCTION_FIRE_ONCE_NOW         "FIRE_ONCE_NOW"
     CronTrigger/MISFIRE_INSTRUCTION_DO_NOTHING            "DO_NOTHING"
     (format "UNKNOWN: %d" (.getMisfireInstruction trigger)))))

(defn- ->job-key ^JobKey [x]
  (cond
    (instance? JobKey x) x
    (string? x)          (JobKey. ^String x)))

(defn job-exists?
  "Check whether there is a Job with the given key."
  [job-key]
  (boolean
   (let [s (scheduler)]
     (when (and s (not (.isShutdown s)))
       (qs/get-job s (->job-key job-key))))))

(defn job-info
  "Get info about a specific Job (`job-key` can be either a String or `JobKey`).

    (task/job-info \"metabase.task.sync-and-analyze.job\")"
  [job-key]
  (when-let [scheduler (scheduler)]
    (let [job-key (->job-key job-key)]
      (try
        (assoc (job-detail->info (qs/get-job scheduler job-key))
               :triggers (for [trigger (sort-by #(-> ^Trigger % .getKey .getName)
                                                (qs/get-triggers-of-job scheduler job-key))]
                           (trigger->info trigger)))
        (catch ClassNotFoundException _
          (log/infof "Class not found for Quartz Job %s. This probably means that this job was removed or renamed." (.getName job-key)))
        (catch Throwable e
          (log/warnf "Error fetching details for Quartz Job %s: %s" (.getName job-key) (ex-message e)))))))

(defn- jobs-info []
  (->> (some-> (scheduler) (.getJobKeys nil))
       (sort-by #(.getName ^JobKey %))
       (map job-info)
       (filter some?)))

(defn existing-triggers
  "Get the existing triggers for a job by key name, if it exists."
  [job-key trigger-key]
  (filter #(= (:key %) (.getName ^TriggerKey trigger-key)) (:triggers (job-info job-key))))

(defn scheduler-info
  "Return raw data about all the scheduler and scheduled tasks (i.e. Jobs and Triggers). Primarily for debugging
  purposes."
  []
  {:scheduler (some-> (scheduler) .getMetaData .getSummary str/split-lines)
   :jobs      (jobs-info)})

(defmacro rerun-on-error
  "Retry the current Job if an exception is thrown by the enclosed code."
  {:style/indent 1}
  [^JobExecutionContext ctx & body]
  `(let [msg# (str (.getName (.getKey (.getJobDetail ~ctx))) " failed, but we will try it again.")]
     (try
       ~@body
       (catch Exception e#
         (log/error msg# (ex-message e#))
         (throw (JobExecutionException. msg# e# true))))))

(def ^:private job-option-annotations
  "The Quartz annotation that each boolean job option puts on the job class, and the value that asks for it."
  {:concurrent?   {:annotation 'org.quartz.DisallowConcurrentExecution, :when false}
   :persist-data? {:annotation 'org.quartz.PersistJobDataAfterExecution, :when true}})

(def ^:private job-option-keys
  (into #{:saved-class :worktree-scope} (keys job-option-annotations)))

(defn- job-definition-error [macro-name type-name message data]
  (ex-info (format "Invalid (task/%s %s ...): %s" macro-name type-name message)
           (assoc data :type-name type-name)))

(defn- check-job-options!
  "Throws unless `options` is a valid options map for the job type `type-name`."
  [macro-name type-name options]
  (let [error        (partial job-definition-error macro-name type-name)
        unknown-keys (when (map? options)
                       (sort (remove job-option-keys (keys options))))
        saved-class  (:saved-class options)
        default-name (str (munge (ns-name *ns*)) "." type-name)]
    (cond
      (not (map? options))
      (throw (error (format (str "its options map is missing. It goes after the optional docstring, and needs"
                                 " the class name that Quartz stores for the job and its worktree scope. For a new"
                                 " job, add:\n\n"
                                 "  {:saved-class %s, :worktree-scope :main}\n")
                            (pr-str default-name))
                    {}))

      (seq unknown-keys)
      (throw (error (format "unknown options %s. The options are %s."
                            (pr-str (vec unknown-keys)) (pr-str (vec (sort job-option-keys))))
                    {:unknown-keys unknown-keys}))

      (not (contains? options :saved-class))
      (throw (error (format (str "it needs the class name that Quartz stores for the job. For a new job, add"
                                 " this to its options map:\n\n"
                                 "  :saved-class %s\n\n"
                                 "For a job that moved or was renamed, put back the `:saved-class` it had.")
                            (pr-str default-name))
                    {}))

      (not (string? saved-class))
      (throw (error "its `:saved-class` must be a string literal." {:saved-class saved-class}))

      (and (= "defjob" macro-name) (not (contains? #{:main :each} (:worktree-scope options))))
      (throw (error (str "it needs a `:worktree-scope`, `:main` to run in the default remote sync worktree, the main"
                         " app, or `:each` to run once in each worktree, for a sweep of rows every worktree keeps for"
                         " itself.")
                    {:worktree-scope (:worktree-scope options)}))

      (and (= "defjob-type" macro-name) (contains? options :worktree-scope))
      (throw (error "it takes no `:worktree-scope`: its methods run in the default remote sync worktree."
                    {:worktree-scope (:worktree-scope options)}))

      (not (re-matches #"[A-Za-z_$][A-Za-z0-9_$]*(\.[A-Za-z_$][A-Za-z0-9_$]*)+" saved-class))
      (throw (error (format (str "its `:saved-class` %s is not a fully qualified Java class name, such as %s."
                                 " A namespace's `-` is a `_` in a class name.")
                            (pr-str saved-class) (pr-str default-name))
                    {:saved-class saved-class}))

      :else
      (doseq [k     (keys job-option-annotations)
              :let  [v (get options k)]
              :when (and (contains? options k) (not (boolean? v)))]
        (throw (error (format "its `%s` must be `true` or `false`." k) {k v}))))))

(defn- parse-job-definition
  "Splits the arguments of [[defjob]] or [[defjob-type]] after the type name into the `:docstring`, the valid
  `:options` and the `:more` that follows them."
  [macro-name type-name args]
  (let [[docstring args] (if (string? (first args))
                           [(first args) (rest args)]
                           [nil args])
        [options & more] args]
    (when-not (simple-symbol? type-name)
      (throw (job-definition-error macro-name type-name
                                   "its type name must be a symbol with no namespace."
                                   {})))
    ;; This refuses only the metadata that would be lost, where an annotation is a symbol key.
    ;; Other metadata is fine: some readers, such as Eastwood's, put the line and column on every symbol.
    (when (some #(or (symbol? %) (#{:doc :private} %)) (keys (meta type-name)))
      (throw (job-definition-error macro-name type-name
                                   (str "its type name has metadata. Put the description in the docstring,"
                                        " and ask for Quartz annotations with the `:concurrent?` and"
                                        " `:persist-data?` options.")
                                   {:metadata (meta type-name)})))
    (check-job-options! macro-name type-name options)
    {:docstring docstring, :options options, :more more}))

(defn- job-class-symbol
  "The class name in `options` as a symbol, with the annotations that the options ask for as its metadata."
  [options]
  (with-meta (symbol (:saved-class options))
             (into {}
                   (for [[k {:keys [annotation], wanted :when}] job-option-annotations
                         :when (and (contains? options k) (= wanted (get options k)))]
                     [annotation true]))))

(defn- job-type-form
  "The form that defines the job class for [[defjob]] and [[defjob-type]]."
  [type-name {:keys [docstring options]} specs]
  (let [class-symbol (job-class-symbol options)]
    ;; `deftype` names its class after the current namespace and then expands to `deftype*`, so this skips it.
    ;; The forms of a top-level `do` are compiled one at a time, so the code that follows can use `type-name`.
    `(do
       (deftype* ~(symbol (name (ns-name *ns*)) (name type-name)) ~class-symbol []
         :implements [~@(filter symbol? specs) clojure.lang.IType]
         ~@(filter seq? specs))
       (.importClass ^clojure.lang.Namespace *ns*
                     '~type-name
                     (clojure.lang.RT/classForNameNonLoading ~(:saved-class options)))
       ;; the factory function that `deftype` and `defrecord` define
       (defn ~(symbol (str "->" type-name))
         ~(or docstring (str "Returns a new `" type-name "` job."))
         []
         (new ~(with-meta class-symbol nil))))))

(defmacro defjob-type
  "Defines a Quartz job class from interfaces and method implementations, as `deftype` with no fields does.
  Prefer [[defjob]], and use this for a job that implements more than `org.quartz.Job`.
  Nothing is wrapped around the methods: add a log context or a tracing span yourself.

    (task/defjob-type MyJob
      \"What the job does.\"
      {:saved-class \"metabase.my_module.task.my_job.MyJob\"}
      org.quartz.Job
      (execute [_ ctx] ...)
      org.quartz.InterruptableJob
      (interrupt [_] ...))

  The docstring is optional, and the options are those of [[defjob]], with `:saved-class` required."
  {:arglists '([type-name docstring? options & specs])}
  [type-name & args]
  (let [{:keys [more], :as definition} (parse-job-definition "defjob-type" type-name args)]
    (job-type-form type-name definition more)))

(defn run-in-each-worktree
  "Calls `thunk` once in each remote sync worktree, the default one first, in every worktree even when it throws in
  one, rethrowing the first `Throwable` after."
  [thunk]
  (when-let [e (->> (mapv :id (remote-sync/worktrees))
                    (mapv (fn [worktree-id]
                            (try
                              (mdb/with-worktree-scope worktree-id
                                (thunk))
                              nil
                              (catch Throwable e
                                e))))
                    (some identity))]
    (throw e)))

(defn- job-body-form
  "The `body` of a [[defjob]], inside its log context, its tracing span and the default remote sync worktree, or each
  worktree in turn with `worktree-scope` `:each`."
  [type-name worktree-scope body]
  `(log/with-context {:quartz-job-type (quote ~type-name)}
     (tracing/with-span :tasks (str "task." (quote ~type-name)) {:task/name (str (quote ~type-name))}
       ~(if (= :each worktree-scope)
          `(run-in-each-worktree (fn [] ~@body))
          `(mdb/with-default-worktree-scope
             ~@body)))))

(defmacro defjob
  "Defines a Quartz job class that runs `body` with a log context and an OpenTelemetry tracing span around it.
  Imports the class as `type-name`, and defines the `->type-name` function that returns a new job.

    (task/defjob MyJob
      \"What the job does.\"
      {:saved-class    \"metabase.my_module.task.my_job.MyJob\"
       :concurrent?    false
       :worktree-scope :main}
      [job-context]
      ...)

  The docstring is optional. `args` is a vector of one binding, for the `JobExecutionContext`. Options:

  - `:saved-class` (required, a string literal): the exact name of the job's class.
    Quartz stores this name in the app DB, and finds the job's class by it.
    Keep it the same when the namespace or `type-name` changes, or stored jobs lose their class.
    A new job takes the name its namespace would give it, which the error for a missing `:saved-class` prints.
    A stored job whose class name no longer exists is deleted at startup, with its triggers.
  - `:concurrent?` (default `true`): `false` stops Quartz running two executions of the job at once, as
    `org.quartz.DisallowConcurrentExecution` does.
  - `:persist-data?` (default `false`): `true` saves the job's data map again after each execution, as
    `org.quartz.PersistJobDataAfterExecution` does.
  - `:worktree-scope` (required): `:main` runs the job in the default remote sync worktree, the main app; `:each` runs
    it once in each worktree, the default one first, for a sweep of rows that every worktree keeps for itself.

  For a job that implements more than `org.quartz.Job`, see [[defjob-type]]."
  {:arglists '([type-name docstring? options args & body])}
  [type-name & args]
  (let [{[job-args & body] :more, :keys [options], :as definition} (parse-job-definition "defjob" type-name args)]
    (when-not (and (vector? job-args) (= 1 (count job-args)))
      (throw (job-definition-error "defjob" type-name
                                   "its argument vector takes one binding, for the `JobExecutionContext`."
                                   {:args job-args})))
    (job-type-form type-name
                   definition
                   `[org.quartz.Job
                     (~'execute [~'_this ~@job-args]
                                ~(job-body-form type-name (:worktree-scope options) body))])))

(defn add-job-listener!
  "Add a [Quartz Joblistener](https://www.quartz-scheduler.org/documentation/quartz-2.3.0/tutorials/tutorial-lesson-07.html). That will
  be called turing Job activation."
  [^JobListener job-listener]
  (when-let [scheduler (scheduler)]
    (.. scheduler
        getListenerManager
        (addJobListener job-listener))))

(defn add-trigger-listener!
  "Add a [Quartz Trigger listener](https://www.quartz-scheduler.org/documentation/quartz-2.3.0/tutorials/tutorial-lesson-07.html). That will
  be called turing trigger activation."
  [^TriggerListener trigger-listener]
  (when-let [scheduler (scheduler)]
    (.. scheduler
        getListenerManager
        (addTriggerListener trigger-listener))))
