(ns metabase.util.queue
  "Queues: a delay queue, and taking batches off a queue.

  Listeners that process a queue in batches are in `metabase.queue-listener.core`."
  (:require
   [metabase.util :as u])
  (:import
   (java.time Duration Instant)
   (java.util.concurrent
    BlockingQueue
    DelayQueue
    Delayed
    TimeUnit)
   (java.util.concurrent.atomic AtomicLong)))

(set! *warn-on-reflection* true)

(defonce ^{:private true, :tag AtomicLong} delay-sequence (AtomicLong.))

(defrecord DelayValue [value ^Instant ready-at ^long order]
  Delayed
  (getDelay [_ unit]
    (.convert unit (- (.toEpochMilli ready-at) (u/now-epoch-ms)) TimeUnit/MILLISECONDS))
  (compareTo [_ other]
    (let [^DelayValue other other
          ready-order       (Long/compare (.toEpochMilli ready-at) (.toEpochMilli ^Instant (.-ready-at other)))]
      (if (zero? ready-order)
        (Long/compare order (.-order other))
        ready-order))))

(defn delay-queue
  "Return an unbounded queue that returns each item only after some specified delay."
  ^DelayQueue []
  (DelayQueue.))

(defn put-with-delay!
  "Put an item on a delay queue, with a delay given in milliseconds."
  [^DelayQueue queue delay-ms value]
  (.offer queue (->DelayValue value
                              (.plus (Instant/now) (Duration/ofMillis delay-ms))
                              (.incrementAndGet delay-sequence))))

(defn- take-batch* [^BlockingQueue queue ^long max-messages ^long poll-ms acc]
  (loop [acc acc]
    (if (>= (count acc) max-messages)
      acc
      (if-let [item (if (pos? poll-ms)
                      (.poll queue poll-ms TimeUnit/MILLISECONDS)
                      (.poll queue))]
        (recur (conj acc (if (instance? DelayQueue queue)
                           (:value item)
                           item)))
        (not-empty acc)))))

(defn take-batch!
  "Take a batch of messages off `queue`, or return nil if none arrives within `max-first-ms`.
  After the first message, collect up to `max-batch-messages` in all, waiting up to `max-next-ms` for each further one.
  Messages taken off a DelayQueue come back as their values, not as their delay wrappers."
  [^BlockingQueue queue ^long max-first-ms ^long max-batch-messages ^long max-next-ms]
  (when-let [fst (.poll queue max-first-ms TimeUnit/MILLISECONDS)]
    (take-batch* queue max-batch-messages max-next-ms [(if (instance? DelayQueue queue) (:value fst) fst)])))
