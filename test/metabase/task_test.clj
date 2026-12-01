(ns metabase.task-test
  (:require
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.scheduler :as qs]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.app-db.connection :as mdb.connection]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.quartz]
   [metabase.classloader.core :as classloader]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.core :as task]
   [metabase.task.impl :as task.impl]
   [metabase.task.job-factory :as job-factory]
   [metabase.task.test-util :as task.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.util :as u]
   [metabase.util.deserialization-allowlist :as dal]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (java.lang.annotation Annotation)
   (java.time Duration Instant)
   (java.util Date)
   (java.util.concurrent LinkedBlockingQueue TimeUnit)
   (org.quartz CronTrigger InterruptableJob Job JobDetail JobExecutionContext Scheduler SchedulerException
               Trigger TriggerKey)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

;; make sure we attempt to reschedule tasks so changes made in source are propogated to JDBC backend

(task/defjob TestJob
  {:saved-class "metabase.task_test.TestJob"
   :worktree-scope :main}
  [_])

(defn- job ^JobDetail []
  (jobs/build
   (jobs/of-type TestJob)
   (jobs/with-identity (jobs/key "metabase.task-test.job"))))

(defn- trigger-1 ^CronTrigger []
  (triggers/build
   (triggers/with-identity (triggers/key "metabase.task-test.trigger"))
   (triggers/start-now)
   (triggers/with-schedule
    (cron/schedule
     (cron/cron-schedule "0 0 * * * ? *") ; every hour
     (cron/with-misfire-handling-instruction-do-nothing)))))

(defn- trigger-2 ^CronTrigger []
  (triggers/build
   (triggers/with-identity (triggers/key "metabase.task-test.trigger"))
   (triggers/start-now)
   (triggers/with-schedule
    (cron/schedule
     (cron/cron-schedule "0 0 6 * * ? *") ; at 6 AM every day
     (cron/with-misfire-handling-instruction-ignore-misfires)))))

(defn- do-with-temp-scheduler-and-cleanup! [f]
  (mt/with-temp-scheduler!
    (try
      (f)
      (finally
        (task/delete-task! (.getKey (job)) (.getKey (trigger-1)))))))

