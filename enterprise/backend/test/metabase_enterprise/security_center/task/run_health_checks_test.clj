(ns metabase-enterprise.security-center.task.run-health-checks-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.security-center.health-checks :as health-checks]
   [metabase-enterprise.security-center.task.run-health-checks :as run-health-checks]
   [metabase.global-system.system :as system]
   [metabase.global-system.test-util :as global-system.tu]
   [metabase.premium-features.core :as premium-features]
   [metabase.test :as mt]
   [metabase.test.util :as tu]))

(set! *warn-on-reflection* true)

(def ^:private stored-results
  {:supported-version {:result {:databases []}, :checked_at "2026-11-06T10:00:00Z"}})

(deftest run-health-checks!-test
  (testing "does nothing when Security Center is off"
    (let [calls (atom 0)]
      (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly false)
                                  health-checks/refresh-and-run-checks      #(do (swap! calls inc) [])]
        (run-health-checks/run-health-checks!)
        (is (zero? @calls)))))
  (testing "refreshes and runs the checks, then sets the status gauge, and the last-run gauge to the stored refresh time"
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-temporary-setting-values [security-center-health-check-results stored-results]
        (with-redefs [health-checks/checks {:supported-version {:id       :supported-version
                                                                :severity :high
                                                                :refresh  (constantly {})}}]
          (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                      health-checks/refresh-and-run-checks      (constantly [{:id       :supported-version
                                                                                              :severity :high
                                                                                              :status   :fail}])]
            (mt/with-prometheus-system! [_ system]
              (run-health-checks/run-health-checks!)
              (is (= 1793959200.0 (mt/metric-value system
                                                   :metabase-security-center/health-checks-last-run-timestamp-seconds)))
              (is (= 1.0 (mt/metric-value system :metabase-security-center/health-checks
                                          {:check_id "supported-version", :severity "high", :status "fail"}))))))))))

(deftest recheck-starts-through-the-global-system-test
  (testing "the first recheck starts its thread through the global system, and stopping the component stops the thread"
    (let [handle @#'run-health-checks/recheck-component
          calls  (atom 0)
          gate   (promise)]
      (global-system.tu/with-root handle nil
        ;; global: the recheck runs on the executor's thread
        (with-redefs [health-checks/background-checks?     (constantly true)
                      health-checks/refresh-and-run-checks (fn [_] (swap! calls inc) @gate [])]
          (try
            (is (nil? @handle))
            (is (true? (run-health-checks/start-recheck!)))
            (tu/poll-until 5000 (= 1 @calls))
            (testing "a recheck while one runs is rejected, and still reports a running refresh"
              (is (true? (run-health-checks/start-recheck!)))
              (is (= 1 @calls)))
            (deliver gate true)
            (let [^java.util.concurrent.ExecutorService executor @handle]
              (is (some? executor))
              (is (true? (system/stop! handle)))
              (is (.isShutdown executor))
              (is (nil? @handle)))
            (finally
              (deliver gate true)
              (system/stop! handle)))))))
  (testing "no background check applies: nothing starts"
    (let [handle @#'run-health-checks/recheck-component]
      (global-system.tu/with-root handle nil
        (mt/with-dynamic-fn-redefs [health-checks/background-checks? (constantly false)]
          (is (false? (run-health-checks/start-recheck!)))
          (is (nil? @handle)))))))
