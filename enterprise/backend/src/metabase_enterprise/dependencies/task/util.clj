(ns metabase-enterprise.dependencies.task.util
  "What the dependencies module's self-rescheduling jobs share: their scheduling, each job described by a map of its
  `:job-type`, `:job-key`, `:trigger-key` and `:job-name`, the getters of its `:batch-size`, `:delay-minutes` and
  `:variance-minutes` settings, and `:run-batch!`, which processes a batch with a `::dependencies.schema/job-opts` map
  and returns how many seconds from now to run again, or nil to stop; the reading of the entities of a batch, one at a
  time when reading them together fails; and the rethrowing of a failure while the app DB is unreachable."
  (:require
   [clojure.set :as set]
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.triggers :as triggers]
   [com.climate.claypoole :as cp]
   [java-time.api :as t]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.dependency-types :as deps.dependency-types]
   [metabase-enterprise.dependencies.schema :as dependencies.schema]
   [metabase-enterprise.dependencies.settings :as deps.settings]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.task.core :as task]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.util Date)
   (java.util.concurrent ExecutorService TimeUnit)
   (java.util.concurrent.locks ReentrantLock)
   (org.quartz Scheduler)))

(set! *warn-on-reflection* true)

(def ^:private Job
  "A self-rescheduling job, as the namespace docstring describes it."
  [:map {:closed true}
   [:job-type         [:fn {:error/message "a job class"} class?]]
   [:job-key          :string]
   [:trigger-key      :string]
   [:job-name         :string]
   [:batch-size       [:fn {:error/message "a setting getter"} ifn?]]
   [:delay-minutes    [:fn {:error/message "a setting getter"} ifn?]]
   [:variance-minutes [:fn {:error/message "a setting getter"} ifn?]]
   [:run-batch!       [:fn {:error/message "a function"} ifn?]]])

(def ^:private MaybeScheduler
  "A Quartz scheduler, or nil when none is running."
  [:maybe (ms/InstanceOfClass Scheduler)])

(defonce ^:private batch-locks (atom {}))

