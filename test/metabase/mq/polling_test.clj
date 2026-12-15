(ns metabase.mq.polling-test
  (:require
   [clojure.test :refer :all]
   [metabase.mq.polling :as mq.polling]
   [metabase.test :as mt]
   [metabase.util :as u]))

(set! *warn-on-reflection* true)

(deftest periodically!-test
  (let [state (atom nil)
        calls (atom 0)
        tick! #(mq.polling/periodically! state 60000 "test" (fn [] (swap! calls inc)))]
    (testing "a task that has never run is due, and does not run again inside its interval"
      (tick!)
      (tick!)
      (is (= 1 @calls)))
    (testing "once the interval has passed, it runs again"
      (reset! state (u/deadline-in 0))
      (tick!)
      (is (= 2 @calls)))
    (testing "a task that throws is logged, and still waits out its interval"
      (reset! state nil)
      (mt/with-log-messages-for-level [messages [metabase.mq.polling :error]]
        (mq.polling/periodically! state 60000 "test" #(throw (Exception. "boom")))
        (is (=? [{:level :error, :message #"Error in test:.*boom"}] (messages))))
      (tick!)
      (is (= 2 @calls)))))
