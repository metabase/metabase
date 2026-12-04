(ns metabase-enterprise.search.semantic.embedding-health
  "Embedding-service liveness and circuit recovery shared by semantic search and entity retrieval."
  (:require
   [clojure.core.memoize :as memoize]
   [metabase-enterprise.search.semantic.embedding :as embedding]
   [metabase.util.log :as log])
  (:import
   (java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit)))

(set! *warn-on-reflection* true)

(defn- probe-embedding-service
  []
  (try
    ;; This liveness signal must not mutate the breaker; recovery trials are scheduled separately below.
    (binding [embedding/*bypass-circuit-breaker* true]
      (embedding/get-embedding (embedding/get-configured-model)
                               "health check"
                               {:type :query, :record-tokens? false, :snowplow? false}))
    {:reachable? true, :error nil}
    (catch InterruptedException e
      (throw e))
    (catch Exception e
      (log/debugf "Embedding service health probe failed: %s" (ex-message e))
      {:reachable? false, :error (ex-message e)})))

(def ^:private embedding-service-reachable?*
  (memoize/ttl probe-embedding-service :ttl/threshold (* 60 1000)))

(defn embedding-service-reachable?
  "Probe the configured embedding service. Results are shared for a 60-second window."
  []
  (embedding-service-reachable?*))

(declare request-circuit-recovery!)

(defn embedding-problem
  "Return an embedding-service problem, or nil when the service and circuit are ready.
  A reachable probe schedules circuit recovery when an idle workload has not supplied trial calls."
  []
  (let [{:keys [reachable? error]} (embedding-service-reachable?)]
    (cond
      (not reachable?)
      (str "embedding service unreachable: " error)

      (embedding/embedder-circuit-untrusted?)
      (do
        (request-circuit-recovery!)
        "embedder circuit open (probe reachable; breaker still guarding calls)"))))

(def ^:private base-recovery-delay-ms
  "Delay before the first recovery trial, matching the breaker's open delay so the trial finds it half-open."
  30000)

(def ^:private max-recovery-delay-ms
  "Longest delay between recovery trials."
  (* 30 60 1000))

(defn- recovery-delay-ms
  "Delay before the next recovery trial: the base delay, doubled for each consecutive failed recovery, up to the
  maximum.
  Some failures never clear on their own, such as an instance token that lacks the feature the embedding service
  requires, so retrying at a fixed rate would probe the service every 30 seconds indefinitely."
  [failures]
  (min max-recovery-delay-ms
       (* base-recovery-delay-ms (bit-shift-left 1 (min failures 16)))))

(defonce ^:private ^ScheduledExecutorService recovery-scheduler
  (Executors/newSingleThreadScheduledExecutor
   (reify ThreadFactory
     (newThread [_ runnable]
       (doto (Thread. runnable "embedding-circuit-recovery")
         (.setDaemon true))))))

(def ^:private initial-recovery-state
  {:claim nil, :last-start-ns nil, :delay-ms base-recovery-delay-ms, :failures 0})

(defonce ^{:private true
           :doc "Recovery bookkeeping. `:claim` is the pending trial's token, held from scheduling until the trial
  finishes, so other requests can't add trials meanwhile; a trial whose token is no longer the claim is stale and does
  nothing. `:delay-ms` is the claimed trial's delay, which is also the cooldown before the next claim, and `:failures`
  counts consecutive trials that left the breaker untrusted."}
  recovery-state
  (atom initial-recovery-state))

(defn- claim-recovery!
  "Claim the next recovery trial, returning `[token delay-ms]`, or nil when a trial is pending or the cooldown since
  the last one hasn't passed."
  [now-ns]
  (loop []
    (let [{:keys [claim last-start-ns delay-ms failures] :as state} @recovery-state]
      (cond
        claim nil
        (and last-start-ns (< (- now-ns last-start-ns) (* delay-ms 1000000))) nil
        :else (let [token         (Object.)
                    next-delay-ms (recovery-delay-ms failures)]
                (if (compare-and-set! recovery-state state
                                      (assoc state :claim token, :last-start-ns now-ns, :delay-ms next-delay-ms))
                  [token next-delay-ms]
                  (recur)))))))

(defn- release-claim!
  "Update recovery state and release the claim if `token` still holds it. Returns whether it did."
  [token update-state]
  (let [[before] (swap-vals! recovery-state
                             (fn [state]
                               (if (identical? token (:claim state))
                                 (assoc (update-state state) :claim nil)
                                 state)))]
    (identical? token (:claim before))))

(defn- run-recovery-probe! []
  (embedding/get-embedding (embedding/get-configured-model)
                           "health check"
                           {:type :query, :record-tokens? false, :snowplow? false}))

(defn- run-recovery-trial!
  "Probe through the breaker until it trusts the embedder again, or give up on the first failure."
  []
  (try
    ;; More than the current two-success threshold keeps this correct if that threshold is raised modestly.
    (loop [remaining 4]
      (when (and (pos? remaining) (embedding/embedder-circuit-untrusted?))
        (run-recovery-probe!)
        (recur (dec remaining))))
    (catch InterruptedException e
      (throw e))
    (catch Exception e
      (log/debugf "Embedding service circuit recovery probe failed: %s" (ex-message e)))))

(defn- recover-circuit!
  "Run the recovery trial claimed by `token`. A trial whose claim a breaker close has reset is stale: it neither
  probes nor touches the state of a trial a later outage claimed."
  [token]
  (when (identical? token (:claim @recovery-state))
    (let [untrusted? (try
                       (run-recovery-trial!)
                       (embedding/embedder-circuit-untrusted?)
                       (catch Throwable e
                         (release-claim! token identity)
                         (throw e)))]
      ;; Disabling the breaker or switching to a healthy endpoint can end recovery without a close event.
      (when (release-claim! token (if untrusted?
                                    #(update % :failures inc)
                                    (constantly initial-recovery-state)))
        ;; Check again in case the breaker opened while the trial still held the claim.
        (request-circuit-recovery!)))))

(defn- schedule-recovery! [f delay-ms]
  (.schedule recovery-scheduler ^Runnable f (long delay-ms) TimeUnit/MILLISECONDS))

(defn request-circuit-recovery!
  "Schedule a throttled breaker-controlled probe for the configured semantic-search embedder, after the breaker's
  open delay at first and backing off while recoveries keep failing. Semantic search and library retrieval share
  this embedder. Returns promptly."
  []
  (when-let [[token delay-ms] (and (embedding/embedder-circuit-untrusted?)
                                   (claim-recovery! (System/nanoTime)))]
    (try
      (schedule-recovery! #(recover-circuit! token) delay-ms)
      (catch Exception e
        (release-claim! token identity)
        (log/errorf "Failed to schedule embedding service circuit recovery: %s" (ex-message e)))))
  nil)

(defn- clear-probe-cache-on-recovery! [state]
  (when (= :closed state)
    (memoize/memo-clear! embedding-service-reachable?*)))

(defn- reset-recovery-on-close!
  "When the configured embedder's breaker closes, start recovery afresh: drop the backoff, the cooldown and any
  pending trial's claim, so a later outage schedules its own trial at the base delay instead of waiting out this
  one's. Every endpoint's breaker runs this hook, and recovery serves only the configured one, so a close
  elsewhere, while the configured breaker is still untrusted, leaves its pending trial alone."
  [state]
  (when (and (= :closed state) (not (embedding/embedder-circuit-untrusted?)))
    (reset! recovery-state initial-recovery-state)))

(defn- request-recovery-on-open! [state]
  (when (= :open state)
    (request-circuit-recovery!)))

;; Register the shared cache hook before either consumer registers its health-row hook.
(swap! embedding/embedder-circuit-state-change-hooks conj #'clear-probe-cache-on-recovery!)
(swap! embedding/embedder-circuit-state-change-hooks conj #'reset-recovery-on-close!)
(swap! embedding/embedder-circuit-state-change-hooks conj #'request-recovery-on-open!)