(mu/defn- batch-lock :- (ms/InstanceOfClass ReentrantLock)
  "The lock of `job` on this node only: Quartz already keeps scheduled runs apart across the cluster. Fair, so a
  waiting runner gets the next batch."
  ^ReentrantLock [{:keys [job-key]} :- Job]
  (get (swap! batch-locks update job-key #(or % (ReentrantLock. true))) job-key))

(mu/defn- run-batch-locked! :- :any
  "Run a batch of `job` with `opts` once no other runner on this node is running one, and return its result. Two
  runners taking a batch at once would process the same entities."
  [{:keys [run-batch!] :as job} :- Job
   opts                         :- ::dependencies.schema/job-opts]
  (let [lock (batch-lock job)]
    (.lock lock)
    (try
      (run-batch! opts)
      (finally
        (.unlock lock)))))

(mu/defn- job-delay :- ms/IntGreaterThanOrEqualToZero
  "A random delay in seconds between `delay - variance` and `delay + variance` minutes."
  [delay    :- :int
   variance :- :int]
  (let [delay-duration    (t/duration delay :minutes)
        variance-duration (t/duration variance :minutes)]
    (max 0 (.. delay-duration
               (minus variance-duration)
               (plusSeconds (rand-int (.. variance-duration
                                          (multipliedBy 2)
                                          toSeconds)))
               toSeconds))))

(mu/defn next-run-delay :- ms/IntGreaterThanOrEqualToZero
  "A random delay in seconds before `job` runs again after a failure, within its variance of its delay."
  [{:keys [delay-minutes variance-minutes]} :- Job]
  (job-delay (delay-minutes) (variance-minutes)))

(mu/defn- next-fire-time :- [:maybe (ms/InstanceOfClass Date)]
  "When the trigger with `trigger-key` fires next on `scheduler`, or nil when it is not pending."
  ^Date [^Scheduler scheduler :- MaybeScheduler
         trigger-key          :- :string]
  (some-> scheduler (.getTrigger (triggers/key trigger-key)) .getNextFireTime))

(def ^:private schedule-lock
  "The lock that makes reading and replacing a job's pending trigger one step for this instance."
  (Object.))

(mu/defn schedule-run! :- :any
  "Schedule a run of `job` `delay-in-seconds` from now on `scheduler`, leaving a run already pending before then in
  place, or a second from now when that pending run is past due, since Quartz can leave a trigger past due for
  minutes."
  [scheduler                                        :- MaybeScheduler
   {:keys [job-type job-key trigger-key job-name]} :- Job
   delay-in-seconds                                 :- ms/IntGreaterThanOrEqualToZero]
  (locking schedule-lock
    (let [now      (t/instant)
          start-at (t/+ now (t/duration delay-in-seconds :seconds))
          pending  (some-> (next-fire-time scheduler trigger-key) .toInstant)]
      (when-not (and pending (t/after? pending now) (not (t/after? pending start-at)))
        (let [start-at (Date/from (if (or (nil? pending) (t/after? pending start-at))
                                    start-at
                                    (t/+ now (t/duration 1 :seconds))))
              trigger  (triggers/build
                        (triggers/with-identity (triggers/key trigger-key))
                        (triggers/for-job job-key)
                        (triggers/start-at start-at))
              job      (jobs/build (jobs/of-type job-type) (jobs/with-identity job-key))]
          (log/debug "Scheduling next run of job" job-name "at" start-at)
          (task/schedule-task! scheduler job trigger))))))

(mu/defn run-and-reschedule! :- :any
  "Run a batch of `job` unless a batch size that isn't positive disables it, then schedule its next run when the batch
  asks for one, and after [[next-run-delay]] when it throws, before rethrowing, so a failure doesn't stop it until the
  next write."
  [scheduler                                     :- MaybeScheduler
   {:keys [job-name batch-size] :as job} :- Job]
  (if (pos? (batch-size))
    (try
      (if-some [delay-in-seconds (run-batch-locked! job {})]
        (schedule-run! scheduler job delay-in-seconds)
        (log/debug "Job" job-name "has nothing more to do, stopping."))
      (catch Throwable e
        (schedule-run! scheduler job (next-run-delay job))
        (throw e)))
    (log/debug "Job" job-name "has a batch size that isn't positive, stopping.")))

(mu/defn enabled? :- :boolean
  "Whether `job` runs, which a batch size that isn't positive prevents."
  [{:keys [batch-size]} :- Job]
  (pos? (batch-size)))

(mr/def ::batch-outcome
  "A batch run in place: took entities (`:worked`), found none (`:idle`), or the batch size isn't positive
  (`:disabled`)."
  [:enum :worked :idle :disabled])

(mu/defn run-batch-in-place! :- ::batch-outcome
  "Run a batch of `job` with `opts` now on [[deps.settings/dependency-job-threads]] threads, under the lock its
  scheduled runs take."
  [job  :- Job
   opts :- ::dependencies.schema/job-opts]
  (if (enabled? job)
    ;; a caller's metadata provider cache would still hold entities as they were before an earlier batch rewrote them
    (if (some? (lib-be/with-existing-metadata-provider-cache nil
                 (run-batch-locked! job (merge {:threads (deps.settings/dependency-job-threads)} opts))))
      :worked
      :idle)
    :disabled))

(def ^:private drain-millis
  "How long [[drain!]] runs the jobs at most, an hour, so writes made all the while can't hold its caller forever."
  (* 60 60 1000))

(mu/defn drain! :- [:enum :drained :disabled :limited]
  "Run batches of the jobs in place, a batch of each of `run-batches`, their `run-batch-in-place!` fns, in turn, until
  each in a row finds nothing to do, so neither work one leaves for a later one nor a write made meanwhile is left
  pending, until one is disabled, or until [[drain-millis]] passed."
  [run-batches :- [:sequential [:fn {:error/message "a function"} ifn?]]]
  (let [deadline (u/deadline-in drain-millis)]
    (loop [job 0, idle 0]
      (cond
        (= idle (count run-batches))  :drained
        (u/deadline-passed? deadline) :limited
        :else (case ((nth run-batches job))
                :worked   (recur job 0)
                :idle     (recur (rem (inc job) (count run-batches)) (inc idle))
                :disabled :disabled)))))

(mu/defn keep-in-parallel :- [:sequential :any]
  "The non-nil values of `f` over `xs`, in order, on up to `threads` threads in the caller's bindings, or serially in a
  transaction. Once a call throws, no further call starts, and the first failure in order is thrown once no call
  runs."
  [threads :- ms/PositiveInt
   f       :- ifn?
   xs      :- [:maybe [:sequential [:fn {:error/message "a value"} some?]]]]
  (let [pool-size (min threads (count xs))]
    (if (or (< pool-size 2) (mdb/in-transaction?))
      (into [] (keep f) xs)
      (let [pool    (cp/threadpool pool-size {:name "dependency-job"})
            stopped (atom false)]
        (try
          (into [] (keep identity) (cp/pmap pool
                                            (fn [x]
                                              (when-not @stopped
                                                (try
                                                  (f x)
                                                  (catch Throwable e
                                                    (reset! stopped true)
                                                    (throw e)))))
                                            xs))
          (finally
            (cp/shutdown pool)
            ;; a call outliving the batch would overlap the next batch of its job
            (.awaitTermination ^ExecutorService pool Long/MAX_VALUE TimeUnit/NANOSECONDS)))))))

(mu/defn trigger-run! :- :any
  "Schedule a run of `job` a second from now, unless a batch size that isn't positive disables it."
  [{:keys [batch-size] :as job} :- Job]
  (when (pos? (batch-size))
    (schedule-run! (task/scheduler) job 1)))

(mu/defn init-job! :- :any
  "Schedule the first run of `job` after startup, at a random time within its variance, unless a batch size that isn't
  positive disables it."
  [{:keys [batch-size variance-minutes job-name] :as job} :- Job]
  (if (pos? (batch-size))
    (schedule-run! (task/scheduler) job (rand-int (.toSeconds (t/duration (variance-minutes) :minutes))))
    (log/info "The batch size of job" job-name "is not positive; the job is disabled")))

(mu/defn throw-unless-app-db-reachable! :- :nil
  "Rethrow `e` while the app DB is unreachable, so that the failure counts against no entity."
  [e :- (ms/InstanceOfClass Throwable)]
  (when-not (dependencies.db/app-db-reachable?)
    (throw e)))

(mu/defn readable-entities :- [:sequential [:map [:id ::deps.dependency-types/entity-id]]]
  "The entities that `read-entities` returns for `ids`, read one id at a time when reading them together fails, calling
  `on-unreadable` with the id and exception of each id whose read fails, calling `on-missing` with the set of the other
  ids that no entity was returned for, those of deleted entities, and rethrowing a failure while the app DB is
  unreachable."
  [read-entities :- [:fn {:error/message "a function"} ifn?]
   ids           :- [:set ::deps.dependency-types/entity-id]
   on-unreadable :- [:fn {:error/message "a function"} ifn?]
   on-missing    :- [:fn {:error/message "a function"} ifn?]]
  (let [unreadable (volatile! #{})
        entities   (try
                     (vec (read-entities ids))
                     (catch Exception e
                       (throw-unless-app-db-reachable! e)
                       (log/warnf "Reading %s entities together failed, reading each on its own: %s"
                                  (count ids) (ex-message e))
                       (into []
                             (mapcat (fn [id]
                                       (try
                                         (vec (read-entities #{id}))
                                         (catch Exception e
                                           (throw-unless-app-db-reachable! e)
                                           (vswap! unreadable conj id)
                                           (on-unreadable id e)
                                           nil))))
                             ids)))
        missing    (set/difference ids (set (map :id entities)) @unreadable)]
    (when (seq missing)
      (on-missing missing))
    entities))
