(ns metabase.util.queue-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer [deftest is testing]]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.queue :as queue])
  (:import (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private timeout-ms 5000)

(defn- simulate-queue! [queue &
                        {:keys [realtime-threads realtime-events backfill-events]
                         :or   {realtime-threads 5}}]
  (let [sent      (atom 0)
        dropped   (atom 0)
        skipped   (atom 0)
        producers (into [;; Backfill thread
                         (future
                           (doseq [e backfill-events]
                             (queue/blocking-put! queue timeout-ms {:thread "back", :payload e})))]
                        ;; Realtime threads
                        (repeatedly realtime-threads
                                    #(future
                                       (let [id (rand-int 1000)]
                                         (doseq [e realtime-events]
                                           (case (queue/maybe-put! queue {:thread (str "real-" id) :payload e})
                                             true  (swap! sent inc)
                                             false (swap! dropped inc)
                                             nil   (swap! skipped inc)))))))
        processed (atom [])]
    ;; Consumer
    (u/with-timeout timeout-ms
      (try
        ;; Stop the consumer once the producers had finished before a take that found the queue empty.
        (loop []
          (let [producers-done? (every? future-done? producers)]
            (if-let [msg (queue/blocking-take! queue 100)]
              (do (swap! processed conj (:payload msg))
                  ;; Sleep to provide some backpressure
                  (Thread/sleep 1)
                  (recur))
              (when-not producers-done?
                (recur)))))
        (catch Exception _)))
    {:processed @processed
     :sent      @sent
     :dropped   @dropped
     :skipped   @skipped}))

(deftest bounded-transfer-queue-test
  (let [realtime-event-count 500
        backfill-event-count 1000
        capacity             (- realtime-event-count 100)
        ;; Enqueue background events from oldest to newest
        backfill-events      (range backfill-event-count)
        ;; Enqueue realtime events from newest to oldest
        realtime-events      (take realtime-event-count (reverse backfill-events))
        queue                (queue/bounded-transfer-queue capacity :sleep-ms 10 :block-ms 10)

        {:keys [processed sent dropped skipped] :as _result}
        (simulate-queue! queue
                         :backfill-events backfill-events
                         :realtime-events realtime-events)]
    (testing "We processed all the events that were enqueued"
      (is (= (+ (count backfill-events) sent)
             (count processed))))
    (testing "No items are skipped"
      (is (zero? skipped)))
    (testing "Some items are dropped"
      (is (pos? dropped)))
    (let [expected-events  (set (concat backfill-events realtime-events))
          processed-events (set processed)]
      (testing "All expected events are processed"
        (is (zero? (count (set/difference expected-events processed-events)))))
      (testing "There are no unexpected events processed"
        (is (zero? (count (set/difference processed-events expected-events))))))
    (testing "The realtime events are processed in order"
      (mt/ordered-subset? realtime-events processed))))

(deftest take-batch-test
  (doseq [[responses max-first-ms max-messages max-next-ms expected expected-polls]
          [[[] 10 100 5000 nil [[10 TimeUnit/MILLISECONDS]]]
           [[0 1 2 3] 5000 3 50 [0 1 2]
            [[5000 TimeUnit/MILLISECONDS] [50 TimeUnit/MILLISECONDS] [50 TimeUnit/MILLISECONDS]]]
           [[0 nil 1] 5000 5 50 [0]
            [[5000 TimeUnit/MILLISECONDS] [50 TimeUnit/MILLISECONDS]]]
           [[0 1 nil] 0 5 0 [0 1] [[0 TimeUnit/MILLISECONDS] [] []]]]]
    (testing (str "responses " responses ", limits " [max-first-ms max-messages max-next-ms])
      (let [remaining (atom responses)
            polls     (atom [])
            next-item (fn []
                        (let [item (first @remaining)]
                          (swap! remaining next)
                          item))
            q         (proxy [LinkedBlockingQueue] []
                        (poll
                          ([]
                           (swap! polls conj [])
                           (next-item))
                          ([wait-ms unit]
                           (swap! polls conj [wait-ms unit])
                           (next-item))))]
        (is (= expected (queue/take-batch! q max-first-ms max-messages max-next-ms)))
        (is (= expected-polls @polls))))))

(deftest take-batch-leaves-delayed-items-test
  (let [q (queue/delay-queue)]
    (queue/put-with-delay! q 0 :ready)
    (queue/put-with-delay! q (.toMillis TimeUnit/HOURS 1) :later)
    (is (= [:ready] (queue/take-batch! q 0 5 0)))
    (is (nil? (queue/take-batch! q 0 5 0)))
    (is (= 1 (.size q)))))

(deftest ^:synchronized same-deadline-take-batch-is-fifo-test
  (testing "messages that mature together come off in the order they were put on"
    ;; Consumers that queue a removal after an update rely on this: comparing only on the remaining delay
    ;; leaves same-millisecond messages in whatever order the heap happens to hold them.
    (let [q (queue/delay-queue)
          n 50]
      (dotimes [i n]
        (queue/put-with-delay! q 0 i))
      (is (= (range n) (queue/take-batch! q 100 n 10))))))

(deftest non-delayed-take-batch-test
  (testing "take-batch works with any blocking queue"
    (let [q (LinkedBlockingQueue.)
          n 5]
      (dotimes [i n]
        (.offer q i))
      (is (= [0 1 2] (queue/take-batch! q 500 3 10)))
      (is (= [3 4] (queue/take-batch! q 500 3 10))))))
