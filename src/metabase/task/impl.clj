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
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.scheduler :as qs]
   [environ.core :as env]
   [metabase.app-db.core :as mdb]
   [metabase.classloader.core :as classloader]
   [metabase.task.bootstrap]
   [metabase.task.job-factory :as job-factory]
   [metabase.task.secure-delegate :as secure-delegate]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.deserialization-allowlist :as deserialization-allowlist]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.io InvalidClassException)
   (java.sql SQLException)
   (java.util Map)
   (org.quartz CronTrigger JobDetail JobExecutionContext JobExecutionException JobKey JobListener
               JobPersistenceException ObjectAlreadyExistsException Scheduler SchedulerException Trigger TriggerKey
               TriggerListener)))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               SCHEDULER INSTANCE                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defonce ^:dynamic ^{:doc "Override the global Quartz scheduler by binding this var."}
  *quartz-scheduler*
  (atom nil))

(defn scheduler
  "Fetch the instance of our Quartz scheduler."
  ^Scheduler []
  @*quartz-scheduler*)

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
  (metabase.task.bootstrap/set-jdbc-backend-properties! (mdb/db-type)))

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

(defn init-scheduler!
  "Initialize our Quartzite scheduler which allows jobs to be submitted and triggers to scheduled. Puts scheduler in
  standby mode. Call [[start-scheduler!]] to begin running scheduled tasks."
  []
  (classloader/the-classloader)
  (when-not @*quartz-scheduler*
    (set-jdbc-backend-properties!)
    (let [new-scheduler (qs/initialize)]
      (when (compare-and-set! *quartz-scheduler* nil new-scheduler)
        (qs/standby new-scheduler)
        (job-factory/add-to-scheduler new-scheduler)
        (log/info "Task scheduler initialized into standby mode.")
        (delete-unreadable-jobs!)
        (check-triggers-at-startup! new-scheduler)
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

(defn stop-scheduler!
  "Stop our Quartzite scheduler and shutdown any running executions."
  []
  (let [[old-scheduler] (reset-vals! *quartz-scheduler* nil)]
    (when old-scheduler
      (qs/shutdown old-scheduler))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           SCHEDULING/DELETING TASKS                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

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
        (.scheduleJob scheduler new-trigger)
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
          (.rescheduleJob scheduler replaced-key new-trigger))))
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

(mu/defn delete-task!
  "Delete a task from the scheduler"
  [job-key :- (ms/InstanceOfClass JobKey) trigger-key :- (ms/InstanceOfClass TriggerKey)]
  (when-let [scheduler (scheduler)]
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
  (when-let [scheduler (scheduler)]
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

;; this is the sanctioned metabase.task/defjob wrapper; it must expand to the quartzite macro
#_{:clj-kondo/ignore [:discouraged-var]}
(defmacro defjob
  "Like `clojurewerkz.quartzite.task/defjob` but with a log context and an OpenTelemetry tracing span."
  [jtype args & body]
  `(jobs/defjob ~jtype ~args
     (log/with-context {:quartz-job-type (quote ~jtype)}
       (tracing/with-span :tasks (str "task." (quote ~jtype)) {:task/name (str (quote ~jtype))}
         ~@body))))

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