(defmacro ^:private with-temp-scheduler-and-cleanup! [& body]
  `(do-with-temp-scheduler-and-cleanup! (fn [] ~@body)))

(defn- triggers []
  (set
   (for [^CronTrigger trigger (qs/get-triggers-of-job (#'task/scheduler) (.getKey (job)))]
     {:cron-expression     (.getCronExpression trigger)
      :misfire-instruction (.getMisfireInstruction trigger)})))

(deftest job-exists?-test
  (with-temp-scheduler-and-cleanup!
    (is (false? (task/job-exists? (.getKey (job)))))
    (task/schedule-task! (job) (trigger-1))
    (is (true? (task/job-exists? (.getKey (job)))))
    (is (false? (task/job-exists? "not-found")))))

(deftest schedule-job-test
  (testing "can we schedule a job?"
    (with-temp-scheduler-and-cleanup!
      (task/schedule-task! (job) (trigger-1))
      (is (= #{{:cron-expression     "0 0 * * * ? *"
                :misfire-instruction CronTrigger/MISFIRE_INSTRUCTION_DO_NOTHING}}
             (triggers))))))

(deftest reschedule-job-test
  (testing "does scheduling a job a second time work without throwing errors?"
    (with-temp-scheduler-and-cleanup!
      (task/schedule-task! (job) (trigger-1))
      (task/schedule-task! (job) (trigger-1))
      (is (= #{{:cron-expression     "0 0 * * * ? *"
                :misfire-instruction CronTrigger/MISFIRE_INSTRUCTION_DO_NOTHING}}
             (triggers))))))

(deftest reschedule-and-replace-job-test
  (testing "does scheduling a job with a *new* trigger replace the original? (can we reschedule a job?)"
    (with-temp-scheduler-and-cleanup!
      (task/schedule-task! (job) (trigger-1))
      (task/schedule-task! (job) (trigger-2))
      (is (= #{{:cron-expression     "0 0 6 * * ? *"
                :misfire-instruction CronTrigger/MISFIRE_INSTRUCTION_IGNORE_MISFIRE_POLICY}}
             (triggers))))))

(deftest reschedule-after-job-was-deleted-test
  (testing "rescheduling schedules the new trigger when the job and its trigger are deleted while it reschedules, as
           Quartz does when the last run of a one-shot trigger completes"
    (with-temp-scheduler-and-cleanup!
      (task/schedule-task! (job) (trigger-1))
      (let [get-triggers (mt/original-fn #'qs/get-triggers-of-job)]
        (mt/with-dynamic-fn-redefs [qs/get-triggers-of-job (fn [scheduler job-key]
                                                             (u/prog1 (get-triggers scheduler job-key)
                                                               (qs/delete-job scheduler job-key)))]
          (task/schedule-task! (job) (trigger-2))))
      (is (= #{{:cron-expression     "0 0 6 * * ? *"
                :misfire-instruction CronTrigger/MISFIRE_INSTRUCTION_IGNORE_MISFIRE_POLICY}}
             (triggers))))))

(deftest scheduler-info-test
  (testing "Make sure scheduler-info doesn't explode and returns info in the general shape we expect"
    (mt/with-temp-scheduler!
      (is (malli= [:map {:closed true}
                   [:scheduler [:+ :string]]
                   [:jobs      [:sequential
                                [:and
                                 [:map-of :keyword :any]
                                 [:map
                                  [:key         ms/NonBlankString]
                                  [:description ms/NonBlankString]
                                  [:triggers    [:sequential
                                                 [:and
                                                  [:map-of :keyword :any]
                                                  [:map
                                                   [:key ms/NonBlankString]
                                                   [:description ms/NonBlankString]
                                                   [:misfire-instruction ms/NonBlankString]
                                                   [:state ms/NonBlankString]]]]]]]]]]
                  (task/scheduler-info))))))

(deftest start-scheduler-no-op-with-env-var-test
  (tu/do-with-unstarted-temp-scheduler!
   (^:once fn* []
     (testing "task/start-scheduler! should no-op When MB_DISABLE_SCHEDULER is set"
       (testing "Sanity check"
         (is (not (qs/started? (#'task/scheduler)))))
       (mt/with-temp-env-var-value! ["MB_DISABLE_SCHEDULER" "TRUE"]
         (task/start-scheduler!)
         (is (not (qs/started? (#'task/scheduler)))))
       (testing "Should still be able to 'schedule' tasks even if scheduler is unstarted"
         (is (some? (task/schedule-task! (job) (trigger-1)))))
       (mt/with-temp-env-var-value! ["MB_DISABLE_SCHEDULER" "FALSE"]
         (task/start-scheduler!)
         (is (qs/started? (#'task/scheduler))))))))

(deftest init-scheduler-publishes-a-ready-scheduler-once-test
  (testing "racing inits attach our job factory once, and publish the scheduler only after attaching it"
    (let [quartz   (reify Scheduler
                     (standby [_]))
          attaches (atom [])
          ;; records whether the scheduler was already published; slow enough for every racer to reach its check
          attach   (fn [_]
                     (Thread/sleep 100)
                     (swap! attaches conj (some? (task/scheduler))))
          go       (promise)]
      (mc/with-bindings {(task.impl/scheduler-handle) nil}
        (mt/with-dynamic-fn-redefs [qs/initialize                               (constantly quartz)
                                    task.impl/set-jdbc-backend-properties!      (constantly nil)
                                    task.impl/delete-jobs-with-no-class!        (constantly nil)
                                    task.impl/reset-errored-triggers!           (constantly nil)
                                    task.impl/set-unreadable-triggers-to-error! (constantly nil)
                                    task.impl/init-tasks!                       (constantly nil)
                                    job-factory/add-to-scheduler                attach]
          (let [racers (mapv (fn [_] (future @go (task/init-scheduler!))) (range 4))]
            (deliver go true)
            (run! deref racers))
          (is (= {:attaches-before-publishing [false]
                  :published?                 true}
                 {:attaches-before-publishing @attaches
                  :published?                 (identical? quartz (task/scheduler))})))))))

(defn- init-with-failing-setup!
  "Run [[task/init-scheduler!]] with a job factory that throws and a scheduler whose shutdown throws
  `shutdown-error`, if given, and report what happened."
  [shutdown-error]
  (let [shutdowns (atom 0)
        quartz    (reify Scheduler
                    (standby [_])
                    (shutdown [_]
                      (swap! shutdowns inc)
                      (some-> shutdown-error throw)))
        failure   (ex-info "attach failed" {})]
    (mc/with-bindings {(task.impl/scheduler-handle) nil}
      (mt/with-dynamic-fn-redefs [qs/initialize                          (constantly quartz)
                                  task.impl/set-jdbc-backend-properties! (constantly nil)
                                  job-factory/add-to-scheduler           (fn [_] (throw failure))]
        (let [thrown (try
                       (task/init-scheduler!)
                       nil
                       (catch Throwable e
                         e))]
          {:setup-error-thrown? (identical? failure thrown)
           :suppressed          (some->> ^Throwable thrown .getSuppressed (mapv ex-message))
           :shutdowns           @shutdowns
           :published?          (some? (task/scheduler))})))))

(deftest init-scheduler-shuts-down-a-scheduler-it-cannot-ready-test
  (testing "a scheduler whose setup fails is shut down and not published, and the setup's own exception is thrown"
    (is (= {:setup-error-thrown? true
            :suppressed          []
            :shutdowns           1
            :published?          false}
           (init-with-failing-setup! nil))))
  (testing "a shutdown that fails too is attached to the setup's exception, not thrown in its place"
    (is (= {:setup-error-thrown? true
            :suppressed          ["shutdown failed"]
            :shutdowns           1
            :published?          false}
           (init-with-failing-setup! (ex-info "shutdown failed" {}))))))

(defn- capitalize-if-mysql [s]
  (cond-> (name s)
    (= :mysql (mdb.connection/db-type))
    u/upper-case-en
    true keyword))

(deftest start-scheduler-will-cleanup-jobs-without-class-test
  ;; we can't use the temp scheduler in this test because the temp scheduler use an in-memory jobstore
  ;; and we need update the job class in the database to trigger the cleanup
  (let [scheduler-initialized? (some? (#'task/scheduler))]
    (try
      (when-not scheduler-initialized?
        (task/start-scheduler!))
      (task/schedule-task! (job) (trigger-1))
      (testing "make sure the job is in the database before we start the scheduler"
        (is (t2/exists? (capitalize-if-mysql :qrtz_job_details) (capitalize-if-mysql :job_name) "metabase.task-test.job")))
      ;; update the job class to a non-existent class
      (t2/update! (capitalize-if-mysql :qrtz_job_details) (capitalize-if-mysql :job_name) "metabase.task-test.job"
                  {(capitalize-if-mysql :job_class_name) "NOT_A_REAL_CLASS"})
      ;; stop the scheduler then restart so [[task/delete-jobs-with-no-class!]] is triggered
      (task/stop-scheduler!)
      (task/start-scheduler!)
      (testing "the job should be removed from the database when the scheduler starts"
        (is (not (t2/exists? (capitalize-if-mysql :qrtz_job_details) (capitalize-if-mysql :job_name) "metabase.task-test.job"))))
      (finally
        ;; restore the state of scheduler before we start the test
        (if scheduler-initialized?
          (task/start-scheduler!)
          (task/stop-scheduler!))))))

(defmacro ^:private with-jdbc-scheduler!
  "Runs `body` with a JDBC-backed scheduler, and stops it afterwards unless one was already running.
  A scheduler that this starts stays in standby: it stores and loads jobs, and fires no trigger."
  [& body]
  `(let [running?# (some? (#'task/scheduler))]
     (when-not running?#
       ;; the tasks' initializers start threads that outlive the scheduler, so only the scheduler starts
       (mt/with-dynamic-fn-redefs [task.impl/init-tasks! (constantly nil)]
         (task/init-scheduler!)))
     (try
       ~@body
       (finally
         (when-not running?#
           (task/stop-scheduler!))))))

(defn- stored-job-class-name []
  (t2/select-one-fn (capitalize-if-mysql :job_class_name)
                    (capitalize-if-mysql :qrtz_job_details)
                    (capitalize-if-mysql :job_name) "metabase.task-test.job"))

(defn- trigger-that-starts-next-week
  "An hourly trigger like [[trigger-1]] that can't fire while a test runs."
  ^CronTrigger []
  (triggers/build
   (triggers/with-identity (triggers/key "metabase.task-test.trigger"))
   (triggers/start-at (Date/from (.plus (Instant/now) (Duration/ofDays 7))))
   (triggers/with-schedule
    (cron/schedule
     (cron/cron-schedule "0 0 * * * ? *")
     (cron/with-misfire-handling-instruction-do-nothing)))))

(defonce ^:private moved-job-runs (atom 0))

(task/defjob MovedJob
  "A job as it is after its namespace moved: its saved class name is not the one this namespace would give."
  {:saved-class "metabase.task_test_before_the_move.MovedJob"
   :worktree-scope :main}
  [_]
  (swap! moved-job-runs inc))

(defn- moved-job ^JobDetail []
  (jobs/build
   (jobs/of-type MovedJob)
   (jobs/with-identity (jobs/key "metabase.task-test.job"))))

(defn- loadable-class-name
  "Returns `class-name` if a class of that name loads, as Quartz would load a stored job's class."
  [class-name]
  (try
    (.getName (Class/forName class-name true (classloader/the-classloader)))
    (catch ClassNotFoundException _
      nil)))

(deftest startup-cleanup-keeps-a-moved-job-that-kept-its-saved-class-test
  ;; The row is stored under the `:saved-class`, which is not the name the namespace would give the class.
  (with-jdbc-scheduler!
    (try
      ;; the row is this test's own, and its trigger starts next week, so the scheduler never fires it
      (task/schedule-task! (moved-job) (trigger-that-starts-next-week))
      (#'task.impl/delete-jobs-with-no-class!)
      (let [^JobDetail stored (qs/get-job (#'task/scheduler) (.getKey (moved-job)))
            ^Class job-class  (.getJobClass stored)
            runs-before       @moved-job-runs]
        ;; Quartz fires a job by calling `execute` on a new instance of the class that the stored name loads.
        (.execute ^Job (.newInstance (.getDeclaredConstructor job-class (make-array Class 0))
                                     (object-array 0))
                  nil)
        (is (= {:stored-class-name   "metabase.task_test_before_the_move.MovedJob"
                :loaded-class-name   "metabase.task_test_before_the_move.MovedJob"
                :defined-here?       true
                :name-from-namespace nil
                :triggers            #{{:cron-expression     "0 0 * * * ? *"
                                        :misfire-instruction CronTrigger/MISFIRE_INSTRUCTION_DO_NOTHING}}
                :runs                1}
               {:stored-class-name   (stored-job-class-name)
                :loaded-class-name   (.getName job-class)
                :defined-here?       (identical? job-class MovedJob)
                :name-from-namespace (loadable-class-name "metabase.task_test.MovedJob")
                :triggers            (triggers)
                :runs                (- @moved-job-runs runs-before)})))
      (finally
        (task/delete-task! (.getKey (moved-job)) (.getKey (trigger-1)))))))

(task/defjob AnnotatedJob
  "A job with both Quartz annotations."
  {:saved-class   "metabase.task_test.AnnotatedJob"
   :concurrent?   false
   :persist-data? true
   :worktree-scope :main}
  [_])

(task/defjob DefaultsJob
  {:saved-class "metabase.task_test.DefaultsJob", :concurrent? true, :persist-data? false
   :worktree-scope :main}
  [_])

(task/defjob-type InterruptableTestJob
  "A job that implements more than `org.quartz.Job`."
  {:saved-class "metabase.task_test.InterruptableTestJob", :concurrent? false}
  org.quartz.Job
  (execute [_ _])
  org.quartz.InterruptableJob
  (interrupt [_]))

(defn- annotation-names [^Class c]
  (into #{} (map #(.getSimpleName (.annotationType ^Annotation %))) (.getAnnotations c)))

(deftest defjob-options-put-quartz-annotations-on-the-class-test
  (is (= {:annotated     {:class-name                       "metabase.task_test.AnnotatedJob"
                          :annotations                      #{"DisallowConcurrentExecution"
                                                              "PersistJobDataAfterExecution"}
                          :concurrent-execution-disallowed? true
                          :persist-job-data?                true}
          :defaults      {:class-name                       "metabase.task_test.DefaultsJob"
                          :annotations                      #{}
                          :concurrent-execution-disallowed? false
                          :persist-job-data?                false}
          :interruptable {:class-name                       "metabase.task_test.InterruptableTestJob"
                          :annotations                      #{"DisallowConcurrentExecution"}
                          :concurrent-execution-disallowed? true
                          :persist-job-data?                false}}
         (update-vals {:annotated     AnnotatedJob
                       :defaults      DefaultsJob
                       :interruptable InterruptableTestJob}
                      (fn [^Class c]
                        (let [^JobDetail detail (jobs/build (jobs/of-type c))]
                          {:class-name                       (.getName c)
                           :annotations                      (annotation-names c)
                           :concurrent-execution-disallowed? (.isConcurrentExectionDisallowed detail)
                           :persist-job-data?                (.isPersistJobDataAfterExecution detail)}))))))

(deftest defjob-defines-a-factory-test
  ;; Kondo lints `task/defjob` as a `defn`, so it does not know the factory of a job defined with it.
  (let [->annotated-job (ns-resolve 'metabase.task-test '->AnnotatedJob)]
    (is (= {:job?           true
            :interruptable? true
            :docstring      "A job with both Quartz annotations."}
           {:job?           (instance? Job (->annotated-job))
            :interruptable? (instance? InterruptableJob (->InterruptableTestJob))
            :docstring      (:doc (meta ->annotated-job))}))))

(defn- definition-error
  "Returns the message of the error that expanding the job definition `form` in this namespace throws."
  [form]
  (binding [*ns* (the-ns 'metabase.task-test)]
    (try
      (when (macroexpand-1 form)
        nil)
      (catch Throwable e
        (ex-message (or (ex-cause e) e))))))

(deftest defjob-rejects-an-invalid-definition-test
  (is (=? {;; the entry to paste, with the class name that this namespace gives the type
           :no-saved-class        #"(?s).*\n\n  :saved-class \"metabase\.task_test\.NewJob\"\n\n.*"
           :no-options            #"(?s).*\n\n  \{:saved-class \"metabase\.task_test\.NewJob\", :worktree-scope :main\}\n"
           :unknown-option        #".*unknown options \[:durable\?\]\. The options are \[.*\]\."
           :not-a-literal         #".*its `:saved-class` must be a string literal\."
           :not-a-class-name      #".*\"metabase\.task-test\.NewJob\" is not a fully qualified Java class name.*"
           :no-package            #".*\"NewJob\" is not a fully qualified Java class name.*"
           :not-a-boolean         #".*its `:concurrent\?` must be `true` or `false`\."
           :no-worktree-scope     #".*it needs a `:worktree-scope`, `:main` .* or `:each` .*"
           :unknown-scope         #".*it needs a `:worktree-scope`, `:main` .* or `:each` .*"
           :scope-of-type         #".*it takes no `:worktree-scope`.*"
           :metadata              #".*its type name has metadata\..*"
           :two-arguments         #".*its argument vector takes one binding.*"
           :valid                 nil}
          (update-vals
           '{:no-saved-class    (task/defjob NewJob {:concurrent? false, :worktree-scope :main} [_])
             :no-options        (task/defjob NewJob [_])
             :unknown-option    (task/defjob NewJob {:saved-class "a.NewJob", :durable? true, :worktree-scope :main} [_])
             :not-a-literal     (task/defjob NewJob {:saved-class (str "a." "NewJob"), :worktree-scope :main} [_])
             :not-a-class-name  (task/defjob NewJob {:saved-class "metabase.task-test.NewJob", :worktree-scope :main} [_])
             :no-package        (task/defjob-type NewJob {:saved-class "NewJob"} org.quartz.Job)
             :not-a-boolean     (task/defjob NewJob {:saved-class "a.NewJob", :concurrent? nil, :worktree-scope :main} [_])
             :no-worktree-scope (task/defjob NewJob {:saved-class "a.NewJob"} [_])
             :unknown-scope     (task/defjob NewJob {:saved-class "a.NewJob", :worktree-scope :trigger} [_])
             :scope-of-type     (task/defjob-type NewJob {:saved-class "a.NewJob", :worktree-scope :main} org.quartz.Job)
             :metadata          (task/defjob ^{:doc "A job."} NewJob {:saved-class "a.NewJob", :worktree-scope :main} [_])
             :two-arguments     (task/defjob NewJob {:saved-class "a.NewJob", :worktree-scope :main} [_ _])
             :valid             (task/defjob NewJob "A job." {:saved-class "a.NewJob", :worktree-scope :main} [_])}
           definition-error))))

(deftest defjob-allows-the-position-metadata-of-a-reader-test
  ;; Eastwood reads the source with a reader that puts the line and column on every symbol.
  (is (nil? (definition-error (list 'task/defjob
                                    (with-meta 'NewJob {:line 1, :column 14})
                                    {:saved-class "a.NewJob", :worktree-scope :main}
                                    '[_])))))

(def ^:private ^LinkedBlockingQueue blocking-job-started (LinkedBlockingQueue.))

(def ^:private ^LinkedBlockingQueue blocking-job-release (LinkedBlockingQueue.))

(task/defjob BlockingJob
  {:saved-class "metabase.task_test.BlockingJob"
   :concurrent? false
   :worktree-scope :main}
  [job-context]
  (.put blocking-job-started (.getName (.getKey (.getTrigger ^JobExecutionContext job-context))))
  (.take blocking-job-release))

(def ^:private blocking-job-key (jobs/key "metabase.task-test.blocking-job"))

(defn- blocking-job ^JobDetail []
  (jobs/build
   (jobs/of-type BlockingJob)
   (jobs/with-identity blocking-job-key)
   (jobs/store-durably)))

(defn- one-shot-trigger [trigger-name]
  (triggers/build
   (triggers/with-identity (triggers/key trigger-name))
   (triggers/for-job blocking-job-key)
   (triggers/start-now)))

(defn- next-blocking-job-start []
  (.poll blocking-job-started 5 TimeUnit/SECONDS))

(defn- test-schedule-once! []
  (.clear blocking-job-started)
  (.clear blocking-job-release)
  (testing "trigger with unused key runs"
    (is (true? (task/schedule-once! (blocking-job) (one-shot-trigger "first"))))
    (is (= "first" (next-blocking-job-start))))
  (dotimes [_ 3]
    (task/schedule-once! (blocking-job) (one-shot-trigger "first"))
    (task/schedule-once! (blocking-job) (one-shot-trigger "second")))
  (testing "no trigger starts while first run blocks"
    (is (nil? (.poll blocking-job-started 500 TimeUnit/MILLISECONDS))))
  (testing "triggers scheduled many times during run each run once after it"
    (dotimes [_ 3]
      (.put blocking-job-release :go))
    (is (= #{"first" "second"} (set [(next-blocking-job-start) (next-blocking-job-start)])))
    (is (nil? (.poll blocking-job-started 500 TimeUnit/MILLISECONDS)))))

(deftest schedule-once-test
  (mt/with-temp-scheduler!
    (test-schedule-once!)))

(deftest schedule-once-with-jdbc-job-store-test
  (with-jdbc-scheduler!
    (let [standby? (.isInStandbyMode (task/scheduler))]
      (try
        (task/add-job! (blocking-job))
        (qs/start (task/scheduler))
        (test-schedule-once!)
        (finally
          (qs/delete-job (task/scheduler) blocking-job-key)
          (when standby?
            (qs/standby (task/scheduler))))))))

(defn- blocking-job-of-its-own ^JobDetail [job-name]
  (jobs/build
   (jobs/of-type BlockingJob)
   (jobs/with-identity (jobs/key job-name))))

(defn- trigger-of-job [^JobDetail job trigger-name]
  (triggers/build
   (triggers/with-identity (triggers/key trigger-name))
   (triggers/for-job (.getKey job))
   (triggers/start-now)))

(deftest schedule-once-with-job-per-trigger-test
  (with-jdbc-scheduler!
    (let [standby? (.isInStandbyMode (task/scheduler))
          job-a    (blocking-job-of-its-own "metabase.task-test.blocking-job.a")
          job-b    (blocking-job-of-its-own "metabase.task-test.blocking-job.b")]
      (try
        (task/add-job! (blocking-job))
        (qs/start (task/scheduler))
        (.clear blocking-job-started)
        (.clear blocking-job-release)
        (task/schedule-once! job-a (trigger-of-job job-a "a"))
        (is (= "a" (next-blocking-job-start)))
        (testing "other job runs during run"
          (task/schedule-once! job-b (trigger-of-job job-b "b"))
          (is (= "b" (next-blocking-job-start))))
        (testing "same job scheduled during its run waits for it and runs once"
          (dotimes [_ 3]
            (task/schedule-once! job-a (trigger-of-job job-a "a")))
          (is (nil? (.poll blocking-job-started 500 TimeUnit/MILLISECONDS)))
          (dotimes [_ 2]
            (.put blocking-job-release :go))
          (is (= "a" (next-blocking-job-start)))
          (.put blocking-job-release :go)
          (is (nil? (.poll blocking-job-started 500 TimeUnit/MILLISECONDS))))
        (testing "job is deleted after its last run"
          (is (nil? (qs/get-job (task/scheduler) (.getKey job-a)))))
        (finally
          (dotimes [_ 3]
            (.put blocking-job-release :go))
          (qs/delete-jobs (task/scheduler) [blocking-job-key (.getKey job-a) (.getKey job-b)])
          (when standby?
            (qs/standby (task/scheduler))))))))

(deftest schedule-once-without-running-scheduler-test
  (tu/do-with-unstarted-temp-scheduler!
   (fn []
     (is (nil? (task/schedule-once! (blocking-job) (one-shot-trigger "first"))))
     (is (not (task/job-exists? blocking-job-key))))))

(deftest schedule-once-that-scheduler-refuses-test
  (let [refusing-scheduler (reify Scheduler
                             (isInStandbyMode [_] false)
                             (^void scheduleJob [_ ^JobDetail _job ^java.util.Set _triggers ^boolean _replace]
                               (throw (SchedulerException. "job store is down"))))]
    (mc/with-bindings {(task.impl/scheduler-handle) refusing-scheduler}
      (is (nil? (task/schedule-once! (blocking-job) (one-shot-trigger "first")))))))

(def ^:private ^LinkedBlockingQueue scope-job-scopes (LinkedBlockingQueue.))

(task/defjob ScopeJob
  {:saved-class "metabase.task_test.ScopeJob"
   :worktree-scope :main}
  [_]
  (.put scope-job-scopes (mdb/worktree-scope)))

(def ^:private scope-job-key (jobs/key "metabase.task-test.scope-job"))

(def ^:private scope-trigger-key (triggers/key "metabase.task-test.scope-trigger"))

(defn- scope-job ^JobDetail []
  (jobs/build
   (jobs/of-type ScopeJob)
   (jobs/with-identity scope-job-key)
   (jobs/store-durably)))

(defn- immediate-scope-trigger
  "A trigger of the scope job that fires now."
  ^Trigger []
  (triggers/build
   (triggers/with-identity scope-trigger-key)
   (triggers/for-job scope-job-key)
   (triggers/start-now)))

(defn- next-scope-job-scope []
  (.poll scope-job-scopes 5 TimeUnit/SECONDS))

(deftest job-scheduled-in-worktree-runs-in-default-worktree-test
  (mt/with-temp-scheduler!
    (.clear scope-job-scopes)
    (mdb/with-worktree-scope 42
      (task/schedule-task! (scope-job) (immediate-scope-trigger)))
    (is (= mdb/default-worktree-scope (next-scope-job-scope)))
    (task/delete-task! scope-job-key scope-trigger-key)))

(def ^:private each-scope-job-scopes (atom []))

(task/defjob EachScopeJob
  {:saved-class    "metabase.task_test.EachScopeJob"
   :worktree-scope :each}
  [_]
  (swap! each-scope-job-scopes conj (mdb/worktree-id)))

(deftest each-worktree-job-runs-in-every-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (worktree.tu/with-worktree [other-worktree-id]
        (reset! each-scope-job-scopes [])
        (mdb/with-worktree-scope worktree-id
          (task.tu/execute-job! (EachScopeJob.)))
        (let [scopes @each-scope-job-scopes]
          (testing "job runs in default worktree first"
            (is (= mdb/default-worktree-id (first scopes))))
          (testing "job runs once in each worktree, whatever worktree its thread works in"
            (is (= 1 (count (filter #{worktree-id} scopes))))
            (is (= 1 (count (filter #{other-worktree-id} scopes))))
            (is (= (count scopes) (count (distinct scopes))))))))))

(deftest each-worktree-job-runs-in-every-worktree-when-one-throws-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (let [scopes (atom [])]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"default worktree failed"
                              (task.impl/run-in-each-worktree
                               (fn []
                                 (swap! scopes conj (mdb/worktree-id))
                                 (when (= mdb/default-worktree-id (mdb/worktree-id))
                                   (throw (ex-info "default worktree failed" {})))))))
        (is (some #{worktree-id} @scopes))))))

(def ^:private other-trigger-group
  "A trigger group other than Quartz's default, as queue message triggers use."
  "metabase.task-test.group")

(defn- trigger-with-job-data
  "A trigger named `trigger-name`, in `group` or the default group, for [[job]] that starts next week, so the scheduler
  never fires it, holding `job-data` as its own job data."
  (^Trigger [trigger-name job-data]
   (trigger-with-job-data trigger-name nil job-data))
  (^Trigger [trigger-name group job-data]
   (triggers/build
    (triggers/with-identity (if group (triggers/key trigger-name group) (triggers/key trigger-name)))
    (triggers/for-job (jobs/key "metabase.task-test.job"))
    (triggers/using-job-data job-data)
    (triggers/start-at (Date/from (.plus (Instant/now) (Duration/ofDays 7))))
    (triggers/with-schedule
     (cron/schedule
      (cron/cron-schedule "0 0 * * * ? *")
      (cron/with-misfire-handling-instruction-do-nothing))))))

(defn- trigger-state [trigger-name]
  (t2/select-one-fn (capitalize-if-mysql :trigger_state)
                    (capitalize-if-mysql :qrtz_triggers)
                    (capitalize-if-mysql :trigger_name) trigger-name))

(defn- serialize-job-data
  "`m` as a `JobDataMap`, serialized the way Quartz stores trigger job data."
  ^bytes [m]
  (let [baos (java.io.ByteArrayOutputStream.)]
    (with-open [oos (java.io.ObjectOutputStream. baos)]
      (.writeObject oos (org.quartz.JobDataMap. ^java.util.Map m)))
    (.toByteArray baos)))

(defn- rename-class
  "`bs` with the class name `from` replaced by `to` of the same length, as written by a JVM that has a class this one
  lacks."
  ^bytes [^bytes bs ^String from ^String to]
  (.getBytes (.replace (String. bs "ISO-8859-1") from to) "ISO-8859-1"))

(defn- set-trigger-job-data!
  "Overwrite the stored job data of the trigger `trigger-name` with `bs`."
  [trigger-name ^bytes bs]
  (t2/update! (capitalize-if-mysql :qrtz_triggers) (capitalize-if-mysql :trigger_name) trigger-name
              {(capitalize-if-mysql :job_data) bs}))

(defn- delete-test-rows!
  "Delete this test's job and triggers with SQL: Quartz's own delete reads job data, which fails for these rows."
  []
  (let [trigger-names ["metabase.task-test.readable" "metabase.task-test.unreadable" "metabase.task-test.paused"
                       "metabase.task-test.blocked" "metabase.task-test.corrupt" "metabase.task-test.absent-class"
                       "metabase.task-test.not-a-map" "metabase.task-test.other-group-unreadable"
                       "metabase.task-test.other-group-errored"]]
    (t2/delete! (capitalize-if-mysql :qrtz_cron_triggers) (capitalize-if-mysql :trigger_name) [:in trigger-names])
    (t2/delete! (capitalize-if-mysql :qrtz_triggers) (capitalize-if-mysql :trigger_name) [:in trigger-names])
    (t2/delete! (capitalize-if-mysql :qrtz_job_details) (capitalize-if-mysql :job_name) "metabase.task-test.job")))

(deftest startup-sets-triggers-with-unreadable-job-data-to-error-test
  (testing "unreadable job data in waiting and blocked triggers of any group goes to ERROR; others stay or reset"
    (with-jdbc-scheduler!
      (try
        (let [scheduler ^Scheduler (#'task/scheduler)]
          (.addJob scheduler (jobs/build (jobs/of-type TestJob)
                                         (jobs/with-identity (jobs/key "metabase.task-test.job"))
                                         (jobs/store-durably))
                   true)
          (.scheduleJob scheduler (trigger-with-job-data "metabase.task-test.readable" {"n" 1}))
          (doseq [trigger-name ["metabase.task-test.unreadable"
                                "metabase.task-test.paused"
                                "metabase.task-test.blocked"]]
            (.scheduleJob scheduler (trigger-with-job-data trigger-name
                                                           {"pool" (com.mchange.v2.c3p0.PoolBackedDataSource.)})))
          ;; a group other than the default, as queue message triggers use
          (.scheduleJob scheduler (trigger-with-job-data "metabase.task-test.other-group-unreadable" other-trigger-group
                                                         {"pool" (com.mchange.v2.c3p0.PoolBackedDataSource.)}))
          (.scheduleJob scheduler (trigger-with-job-data "metabase.task-test.other-group-errored" other-trigger-group
                                                         {"n" 1}))
          (t2/update! (capitalize-if-mysql :qrtz_triggers)
                      (capitalize-if-mysql :trigger_name) "metabase.task-test.other-group-errored"
                      {(capitalize-if-mysql :trigger_state) "ERROR"})
          ;; paused on purpose: a reset at the next startup must not resume it
          (.pauseTrigger scheduler (triggers/key "metabase.task-test.paused"))
          ;; job data written by a JVM with a class this one lacks, and job data cut short
          (doseq [trigger-name ["metabase.task-test.corrupt" "metabase.task-test.absent-class"
                                "metabase.task-test.not-a-map"]]
            (.scheduleJob scheduler (trigger-with-job-data trigger-name {"n" 1})))
          (set-trigger-job-data! "metabase.task-test.absent-class"
                                 (-> (serialize-job-data {"point" (java.awt.Point. 1 2)})
                                     (rename-class "java.awt.Point" "java.awt.Poinx")))
          (set-trigger-job-data! "metabase.task-test.corrupt"
                                 (let [bs (serialize-job-data {"n" 1})]
                                   (java.util.Arrays/copyOf bs (quot (alength bs) 2))))
          ;; an allowed object that is not a map, which Quartz fails to cast
          (set-trigger-job-data! "metabase.task-test.not-a-map"
                                 (let [baos (java.io.ByteArrayOutputStream.)]
                                   (with-open [oos (java.io.ObjectOutputStream. baos)]
                                     (.writeObject oos "not a map"))
                                   (.toByteArray baos)))
          ;; blocked behind a running execution of its job: Quartz sets it back to WAITING when that finishes
          (t2/update! (capitalize-if-mysql :qrtz_triggers)
                      (capitalize-if-mysql :trigger_name) "metabase.task-test.blocked"
                      {(capitalize-if-mysql :trigger_state) "BLOCKED"})
          ;; the order [[task/init-scheduler!]] runs them in
          (#'task.impl/reset-errored-triggers! scheduler)
          (#'task.impl/set-unreadable-triggers-to-error! scheduler)
          (is (= {:readable               "WAITING"
                  :unreadable             "ERROR"
                  :paused                 "PAUSED"
                  :blocked                "ERROR"
                  :corrupt                "ERROR"
                  :absent-class           "ERROR"
                  :not-a-map              "ERROR"
                  :other-group-unreadable "ERROR"
                  :other-group-errored    "WAITING"}
                 {:readable               (trigger-state "metabase.task-test.readable")
                  :unreadable             (trigger-state "metabase.task-test.unreadable")
                  :paused                 (trigger-state "metabase.task-test.paused")
                  :blocked                (trigger-state "metabase.task-test.blocked")
                  :corrupt                (trigger-state "metabase.task-test.corrupt")
                  :absent-class           (trigger-state "metabase.task-test.absent-class")
                  :not-a-map              (trigger-state "metabase.task-test.not-a-map")
                  :other-group-unreadable (trigger-state "metabase.task-test.other-group-unreadable")
                  :other-group-errored    (trigger-state "metabase.task-test.other-group-errored")})))
        (finally
          (delete-test-rows!))))))

(deftest startup-cleanup-deletes-a-job-whose-job-data-is-refused-test
  (doseq [[label stored-job-data]
          [["an unlisted class this JVM has"
            nil]
           ["an unlisted class this JVM lacks"
            (-> (serialize-job-data {"point" (java.awt.Point. 1 2)})
                (rename-class "java.awt.Point" "java.awt.Poinx"))]]]
    (testing (str "a job whose job data names " label " is logged at ERROR and deleted")
      (with-jdbc-scheduler!
        (try
          (.addJob ^Scheduler (#'task/scheduler)
                   (jobs/build (jobs/of-type TestJob)
                               (jobs/with-identity (jobs/key "metabase.task-test.job"))
                               (jobs/using-job-data {"pool" (com.mchange.v2.c3p0.PoolBackedDataSource.)})
                               (jobs/store-durably))
                   true)
          (when stored-job-data
            (t2/update! (capitalize-if-mysql :qrtz_job_details) (capitalize-if-mysql :job_name) "metabase.task-test.job"
                        {(capitalize-if-mysql :job_data) stored-job-data}))
          (mt/with-log-messages-for-level [messages [metabase.task.impl :error]]
            (#'task.impl/delete-jobs-with-no-class!)
            (is (=? {:kept?  false
                     :logged [#"Deleting Quartz job .*metabase\.task-test\.job: its job data holds a class .*"]}
                    {:kept?  (t2/exists? (capitalize-if-mysql :qrtz_job_details)
                                         (capitalize-if-mysql :job_name) "metabase.task-test.job")
                     :logged (mapv :message (messages))})))
          (finally
            (delete-test-rows!)))))))

(deftest init-scheduler-checks-trigger-job-data-after-resetting-errored-triggers-test
  (testing "init resets errored triggers before it sets unreadable ones to ERROR, so the reset never undoes that"
    (let [quartz (reify Scheduler
                   (standby [_]))
          calls  (atom [])
          record (fn [step] (fn [& _] (swap! calls conj step)))]
      (mc/binding (task.impl/scheduler-handle) nil
                  (fn []
                    (mt/with-dynamic-fn-redefs [qs/initialize                              (constantly quartz)
                                                task.impl/set-jdbc-backend-properties!     (constantly nil)
                                                task.impl/delete-jobs-with-no-class!       (record :delete-jobs)
                                                task.impl/reset-errored-triggers!          (record :reset-errored)
                                                task.impl/set-unreadable-triggers-to-error! (record :set-unreadable)
                                                task.impl/init-tasks!                      (constantly nil)
                                                job-factory/add-to-scheduler               (constantly nil)]
                      (task/init-scheduler!)
                      (is (= [:delete-jobs :reset-errored :set-unreadable] @calls))))))))

(deftest ^:parallel unreadable-trigger-data?-test
  (testing "refusals, corrupt bytes and a non-map count as unreadable; classpath and connection failures do not"
    (let [wrapped     (fn [cause] (org.quartz.JobPersistenceException. "Couldn't retrieve trigger" cause))
          dropped     (doto (java.sql.SQLException. "An I/O error occurred while sending to the backend.")
                        (.initCause (java.io.EOFException.)))
          unreadable? (comp #'task.impl/unreadable-trigger-data? wrapped)]
      (is (= {:refused        true
              :truncated      true
              :bad-header     true
              :not-a-map      true
              :missing-class  false
              :serial-version false
              :dropped-conn   false
              :eof-over-sql   false}
             {:refused        (unreadable? (#'dal/refusal "x.Y" (Exception.)))
              :truncated      (unreadable? (java.io.EOFException.))
              :bad-header     (unreadable? (java.io.StreamCorruptedException. "invalid stream header"))
              :not-a-map      (unreadable? (ClassCastException. "java.lang.String cannot be cast to java.util.Map"))
              :missing-class  (unreadable? (ClassNotFoundException. "clojure.lang.Nope"))
              :serial-version (unreadable? (java.io.InvalidClassException. "x.Y" "local class incompatible"))
              :dropped-conn   (unreadable? dropped)
              :eof-over-sql   (unreadable? (doto (java.io.EOFException.) (.initCause (java.sql.SQLException.))))})))))

(deftest startup-pass-continues-past-a-failed-state-write-test
  (testing "a failed ERROR write for one trigger is logged, and the pass still handles the rest"
    (let [keys     [(TriggerKey. "a") (TriggerKey. "b")]
          attempts (atom [])
          quartz   (reify Scheduler
                     (getTriggerKeys [_ _] (set keys))
                     (getTrigger [_ _]
                       (throw (org.quartz.JobPersistenceException. "Couldn't retrieve trigger"
                                                                   (#'dal/refusal "x.Y" (Exception.)))))
                     (getSchedulerName [_] "test"))]
      (mt/with-dynamic-fn-redefs [mdb/set-quartz-trigger-error-state!
                                  (fn [_sched-name trigger-name _group]
                                    (swap! attempts conj trigger-name)
                                    (throw (ex-info "lock timeout" {})))]
        (#'task.impl/set-unreadable-triggers-to-error! quartz)
        (is (= #{"a" "b"} (set @attempts)))))))

(deftest startup-pass-leaves-a-trigger-whose-job-data-class-cannot-link-test
  (testing "a LinkageError reading one trigger is logged, the trigger is left alone, and the pass carries on"
    (let [writes (atom [])
          quartz (reify Scheduler
                   (getTriggerKeys [_ _] #{(TriggerKey. "cannot-link") (TriggerKey. "refused")})
                   (getTrigger [_ tk]
                     (if (= "cannot-link" (.getName ^TriggerKey tk))
                       (throw (NoClassDefFoundError. "x/MissingSuperclass"))
                       (throw (org.quartz.JobPersistenceException. "Couldn't retrieve trigger"
                                                                   (#'dal/refusal "x.Y" (Exception.))))))
                   (getSchedulerName [_] "test"))]
      (mt/with-dynamic-fn-redefs [mdb/set-quartz-trigger-error-state!
                                  (fn [_sched-name trigger-name _group]
                                    (swap! writes conj trigger-name))]
        (#'task.impl/set-unreadable-triggers-to-error! quartz)
        (is (= ["refused"] @writes))))))
