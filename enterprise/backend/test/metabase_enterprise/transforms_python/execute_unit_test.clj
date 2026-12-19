(ns metabase-enterprise.transforms-python.execute-unit-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-python.execute :as transforms-python.execute]
   [metabase-enterprise.transforms-python.python-runner :as python-runner])
  (:import
   (java.net SocketTimeoutException)
   (java.time Duration)))

(set! *warn-on-reflection* true)

(deftest ^:synchronized log-poll-survives-transient-timeout-test
  (testing "a read timeout while polling for logs is retried instead of ending the loop"
    (let [calls (atom 0)
          saved (atom nil)]
      (with-redefs [transforms-python.execute/python-message-loop-sleep-duration (Duration/ofMillis 0)
                    python-runner/get-logs
                    (fn [run-id]
                      (condp = (swap! calls inc)
                        1 (throw (SocketTimeoutException. "read timed out"))
                        2 {:status 200 :body {:execution_id run-id :events [{:message "hi"}]}}
                        {:status 500 :body {}}))
                    transforms-python.execute/save-log-to-transform-run-message!
                    (fn [_run-id message-log] (reset! saved @message-log))]
        (#'transforms-python.execute/python-message-update-loop! 42 (atom {}))
        (is (= 3 @calls) "polling carried on past the timeout")
        (is (= [{:message "hi"}] (:python @saved)) "and the logs that arrived after it were still captured")))))
