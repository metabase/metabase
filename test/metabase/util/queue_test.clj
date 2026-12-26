(ns metabase.util.queue-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.util.queue :as queue])
  (:import (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(set! *warn-on-reflection* true)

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
