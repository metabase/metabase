(ns metabase.mq.publish-buffer
  "Publish buffering: batches rapid-fire publishes into time-windowed groups
   and flushes them on a background scheduled thread."
  (:require
   [metabase.analytics-interface.core :as analytics]
   [metabase.mq.payload :as payload]
   [metabase.mq.queue.outbox :as q.outbox]
   [metabase.mq.queue.registry :as q.registry]
   [metabase.mq.transport :as transport]
   [metabase.util :as u]
   [metabase.util.log :as log])
  (:import
   (java.util.concurrent Executors ScheduledExecutorService TimeUnit)))

(set! *warn-on-reflection* true)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *publish-buffer-ms*
  "Time window in ms to buffer rapid-fire publishes. 0 = immediate publish.
   Resets on every new message (sliding window)."
  100)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *publish-buffer-max-ms*
  "Maximum time in ms since the first message before a flush is forced. 0 = no max."
  5000)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *publish-buffer*
  "Accumulation buffer for rapid-fire publishes.
   channel → {:messages [...], :deadline <[[u/deadline-in]] deadline>, :created <[[u/start-timer]] timer>}"
  (atom {}))

(defn- max-batch-size [channel]
  (q.registry/max-batch-messages channel))

(defn buffered-publish!
  "Routes messages through *publish-buffer* or publishes immediately based on `*publish-buffer-ms*`.

   The sync path (when `*publish-buffer-ms*` is 0) splits `messages` into chunks of
   `:max-batch-messages` before handing them to the transport.

   The buffered path appends to the buffer and, if buffering pushes the channel's queued
   count to or past `:max-batch-messages`, trips the channel's deadline so the next tick
   of the background flush executor drains it. The actual flush stays on the executor
   thread — publisher threads never block on backend writes.

   `:max-batch-messages` is a soft target here, not a hard cap, a fuller over-the-wire batch is cheaper than several small ones."
  [channel messages]
  (let [max-size (max-batch-size channel)]
    (if (zero? *publish-buffer-ms*)
      (doseq [chunk (partition-all max-size messages)]
        (transport/publish! channel (vec chunk)))
      (let [[_ new] (swap-vals! *publish-buffer*
                                (fn [buf]
                                  (update buf channel
                                          (fn [entry]
                                            (-> (or entry {:messages [], :created (u/start-timer)})
                                                (update :messages into messages)
                                                (assoc :deadline (u/deadline-in *publish-buffer-ms*)))))))]
        (when (>= (count (get-in new [channel :messages])) max-size)
          ;; Buffer reached the per-channel max-batch limit. Trip its deadline so the next
          ;; background flush tick drains it. Other channels' deadlines are left untouched.
          ;; The publisher does not flush synchronously — that would block on a backend write.
          (swap! *publish-buffer*
                 (fn [buf] (cond-> buf (contains? buf channel) (assoc-in [channel :deadline] (u/deadline-in 0))))))))))

(defn- handoff-to-outbox!
  "A flush of `messages` on `channel` couldn't reach the backend. Hand the batch to the durable outbox for further attempts."
  [channel messages ^Exception e]
  (try
    (q.outbox/insert-batch! channel (payload/encode messages))
    (analytics/inc! :metabase-mq/batches-retried {:channel (name channel) :reason "publish-outbox-handoff"})
    (log/warnf "Backend publish failed for %s; handed %d message(s) to the durable outbox for recovery: %s"
               channel (count messages) (ex-message e))
    (catch Exception oe
      (analytics/inc! :metabase-mq/batches-dropped {:channel (name channel) :reason "outbox-handoff-failed"})
      (log/errorf "Backend publish AND outbox handoff both failed for %s; dropping %d message(s). Publish error: %s; outbox error: %s"
                  channel (count messages) (ex-message e) (ex-message oe)))))

(defn- flush-accumulation!
  "Drains accumulation entries past their deadline (or all of them when `force?`) and publishes each.
   An entry is due once its sliding `:deadline` arrives or it has sat for `*publish-buffer-max-ms*`
   since its first message."
  [force?]
  (doseq [channel (keys @*publish-buffer*)]
    (let [drained (atom nil)]
      (swap! *publish-buffer*
             (fn [buf]
               (if-let [{:keys [deadline created] :as entry} (get buf channel)]
                 (if (or force?
                         (u/deadline-passed? deadline)
                         (and (pos? *publish-buffer-max-ms*) (>= (u/since-ms created) *publish-buffer-max-ms*)))
                   (do (reset! drained entry) (dissoc buf channel))
                   buf)
                 buf)))
      (when-let [{:keys [messages]} @drained]
        (try (transport/publish! channel messages)
             (catch Exception e
               (handoff-to-outbox! channel messages e)))))))

(defn flush-publish-buffer!
  "Drains accumulation entries past their deadline, handing any that can't reach the backend to the
   durable outbox. When `force?` is true (the graceful-shutdown path) every entry is drained
   regardless of deadline, so nothing buffered is lost on shutdown."
  ([] (flush-publish-buffer! false))
  ([force?]
   (doseq [[channel entry] @*publish-buffer*]
     (analytics/set-gauge! :metabase-mq/publish-buffer-depth
                           {:channel (name channel)}
                           (count (:messages entry))))
   (flush-accumulation! force?)))

(defonce ^:private publish-buffer-executor (atom nil))

(defn- safe-flush!
  "Runs `flush-publish-buffer!` swallowing any throwable. `scheduleAtFixedRate` silently stops
  rescheduling a task that throws an uncaught exception, which would freeze the flusher and stall
  every channel; catching here keeps the periodic task alive across transient flush errors."
  []
  (try
    (flush-publish-buffer!)
    (catch Throwable t
      (log/errorf "Unexpected error in publish-buffer flush; flusher continues: %s" (ex-message t)))))

(defn start-publish-buffer-flush!
  "Starts a daemon thread that flushes the publish buffer every 100ms. Idempotent.
  Returns `true` if THIS call created the executor, `false` if one was already running."
  []
  (let [exec (Executors/newSingleThreadScheduledExecutor (u/thread-factory "mq-publish-buffer-flush"))]
    (if (compare-and-set! publish-buffer-executor nil exec)
      (do (.scheduleAtFixedRate exec ^Runnable safe-flush! 100 100 TimeUnit/MILLISECONDS)
          true)
      (do (.shutdown exec) false))))

(defn flush-now!
  "Drain every entry, and return once nothing taken from the buffer is still on its way to the backend.
  It runs on the flush thread, if there is one, since a flush in progress there has taken messages that the buffer no
  longer shows."
  []
  (if-let [^ScheduledExecutorService exec @publish-buffer-executor]
    (.get (.submit exec ^Runnable #(flush-publish-buffer! true)))
    (flush-publish-buffer! true)))

(defn stop-publish-buffer-flush!
  "Stops the publish buffer flush thread and force-drains all remaining entries
   (graceful shutdown — buffered messages are flushed regardless of deadline)."
  []
  (when-let [^ScheduledExecutorService exec
             (first (reset-vals! publish-buffer-executor nil))]
    (.shutdownNow exec))
  (flush-publish-buffer! true))
