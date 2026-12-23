(ns metabase.search.deadline
  "Cooperative deadlines for synchronous search rebuilds. No worker is detached or forcibly terminated."
  (:require
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.core :as mdb]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.search.settings :as search.settings]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [toucan2.jdbc.options :as jdbc.options])
  (:import
   (java.util.concurrent ScheduledFuture ScheduledThreadPoolExecutor TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private observation-grace-ms
  "Delay after a deadline before reporting a worker that has not exited."
  30000)

;; A rebuild run's dynamic extent, like `metabase.search.lease/*lease-context*`: lease and index code reached from
;; anywhere inside the run check its deadline without the run being passed down every call path.
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *run-context*
  "The current run, or nil outside a rebuild.
  Its `:state` atom goes from `:running` to `:timed-out` or `:committed`, and to `:exited` once its worker is done.
  Its `:deadline` is nil when rebuilds have no time limit."
  nil)

(def ^:private active-runs
  (system/mutable-component-handle ::active-runs (constantly #{})))

(def ^:private scheduler
  (system/mutable-component-handle ::scheduler (constantly nil)))

(defn- start-scheduler []
  (doto (ScheduledThreadPoolExecutor. 1 (u/thread-factory "search-reindex-deadline"))
    (.setRemoveOnCancelPolicy true)))

(defn- stop-scheduler! [^ScheduledThreadPoolExecutor executor]
  (.shutdownNow executor))

(defn- count-event! [identity event]
  (try
    (analytics/inc! :metabase-search/reindex-lease-events {:engine (:engine identity), :event event})
    (catch Exception e
      (log/warnf "Failed to publish search deadline event: %s" (ex-message e)))))

(defn- report! [{:keys [identity run-id]} event]
  (log/errorf "Search rebuild %s: %s (%s). %s"
              run-id (name event) identity
              (case event
                :timeout      (str "It reached its time limit. If rebuilds need longer on this instance, raise"
                                   " MB_SEARCH_REINDEX_TIMEOUT_MINUTES.")
                :worker-stuck "It has not stopped. If it remains stuck, restart this process."))
  (count-event! identity event))

(defn- interrupt-worker?
  "Whether to interrupt a worker at its deadline.
  Interrupting a thread that is reading an embedded H2 database can close the file for every connection."
  []
  (not= :h2 (mdb/db-type)))

(defn- expire! [{:keys [state worker] :as context}]
  (when (locking state
          (when (compare-and-set! state :running :timed-out)
            ;; Finishing takes this same lock, so the timer cannot interrupt a reused scheduler thread.
            (when (interrupt-worker?)
              (.interrupt ^Thread worker))
            true))
    (report! context :timeout)))

(defn- past-deadline? [{:keys [deadline]}]
  ;; A nil deadline counts as passed for `u/deadline-passed?`.
  (and (some? deadline) (u/deadline-passed? deadline)))

(defn- exceeded-ex [{:keys [run-id]} cause]
  (ex-info "Search rebuild deadline exceeded" {:run-id run-id, :type ::exceeded} cause))

(defn timed-out?
  "Return whether the current rebuild has timed out, or nil outside a rebuild.
  Record expiry for a running rebuild even if its timer has yet to run."
  []
  (when-let [{:keys [state] :as context} *run-context*]
    (when (past-deadline? context)
      (expire! context))
    (= :timed-out @state)))

(defn check!
  "Refuse further work after the current run's deadline."
  []
  (when (timed-out?)
    (throw (exceeded-ex *run-context* nil))))

(defn clear-timeout-interrupt!
  "Clear the interrupt that the deadline sent to the current thread, if the current rebuild has timed out.
  The rebuild remains timed out."
  []
  (when (and (= :timed-out (some-> *run-context* :state deref))
             (interrupt-worker?))
    (Thread/interrupted)))

(defn committed!
  "Record that the current run has committed its result, so its deadline no longer applies to the cleanup after it.
  A deadline that passed after the commit only clears the interrupt it sent. Does nothing outside a rebuild."
  []
  (when-let [{:keys [state]} *run-context*]
    (locking state
      (clear-timeout-interrupt!)
      (reset! state :committed))))

(defn- schedule! [delay-ms f]
  (let [^ScheduledThreadPoolExecutor executor (system/ensure-started! scheduler start-scheduler stop-scheduler!)]
    (.schedule executor ^Runnable f (long delay-ms) TimeUnit/MILLISECONDS)))

(defn- schedule-timers!
  "Schedule the timeout of a run, and the report of a worker that is still running a while after it.
  Returns the scheduled tasks."
  [{:keys [state] :as context} timeout-ms]
  [(schedule! timeout-ms (bound-fn [] (expire! context)))
   (schedule! (+ timeout-ms observation-grace-ms)
              (bound-fn []
                (when (= :timed-out @state)
                  (report! context :worker-stuck))))])

(defn- limit-statement-timeout
  "Limit the query timeout in the JDBC `options` to `timeout-ms`, keeping a shorter one."
  [options timeout-ms]
  (update options :timeout #(cond-> (quot timeout-ms 1000) (pos-int? %) (min %))))

(defn- run-with-deadline [identity thunk]
  (let [timeout-ms (u/minutes->ms (search.settings/search-reindex-timeout-minutes))
        limited?   (pos? timeout-ms)
        state      (atom :running)
        context    {:deadline (when limited? (u/deadline-in timeout-ms))
                    :identity identity
                    :run-id   (str (random-uuid))
                    :state    state
                    :worker   (Thread/currentThread)}
        tasks      (volatile! nil)]
    (binding [*run-context*          context
              ;; The timer and the deadline checks enforce the time left. A statement gets the whole limit, since a
              ;; healthy source scan can need most of it.
              jdbc.options/*options* (cond-> jdbc.options/*options* limited? (limit-statement-timeout timeout-ms))]
      (try
        (when limited?
          (vreset! tasks (schedule-timers! context timeout-ms)))
        (let [result (thunk)]
          (locking state
            (check!)
            (when (and (= :committed @state) (past-deadline? context))
              (log/warnf "Search rebuild %s finished its cleanup after its deadline" (:run-id context)))
            (reset! state :exited))
          result)
        (catch Throwable e
          (throw (if (and (timed-out?) (not= ::exceeded (:type (ex-data e))))
                   (exceeded-ex context e)
                   e)))
        (finally
          (locking state
            (clear-timeout-interrupt!)
            (reset! state :exited))
          (doseq [^ScheduledFuture task @tasks]
            (when task (.cancel task false))))))))

(defn do-with-run
  "Run `thunk` synchronously with a deadline and return its result.
  Return `{:acquired? false}` if this process is already running a rebuild with the same `identity`.
  That is a map with at least an `:engine`.
  The local slot stays occupied until `thunk` returns or throws, including any cleanup it performs."
  [identity thunk]
  (if (mc/with-slot-lock active-runs
        (when-not (contains? @active-runs identity)
          (mc/swap! active-runs conj identity)
          true))
    (try
      (run-with-deadline identity thunk)
      (finally
        (mc/swap! active-runs disj identity)))
    (do
      ;; The run is refused before it tries the lease, which counts contention with other processes.
      (count-event! identity :busy)
      {:acquired? false})))
