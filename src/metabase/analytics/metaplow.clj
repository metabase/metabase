(ns metabase.analytics.metaplow
  "Sends analytics events to a Metaplow (Umami-compatible) collector.

  `track-event!` builds a payload, offers it onto a bounded send queue, and returns. A single virtual pump thread
  drains the queue and dispatches up to `worker-count` one-shot virtual threads at once to POST each event to the
  collector's `/api/send` endpoint. The HTTP connection pool is sized to match the worker count so workers never
  contend for slots.

  Delivery is bounded per event by [[retry-policy]] and across events by [[breaker]]. Failed sends log at debug only;
  the `:metabase-metaplow/errors` counter, labelled by `:stage`, is the operational signal. The breaker's state
  changes log at warn and info, at most about once a minute.

  Emission is gated by [[metabase.analytics.settings/metaplow-tracking-enabled]]. The public entry point used by the
  rest of the codebase is [[metabase.analytics.event/track-event!]], which fans out to both Snowplow and Metaplow."
  (:require
   [clj-http.client :as http]
   [clj-http.conn-mgr :as conn-mgr]
   [diehard.circuit-breaker :as dh.cb]
   [diehard.core :as dh]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.prometheus :as prometheus]
   [metabase.analytics.settings :as analytics.settings]
   [metabase.analytics.snowplow :as snowplow]
   [metabase.global-system.system :as system]
   [metabase.premium-features.core :as premium-features]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.util.match :as match]
   [metabase.util.retry :as retry]
   [metabase.version.core :as version])
  (:import
   (dev.failsafe CircuitBreakerOpenException)
   (java.util ArrayList)
   (java.util.concurrent
    BlockingQueue
    ExecutorService
    Executors
    LinkedBlockingQueue
    RejectedExecutionException
    Semaphore
    TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private website-id
  "Same constant the frontend tracker uses; see frontend/src/metabase/utils/metaplow.ts."
  "23eefa30-4c4f-490e-aa4f-084cd23b1561")

(def ^:private anonymized-hostname
  "Hostname sent on every event. Matches the FE constant in frontend/src/metabase/utils/metaplow.ts."
  "anonymous.metabase.com")

(def ^:private payload-tag
  "Tag identifying the event source. Matches the FE constant in frontend/src/metabase/utils/metaplow.ts."
  "metabase-instance")

(def ^:private queue-size 10000)
(def ^:private no-retry-status-codes #{400 401 403 410 422})

;; `worker-count` drives both the number of concurrent workers draining the queue AND the size of the HTTP connection
;; pool. Keep them coupled: if the pool is smaller than the worker count, workers contend for connection slots and
;; the parallelism is silently capped at the pool size.
(def ^:private worker-count 50)

(defn- normalize-kw
  [kw]
  (name (u/->snake_case_en kw)))

(defn- snake-case-payload
  "Convert any keyword in a payload (keys or values, at any depth) to a snake_case string."
  [m]
  (match/replace-all m
    #'keyword? (normalize-kw &match)))

(defn- event-name+data
  "Returns `[event-name event-data]` for a given Snowplow-style schema kw and payload. Schemas with an `:event`
  discriminator become `\"<schema>.<event>\"`; schemas without one become `\"<schema>\"`."
  [schema data]
  (let [schema-name (normalize-kw schema)
        data*       (snake-case-payload data)]
    (if-let [event (get data* "event")]
      [(str schema-name "." event) (dissoc data* "event")]
      [schema-name data*])))

(defn- build-payload
  [schema data]
  (let [[event-name event-data] (event-name+data schema data)
        enriched-data           (assoc event-data
                                       "version_tag" (:tag (version/version))
                                       "plan"        (or (premium-features/plan-alias) "oss"))]
    {:type    "event"
     :payload {:website  website-id
               :id       (analytics.settings/analytics-uuid)
               :hostname anonymized-hostname
               :tag      payload-tag
               :name     event-name
               :data     enriched-data}}))

(defn- send-event!
  "POST a single payload to the Metaplow `/api/send` endpoint. Returns a map with `:status` (HTTP status code, or -1
  on connection failure)."
  ([payload]
   (send-event! nil payload))
  ([connection-manager payload]
   (try
     (http/post (analytics.settings/metaplow-url)
                (cond-> {:body               (json/encode payload)
                         :content-type       :json
                         :socket-timeout     5000
                         :connection-timeout 5000
                         :throw-exceptions   false}
                  connection-manager (assoc :connection-manager connection-manager)))
     (catch Throwable e
       (when (instance? InterruptedException e)
         (.interrupt (Thread/currentThread)))
       (analytics/inc! :metabase-metaplow/errors {:stage :send-event!})
       (log/debugf "Connection failure sending Metaplow event: %s" (ex-message e))
       {:status -1}))))

(defn- delivered?
  "Truthy when the collector accepted the event, i.e. the response is a 2xx."
  [{:keys [status]}]
  (and (some? status) (<= 200 status 299)))

(defn- retryable-response?
  "Truthy when a `send-event!` response should trigger another attempt: not accepted, and not one of the no-retry
  status codes that Snowplow also gives up on (400/401/403/410/422)."
  [{:keys [status] :as response}]
  (and (some? status)
       (not (delivered? response))
       (not (contains? no-retry-status-codes status))))

(defn- failed-attempt?
  "Truthy when one attempt at [[send-event!]] counts as a failure, for both retry and circuit-breaking purposes."
  [response ex]
  ;; a no-retry status is not a failure here: the collector answered, so it is reachable, it just won't take this event
  (or (some? ex) (retryable-response? response)))

(def ^:private retry-policy
  "Bounds the delivery of one event: at most three attempts, 500ms to 2s apart, with no further attempt started more
  than 5s in.

  That bounds the retrying, not the wall clock. `:max-duration-ms` is only tested between attempts, so an event whose
  first attempt stalls out on [[send-event!]]'s connect and socket timeouts gets one attempt rather than three, and
  can hold a worker for around twice those timeouts."
  {:max-retries     2
   :backoff-ms      [500 2000]
   :max-duration-ms 5000
   :retry-if        failed-attempt?})

(def ^:private breaker-config
  "Opens after ten consecutive failed events, rejects every event for the next 60 seconds, then admits one probe and
  closes again if it succeeds. Counted in failed events, not failed attempts — see [[breaker]]."
  {:failure-threshold 10
   :delay-ms          (u/seconds->ms 60)
   :success-threshold 1
   :fail-if           failed-attempt?
   :on-open           (fn [_] (log/warn "Metaplow collector unreachable; opening circuit breaker"))
   :on-half-open      (fn [_] (log/info "Metaplow circuit breaker half-open; probing the collector"))
   :on-close          (fn [_] (log/info "Metaplow collector reachable again; closing circuit breaker"))})

(defn- new-breaker
  "A circuit breaker built from [[breaker-config]], with `overrides` merged over it."
  [overrides]
  (dh.cb/circuit-breaker (merge breaker-config overrides)))

(defonce ^:private
  ^{:doc "Process-wide circuit breaker guarding the collector, shared by every worker, so that once it is open they
         all reject immediately."}
  breaker
  (new-breaker nil))

(defn- send-event-with-retries!
  "Send one event under [[retry-policy]], guarded by [[breaker]]. Returns `:sent` when the collector accepted the
  event, `:error` when it did not, and `:rejected` when the breaker was open and nothing was sent — never nil, so
  callers can tell the three apart."
  ([payload]
   (send-event-with-retries! nil payload))
  ([connection-manager payload]
   (try
     ;; the breaker wraps the retry rather than being passed to it as Diehard's `:circuit-breaker` option, which would
     ;; compose it inside the retry and count one failure per failed attempt instead of one per failed event
     (let [response (dh/with-circuit-breaker breaker
                      (retry/with-retry retry-policy
                        (if connection-manager
                          (send-event! connection-manager payload)
                          (send-event! payload))))]
       (if (delivered? response)
         (do (analytics/inc! :metabase-metaplow/events-sent)
             :sent)
         (do (analytics/inc! :metabase-metaplow/errors {:stage :send-event-with-retries!})
             (log/debugf "Giving up on Metaplow event; last status %s" (:status response))
             :error)))
     ;; `send-event!` swallows everything and the retry returns the last response rather than throwing when it gives
     ;; up on one, so the breaker is the only thing in the body that throws
     (catch CircuitBreakerOpenException _e
       (analytics/inc! :metabase-metaplow/errors {:stage :circuit-breaker-open})
       (log/debug "Metaplow circuit breaker is open; dropping event without attempting a send")
       :rejected))))

;; The workers, started by the first event; see [[start-workers]].
(def ^:private workers-component
  (system/mutable-component-handle ::workers (constantly nil)))

(defn- dispatch-payload
  "Hand `payload` to a fresh virtual thread on `executor`, releasing `permits` when done."
  [{:keys [^Semaphore permits ^ExecutorService executor send!]} payload]
  (try
    (.execute executor
              ^Runnable (fn []
                          (try
                            (send! payload)
                            (catch InterruptedException _)
                            (catch Throwable e
                              (analytics/inc! :metabase-metaplow/errors {:stage :worker})
                              (log/debug e "Unexpected error sending Metaplow event"))
                            (finally
                              (.release permits)))))
    (catch RejectedExecutionException _
      (.release permits))))

(defn- pump-loop
  "Drain `queue` on a single virtual thread, taking each payload and acquiring a permit before dispatching so at most
  `worker-count` senders run at once."
  [{:keys [^BlockingQueue queue ^Semaphore permits ^ExecutorService executor] :as workers}]
  (try
    (while (not (.isShutdown executor))
      (let [payload (.take queue)]
        (.acquire permits)
        (if (.isShutdown executor)
          (.release permits)
          (dispatch-payload workers payload))))
    (catch InterruptedException _)))

(defn- start-workers
  "Workers that call `send!` on each payload [[offer]]ed to them, up to `worker-count` at once. Payloads wait in a
  queue of `capacity` while every worker slot is busy, and are dropped when it is full. Each send runs on its own
  virtual thread rather than pooling virtual threads."
  ([send!]
   (start-workers send! {}))
  ([send! {:keys [capacity worker-count]
           :or   {capacity     queue-size
                  worker-count worker-count}}]
   ;; One virtual pump thread bridges the bounded queue to one-shot virtual threads gated by `permits`: waiting
   ;; payloads stay as data in `queue` instead of parked virtual threads, and virtual threads are never reused.
   (let [state {:send!        send!
                :queue        (LinkedBlockingQueue. (int capacity))
                :permits      (Semaphore. (int worker-count))
                :worker-count (int worker-count)
                :executor     (Executors/newThreadPerTaskExecutor
                               (-> (Thread/ofVirtual) (.name "metaplow-worker-" 0) .factory))}
         pump  (.start (.name (Thread/ofVirtual) "metaplow-queue-pump")
                       ^Runnable #(pump-loop state))]
     (assoc state :pump pump))))

(defn- stop-workers
  "Stop `workers`: queued payloads are dropped, running sends are interrupted, and any owned HTTP connection manager
  is shut down."
  [{:keys [^Thread pump ^BlockingQueue queue ^ExecutorService executor connection-manager]}]
  (.shutdownNow executor)
  (.interrupt pump)
  (let [dropped (.drainTo queue (ArrayList.))]
    (when (pos? dropped)
      (log/infof "Dropped %d queued Metaplow events at shutdown" dropped)))
  (.join pump 5000)
  (when-not (.awaitTermination executor 5 TimeUnit/SECONDS)
    (log/warn "The Metaplow workers did not stop within 5s."))
  (when connection-manager
    (conn-mgr/shutdown-manager connection-manager)))

(defn- offer
  "Hand `payload` to `workers`. Returns false, dropping it, when their queue is full or they are stopped."
  [{:keys [^BlockingQueue queue ^ExecutorService executor]} payload]
  (and (not (.isShutdown executor))
       (.offer queue payload)))

(defn- queue-status
  "Counts of payloads waiting and sends running; nil if the workers have not been started."
  ([]
   (some-> @workers-component queue-status))
  ([{:keys [^BlockingQueue queue ^Semaphore permits worker-count]}]
   {:queued (.size queue)
    :active (- (int worker-count) (.availablePermits permits))}))

(defn- start-production-workers
  []
  ;; Reuses TCP/TLS connections across requests to the metaplow collector (every request goes to one host, so
  ;; `:default-per-route` is the actual parallelism cap). `:timeout 60` sets connection TTL in seconds instead of
  ;; clj-http's 5s default so connections stay reusable under light traffic.
  (let [conn-mgr (conn-mgr/make-reusable-conn-manager {:threads           worker-count
                                                       :default-per-route worker-count
                                                       :timeout           60})]
    (try
      ;; the var, not the fn: the workers start once, and a redefinition at the REPL should still reach them
      (assoc (start-workers #(#'send-event-with-retries! conn-mgr %))
             :connection-manager conn-mgr)
      (catch Throwable e
        (conn-mgr/shutdown-manager conn-mgr)
        (throw e)))))

(defn- workers
  "The workers, started on the first call."
  []
  (system/ensure-started! workers-component start-production-workers stop-workers))

(defn- enqueue!
  "Push a payload onto the async send queue. Returns true on success, false when the queue is full."
  [payload]
  (or (offer (workers) payload)
      (do (analytics/inc! :metabase-metaplow/errors {:stage :enqueue!})
          false)))

(defmethod prometheus/pull-collector ::workers [_]
  ;; Reading the queue size and the active count is cheap, so every scrape refreshes them.
  ;; Reads the handle rather than calling `(workers)` so scraping never starts the workers.
  {:min-interval-s 0
   :f (fn []
        (let [{:keys [queued active]} (or (queue-status) {:queued 0, :active 0})]
          (analytics/set-gauge! :metabase-metaplow/queue-depth queued)
          (analytics/set-gauge! :metabase-metaplow/active-workers active)))})

(mu/defn track-event! :- :boolean
  "Send a single analytics event to the Metaplow collector. Returns true when the event was enqueued, false when
  Metaplow tracking is disabled or the queue is full."
  ([schema :- snowplow/SnowplowSchema data :- snowplow/SnowplowEventData]
   (track-event! schema data nil))
  ([schema :- snowplow/SnowplowSchema data :- snowplow/SnowplowEventData _user-id :- [:maybe ms/PositiveInt]]
   (boolean
    (when (analytics.settings/metaplow-tracking-enabled)
      (try
        (enqueue! (build-payload schema data))
        (catch Throwable e
          (analytics/inc! :metabase-metaplow/errors {:stage :track-event!})
          (log/warnf "Error queueing Metaplow event: %s" (ex-message e))
          false))))))

(comment
  ;; Manual testing against a real Umami/Metaplow collector. Eval forms in the REPL one at a time.

  ;; 1. Point at the collector.
  (analytics.settings/metaplow-url! "https://product-analytics-ingestion.staging.metabase.com/api/send")
  (analytics.settings/anon-tracking-enabled! true)

  ;; 2. Sanity check.
  (analytics.settings/metaplow-tracking-enabled)   ; => true

  ;; 3. Fire one event: queued, drained by a worker, POSTed to `metaplow-url`.
  (track-event! :snowplow/dashboard {:event :dashboard-created :dashboard-id 1})

  ;; 4. Fire a burst: workers POST in parallel up to `worker-count`.
  (dotimes [i 75]
    (track-event! :snowplow/dashboard {:event :dashboard-created :dashboard-id i}))
  (queue-status)

  ;; 5. Inspect what gets built without sending anything.
  (build-payload :snowplow/dashboard {:event :dashboard-created :dashboard-id 42})

  ;; 6. POST a hand-crafted event directly. Bypasses the queue; useful for testing URL, auth, and payload shape.
  (send-event! (build-payload :snowplow/dashboard {:event :test-event :dashboard-id 1}))

  ;; 7. Turn it off.
  (analytics.settings/metaplow-url! nil))
