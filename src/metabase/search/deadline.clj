(ns metabase.search.deadline
  "Cooperative deadlines for synchronous search rebuilds. No worker is detached or forcibly terminated."
  (:require
   [metabase.analytics-interface.core :as analytics]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.search.schema :as search.schema]
   [metabase.search.settings :as search.settings]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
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
  "The current run's identity, monotonic deadline, worker, and terminal state; nil outside a rebuild."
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

(defn- report! [{:keys [identity run-id]} event]
  (log/errorf "Search rebuild %s: %s (%s). If it remains stuck, restart this process and verify scheduling resumes."
              run-id (name event) identity)
  (try
    (analytics/inc! :metabase-search/reindex-lease-events {:engine (:engine identity), :event event})
    (catch Exception e
      (log/warnf "Failed to publish search deadline event: %s" (ex-message e)))))

(defn- expire! [{:keys [state worker] :as context}]
  (when (locking state
          (when (= :running (:status @state))
            (swap! state assoc :status :timed-out)
            ;; Finishing takes this same lock, so the timer cannot interrupt a reused scheduler thread.
            (.interrupt ^Thread worker)
            true))
    (report! context :timeout)))

(defn timed-out?
  "Return whether the current rebuild has timed out, or nil outside a rebuild.
  Record expiry for a running rebuild even if its timer has yet to run."
  []
  (when-let [{:keys [started-ns state timeout-ns] :as context} *run-context*]
    (when (and (pos? timeout-ns) (>= (- (System/nanoTime) started-ns) timeout-ns))
      (expire! context))
    (= :timed-out (:status @state))))

(defn check!
  "Refuse further work after the current run's deadline."
  []
  (when (timed-out?)
    (throw (ex-info "Search rebuild deadline exceeded"
                    {:run-id (:run-id *run-context*), :type ::exceeded}))))

(defn committed!
  "Record that the current run has committed its result, so its deadline no longer applies to the cleanup after it.
  A deadline that passed after the commit only clears the interrupt it sent. Does nothing outside a rebuild."
  []
  (when-let [{:keys [state]} *run-context*]
    (locking state
      (when (#{:running :timed-out} (:status @state))
        (when (= :timed-out (:status @state))
          (Thread/interrupted))
        (swap! state assoc :status :committed)))))

(defn clear-timeout-interrupt!
  "Clear the current thread's interrupt flag during cleanup of a timed-out rebuild.
  The rebuild remains timed out."
  []
  (when (= :timed-out (some-> *run-context* :state deref :status))
    (Thread/interrupted)))

(defn- schedule! [delay-ms f]
  (let [^ScheduledThreadPoolExecutor executor (system/ensure-started! scheduler start-scheduler stop-scheduler!)]
    (.schedule executor ^Runnable f (long delay-ms) TimeUnit/MILLISECONDS)))

(mu/defn- run-context :- ::search.schema/deadline-context
  [identity :- ::search.schema/deadline-identity, timeout-ms :- :int]
  {:identity   identity
   :run-id     (str (random-uuid))
   :started-ns (System/nanoTime)
   :state      (atom {:exited? false, :status :running})
   :timeout-ns (* 1000000 timeout-ms)
   :worker     (Thread/currentThread)})

(defn- run-with-deadline [identity thunk]
  (let [timeout-ms (* 60000 (long (search.settings/search-reindex-timeout-minutes)))
        context    (run-context identity timeout-ms)
        state      (:state context)
        tasks      (volatile! [])
        statement-timeout (:timeout jdbc.options/*options*)]
    (binding [*run-context* context
              ;; The timer and guarded boundaries enforce the remaining run budget. JDBC gets a finite cap
              ;; derived from that budget, not an unrelated one-minute limit on a healthy source scan.
              jdbc.options/*options* (if (pos? timeout-ms)
                                       (assoc jdbc.options/*options* :timeout
                                              (if (and statement-timeout (pos? statement-timeout))
                                                (min (quot timeout-ms 1000) statement-timeout)
                                                (quot timeout-ms 1000)))
                                       jdbc.options/*options*)]
      (try
        (when (pos? timeout-ms)
          (vswap! tasks conj (schedule! timeout-ms (bound-fn [] (expire! context))))
          (vswap! tasks conj
                  (schedule! (+ timeout-ms observation-grace-ms)
                             (bound-fn []
                               (when (and (= :timed-out (:status @state)) (not (:exited? @state)))
                                 (report! context :worker-stuck))))))
        (let [result (thunk)]
          (locking state
            (check!)
            (when (and (= :committed (:status @state))
                       (pos? timeout-ms)
                       (>= (- (System/nanoTime) (:started-ns context)) (:timeout-ns context)))
              (log/warnf "Search rebuild %s finished its cleanup after its deadline" (:run-id context)))
            (swap! state assoc :status :finished))
          result)
        (catch Throwable e
          (if (timed-out?)
            (throw (ex-info "Search rebuild deadline exceeded"
                            {:run-id (:run-id context), :type ::exceeded}
                            e))
            (throw e)))
        (finally
          (locking state
            (swap! state #(assoc % :exited? true :status (if (#{:running :committed} (:status %)) :finished (:status %))))
            (when (= :timed-out (:status @state))
              (Thread/interrupted)))
          (doseq [^ScheduledFuture task @tasks]
            (when task (.cancel task false))))))))

(defn do-with-run
  "Run `thunk` synchronously with a deadline and return its result.
  Return `{:acquired? false}` if this process is already running a rebuild for the same application database and engine.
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
    {:acquired? false}))
