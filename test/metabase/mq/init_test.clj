(ns metabase.mq.init-test
  (:require
   [clojure.test :refer :all]
   [metabase.global-system.system :as system]
   [metabase.global-system.test-util :as global-system.tu]
   [metabase.mq.init :as mq.init]
   [metabase.startup.core :as startup]
   [metabase.task.core :as task]
   [metabase.test :as mt])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(deftest resolve-queue-be-default-test
  (testing "with no explicit queue-backend setting"
    (mt/with-temporary-setting-values [queue-backend nil]
      (testing "defaults to quartz when the scheduler is enabled"
        (mt/with-dynamic-fn-redefs [task/scheduler-disabled? (constantly false)]
          (is (= :queue.backend/quartz (#'mq.init/resolve-queue-be)))))
      (testing "defaults to memory when the scheduler is disabled"
        (mt/with-dynamic-fn-redefs [task/scheduler-disabled? (constantly true)]
          (is (= :queue.backend/memory (#'mq.init/resolve-queue-be))))))))

(deftest resolve-queue-be-explicit-test
  (testing "an explicitly set queue-backend wins regardless of the scheduler"
    (doseq [[setting-value disabled? expected] [["quartz" false :queue.backend/quartz]
                                                ["memory" false :queue.backend/memory]
                                                ["memory" true  :queue.backend/memory]]]
      (mt/with-temporary-setting-values [queue-backend setting-value]
        (mt/with-dynamic-fn-redefs [task/scheduler-disabled? (constantly disabled?)]
          (is (= expected (#'mq.init/resolve-queue-be))))))))

(deftest startup-validation-test
  (testing "an explicitly configured quartz backend + disabled scheduler aborts startup"
    (mt/with-temporary-setting-values [queue-backend "quartz"]
      (mt/with-dynamic-fn-redefs [task/scheduler-disabled? (constantly true)]
        (is (thrown-with-msg? ExceptionInfo #"scheduler is disabled"
                              (startup/def-startup-validation! ::mq.init/MqBackendValidation))))))
  (testing "validation passes when"
    (testing "quartz is merely the default (a disabled scheduler falls back to memory)"
      (mt/with-temporary-setting-values [queue-backend nil]
        (mt/with-dynamic-fn-redefs [task/scheduler-disabled? (constantly true)]
          (is (nil? (startup/def-startup-validation! ::mq.init/MqBackendValidation))))))
    (testing "quartz is explicit and the scheduler is enabled"
      (mt/with-temporary-setting-values [queue-backend "quartz"]
        (mt/with-dynamic-fn-redefs [task/scheduler-disabled? (constantly false)]
          (is (nil? (startup/def-startup-validation! ::mq.init/MqBackendValidation))))))
    (testing "memory is explicit and the scheduler is disabled"
      (mt/with-temporary-setting-values [queue-backend "memory"]
        (mt/with-dynamic-fn-redefs [task/scheduler-disabled? (constantly true)]
          (is (nil? (startup/def-startup-validation! ::mq.init/MqBackendValidation)))))))
  (testing "an unknown explicit backend aborts startup"
    (mt/with-temporary-setting-values [queue-backend "bogus"]
      (mt/with-dynamic-fn-redefs [task/scheduler-disabled? (constantly false)]
        (is (thrown-with-msg? ExceptionInfo #"Invalid queue backend"
                              (startup/def-startup-validation! ::mq.init/MqBackendValidation)))))))

(deftest shutdown-stops-what-a-failed-start-left-running-test
  (testing "a start that throws registers nothing, but shutdown still stops the services it left running"
    (let [handle @#'mq.init/mq-component
          stops  (atom 0)]
      (global-system.tu/with-root handle nil
        (mt/with-dynamic-fn-redefs [mq.init/start! (fn [_] (throw (ex-info "worker pool not started" {})))
                                    mq.init/stop!  (fn [& _] (swap! stops inc))]
          (is (thrown-with-msg? ExceptionInfo #"worker pool not started"
                                (startup/def-startup-logic! ::mq.init/MqStart)))
          (is (false? (global-system.tu/halts? handle)))
          (startup/def-shutdown-logic! ::mq.init/MqShutdown)
          (is (= 1 @stops)))))))

(deftest mq-starts-through-the-global-system-test
  (testing "startup starts MQ through the global system, so a halt stops it, and shutdown stops and unregisters it"
    (let [handle @#'mq.init/mq-component
          stops  (atom 0)
          halts? #(global-system.tu/halts? handle)]
      (global-system.tu/with-root handle nil
        (mt/with-dynamic-fn-redefs [mq.init/start! (constantly {:queue-be ::fake})
                                    mq.init/stop!  (fn [& _] (swap! stops inc))]
          (try
            (startup/def-startup-logic! ::mq.init/MqStart)
            (let [after-start {:halts? (halts?), :stops @stops}]
              (startup/def-shutdown-logic! ::mq.init/MqShutdown)
              (is (= {:after-start {:halts? true, :stops 0}
                      :after-stop  {:halts? false, :stops 1}}
                     {:after-start after-start
                      :after-stop  {:halts? (halts?), :stops @stops}})))
            (finally
              (system/stop! handle))))))))
