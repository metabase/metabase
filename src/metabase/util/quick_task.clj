(ns metabase.util.quick-task
  "Namespace with helpers for quick tasks. Intended for quick, one-off tasks like re-syncing a table,
  fingerprinting a field, etc."
  (:require
   [metabase.classloader.core :as classloader]
   [metabase.config.core :as config]
   [metabase.util :as u]
   [metabase.util.log :as log])
  (:import
   (java.util.concurrent Callable Executors ExecutorService Future FutureTask ThreadFactory ThreadPoolExecutor TimeUnit
                         TimeoutException)))

(set! *warn-on-reflection* true)

(defonce ^:private thread-factory
  ;; loads the classloader in `newThread` and is called directly below, which u/thread-factory doesn't cover
  #_{:clj-kondo/ignore [:metabase/discourage-thread-factory]}
  (reify ThreadFactory
    (newThread [_ r]
      ;; Ensure that the classloader is in the current thread context so it gets passed on.
      (classloader/the-classloader)
      (doto (Thread. r)
        (.setName "table sync worker")
        (.setDaemon true)))))

(defonce ^:private executor
  (delay (Executors/newFixedThreadPool 1 ^ThreadFactory thread-factory)))

(defn task-timeout-ms
  "Returns the task timeout in milliseconds. Reads from the `MB_QUICK_TASK_TIMEOUT_MINUTES` env var,
   defaulting to 120 minutes (2 hours)."
  []
  (u/minutes->ms (or (config/config-int :mb-quick-task-timeout-minutes) 120)))

(defonce ^:private submission-wrappers
  (atom []))

(defn register-submission-wrapper!
  "Have `wrap`, a function of a thunk that it calls, run around the submission of every task under the key `k`, the
  first registered outermost, so that a task conveys the bindings of the submitting thread as `wrap` leaves them."
  [k wrap]
  (swap! submission-wrappers
         (fn [wrappers]
           (if-let [i (first (keep-indexed (fn [i [k' _]] (when (= k k') i)) wrappers))]
             (assoc wrappers i [k wrap])
             (conj wrappers [k wrap]))))
  nil)

(defn- run-on-named-thread-with-timeout!
  "Run `f` as [[run-with-timeout!]] does, on a thread named `thread-name`, or with the name of [[thread-factory]] when
  it is nil."
  [f timeout-ms thread-name]
  (let [timeout-ms (long timeout-ms)
        fut        (FutureTask. ^Callable (bound-fn* f))
        t          (.newThread ^ThreadFactory thread-factory ^Runnable fut)]
    (some->> thread-name (.setName t))
    (.start t)
    (try
      (.get fut timeout-ms TimeUnit/MILLISECONDS)
      (catch TimeoutException _
        (log/warnf "Task exceeded timeout of %d ms, interrupting it" timeout-ms)
        (.cancel fut true)
        nil)
      (catch InterruptedException _
        ;; The task runs on a thread of its own, which the interrupt of this one does not stop.
        (.cancel fut true)
        (.interrupt (Thread/currentThread)))
      (catch Exception e
        (log/warnf "Task threw exception: %s" (ex-message e))))))

(defn run-with-timeout!
  "Run `f` on a thread of its own and return its result, or log a warning and return nil when `f` throws or runs longer
  than `timeout-ms`, by default [[task-timeout-ms]], in which case its thread is interrupted and not waited for."
  ([f]
   (run-with-timeout! f (task-timeout-ms)))
  ([f timeout-ms]
   (run-on-named-thread-with-timeout! f timeout-ms nil)))

(defn- submit-now!
  ^Future [^ExecutorService executor-service timeout-ms ^Callable f]
  (let [task (bound-fn* f)]
    ;; The task runs on a thread named after the executor's, so that logs and thread dumps name the caller's work.
    (.submit executor-service ^Callable (fn []
                                          (run-on-named-thread-with-timeout!
                                           task timeout-ms (.getName (Thread/currentThread)))))))

(defn submit-task-on!
  "Submit a task to `executor-service`, for a caller whose tasks should not queue behind those of [[submit-task!]].
  Each task is run on a separate thread, named as the executor's threads are, with a timeout controlled by the
  `MB_QUICK_TASK_TIMEOUT_MINUTES` env var (default 120 minutes).
  If a task exceeds the timeout, it is cancelled and the executor moves on to the next queued task.
  This prevents a single stuck task from blocking all subsequent tasks.
  The task conveys the bindings of the submitting thread as the [[register-submission-wrapper!]] wrappers leave them,
  so a task submitted inside a transaction of the app DB runs outside it, on a connection of its own.
  `:timeout-ms` in `opts` replaces that timeout.
  Returns the `Future` of the task."
  (^Future [executor-service f]
   (submit-task-on! executor-service nil f))
  (^Future [^ExecutorService executor-service {:keys [timeout-ms]} ^Callable f]
   {:pre [(some? f)]}
   (let [result (volatile! nil)
         submit (fn [] (vreset! result (submit-now! executor-service (or timeout-ms (task-timeout-ms)) f)))]
     ((reduce (fn [thunk [_k wrap]] #(wrap thunk)) submit (rseq @submission-wrappers)))
     @result)))

(defn submit-task!
  "Submit a task to the single thread executor, as [[submit-task-on!]] does to another.
  Returns the `Future` of the task."
  ^Future [^Callable f]
  (submit-task-on! @executor f))

(defn await-idle
  "Wait up to `timeout-ms` for every task of [[submit-task!]] to finish, with the tasks that those submit, and return
  whether they did. Does not cover the executors that callers pass to [[submit-task-on!]]."
  [timeout-ms]
  (let [timer (u/start-timer)]
    (loop []
      (if-not (realized? executor)
        true
        (let [^ThreadPoolExecutor pool @executor
              ;; it runs on the pool's only thread, so an empty queue then means that no task is left
              idle? (.submit pool ^Callable #(.isEmpty (.getQueue pool)))
              left  (- (long timeout-ms) (long (u/since-ms timer)))
              state (try
                      (.get idle? (max 0 left) TimeUnit/MILLISECONDS)
                      (catch TimeoutException _
                        (.cancel idle? false)
                        ::timed-out))]
          (cond
            (= ::timed-out state) false
            state                 true
            :else                 (recur)))))))
