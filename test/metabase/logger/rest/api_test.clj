(ns metabase.logger.rest.api-test
  (:require
   [clojure.test :refer :all]
   [metabase.analytics.snowplow-test :as snowplow-test]
   [metabase.config.core :as config]
   [metabase.logger.core :as logger]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(deftest logs-test
  (testing "Call includes recent logs (#24616)"
    (mt/with-log-level :warn
      (let [message "Sample warning message for test"]
        (log/warn message)
        (let [logs (mt/user-http-request :crowberto :get 200 "logger/logs")]
          (is (pos? (count logs)) "No logs returned from `logger/logs`")
          (is (some (comp #(re-find (re-pattern message) %) :msg) logs)
              "Recent message not found in `logger/logs`"))))))

(deftest ^:parallel logs-permissions-test
  (testing "GET /api/logger/logs"
    (testing "Requires superuser"
      (is (= "You don't have permissions to do that."
             (mt/user-http-request :rasta :get 403 "logger/logs"))))
    (testing "Call successful for superusers"
      (mt/user-http-request :crowberto :get 200 "logger/logs"))))

(deftest ^:parallel presets-test
  (testing "non-admins have no access"
    (mt/user-http-request :lucky :get 403 "logger/presets"))
  (testing "admins have access"
    (is (=? [{:id "sync"
              :display_name "Sync issue troubleshooting"
              :loggers #(every? (every-pred :name (comp #{"debug"} :level)) %)}
             {:id "linkedfilters"
              :display_name "Linked filters troubleshooting"
              :loggers #(every? (every-pred :name (comp #{"debug"} :level)) %)}
             {:id "serialization"
              :display_name "Serialization troubleshooting"
              :loggers #(every? (every-pred :name (comp #{"debug"} :level)) %)}]
            (mt/user-http-request :crowberto :get 200 "logger/presets")))))

(deftest ^:parallel adjust-invocation-error-test
  (testing "wrong duration"
    (mt/user-http-request :crowberto :post 400 "logger/adjustment"
                          {:duration "1," :duration_unit :days, :log_levels {"l" :debug}}))
  (testing "wrong duration unit"
    (mt/user-http-request :crowberto :post 400 "logger/adjustment"
                          {:duration 1, :duration_unit :weeks, :log_levels {"l" :debug}}))
  (testing "wrong log level"
    (mt/user-http-request :crowberto :post 400 "logger/adjustment"
                          {:duration 1, :duration_unit :days, :log_levels {"l" :catastophic}}))
  (testing "non-admins have no access"
    (mt/user-http-request :lucky :post 403 "logger/adjustment" {:duration 1, :duration_unit :days, :log_levels {"l" "debug"}})))

(deftest ^:synchronized adjust-test
  (let [trace-ns (str (random-uuid))
        fatal-ns (str (random-uuid))
        other-ns (str (random-uuid))
        log-levels {trace-ns :trace, fatal-ns :fatal}
        timeout-ms 200]
    (logger/set-ns-log-level! trace-ns :info)
    (try
      (testing "sanity check the pristine state"
        (is (= :info (logger/ns-log-level trace-ns)))
        (is (nil? (logger/exact-ns-logger fatal-ns)))
        (is (nil? (logger/exact-ns-logger other-ns))))
      (testing "overriding multiple namespaces works"
        (mt/user-http-request :crowberto :post 204 "logger/adjustment"
                              {:duration timeout-ms, :duration_unit :milliseconds, :log_levels log-levels})
        (is (= :trace (logger/ns-log-level trace-ns)))
        (is (= :fatal (logger/ns-log-level fatal-ns)))
        (is (nil? (logger/exact-ns-logger other-ns))))
      (testing "a new override cancels the previous one"
        (mt/user-http-request :crowberto :post 204 "logger/adjustment"
                              {:duration timeout-ms, :duration_unit :milliseconds, :log_levels {other-ns :trace}})
        (is (= :info (logger/ns-log-level trace-ns)))
        (is (nil? (logger/exact-ns-logger fatal-ns)))
        (is (= :trace (logger/ns-log-level other-ns))))
      (testing "the override is automatically undone when the timeout is reached"
        (let [limit (u/deadline-in (+ timeout-ms 5000))]
          (loop []
            (cond
              (nil? (logger/exact-ns-logger other-ns))
              (testing "levels for namespaces not mentioned should not change"
                (is (= :info (logger/ns-log-level trace-ns)))
                (is (nil? (logger/exact-ns-logger fatal-ns))))

              (not (u/deadline-passed? limit))
              (recur)

              :else
              (is (nil? (logger/exact-ns-logger other-ns)) "the change has not been undone automatically")))))
      (testing "empty adjustment works"
        (mt/user-http-request :crowberto :post 204 "logger/adjustment"
                              {:duration timeout-ms, :duration_unit :milliseconds, :log_levels {}})
        (is (= :info (logger/ns-log-level trace-ns)))
        (is (nil? (logger/exact-ns-logger fatal-ns)))
        (testing "empty adjustment works a second time too"
          (mt/user-http-request :crowberto :post 204 "logger/adjustment"
                                {:duration timeout-ms, :duration_unit :milliseconds, :log_levels {}})
          (is (= :info (logger/ns-log-level trace-ns)))
          (is (nil? (logger/exact-ns-logger fatal-ns)))))
      (finally
        (logger/remove-ns-logger! trace-ns)
        (logger/remove-ns-logger! fatal-ns)
        (logger/remove-ns-logger! other-ns)))))

(deftest ^:synchronized delete-test
  (let [trace-ns (str (random-uuid))
        fatal-ns (str (random-uuid))
        log-levels {trace-ns :trace, fatal-ns :fatal}
        timeout-hours 2]
    (try
      (logger/set-ns-log-level! trace-ns :info)
      (testing "overriding multiple namespaces works"
        (mt/user-http-request :crowberto :post 204 "logger/adjustment"
                              {:duration timeout-hours, :duration_unit :hours, :log_levels log-levels})
        (is (= :trace (logger/ns-log-level trace-ns)))
        (is (= :fatal (logger/ns-log-level fatal-ns))))
      (testing "only admins can delete"
        (mt/user-http-request :lucky :delete 403 "logger/adjustment")
        (is (= :trace (logger/ns-log-level trace-ns)))
        (is (= :fatal (logger/ns-log-level fatal-ns))))
      (testing "delete undoes the adjustments"
        (mt/user-http-request :crowberto :delete 204 "logger/adjustment")
        (is (= :info (logger/ns-log-level trace-ns)))
        (is (nil? (logger/exact-ns-logger fatal-ns))))
      (testing "second delete is OK"
        (mt/user-http-request :crowberto :delete 204 "logger/adjustment")
        (is (= :info (logger/ns-log-level trace-ns)))
        (is (nil? (logger/exact-ns-logger fatal-ns))))
      (finally
        (logger/remove-ns-logger! trace-ns)
        (logger/remove-ns-logger! fatal-ns)))))

(deftest ^:synchronized invalid-adjustment-test
  (testing "invalid level"
    (is (= {:specific-errors
            {:log_levels
             {:my.namespace
              ["should be either \"trace\", \"debug\", \"info\", \"warn\", \"error\", \"fatal\" or \"off\", received: \"ok\""],
              :my.other.namespace
              ["should be either \"trace\", \"debug\", \"info\", \"warn\", \"error\", \"fatal\" or \"off\", received: \"catastophic\""]}}
            :errors
            {:_error
             "The format of the provided logging configuration is incorrect. Please follow the following JSON structure:
{
  \"namespace\": \"trace\" | \"debug\" | \"info\" | \"warn\" | \"error\" | \"fatal\" | \"off\"
}"}}
           (mt/user-http-request :crowberto :post 400 "logger/adjustment"
                                 {:duration 1, :duration_unit :hours, :log_levels {"my.namespace" :ok
                                                                                   "my.other.namespace" :catastophic}}))))
  (testing "invalid log_levels type"
    (are [value] (= "Value must be a map."
                    (:log_levels (:errors (mt/user-http-request :crowberto :post 400 "logger/adjustment"
                                                                {:duration 1, :duration_unit :hours, :log_levels value}))))
      []
      4.2
      false
      "ll"
      nil)))

(deftest ^:synchronized analytic-events-test
  (snowplow-test/with-fake-snowplow-collector
    (testing "Logger adjustments trigger snowplow events"
      (mt/user-http-request :crowberto :post 204 "logger/adjustment"
                            {:duration 10000
                             :duration_unit :milliseconds
                             :log_levels {"metabase.sync" :debug}})
      (mt/user-http-request :crowberto :delete 204 "logger/adjustment")
      (mt/user-http-request :crowberto :post 204 "logger/adjustment"
                            {:duration 1
                             :duration_unit :hours
                             :log_levels {"metabase.sync" :debug}})
      (mt/user-http-request :crowberto :post 204 "logger/adjustment"
                            {:duration 1
                             :duration_unit :hours
                             :log_levels {}})
      (is (=? [{:data {"event" "log_adjustments_set", "event_detail" "10"}}
               {:data {"event" "log_adjustments_reset"}}
               {:data {"event" "log_adjustments_set", "event_detail" "3600"}}
               {:data {"event" "log_adjustments_reset"}}]
              (take-last 4 (snowplow-test/pop-event-data-and-user-id!)))))))

(deftest ^:synchronized worktree-refuses-log-level-changes-test
  (testing "a worktree other than the default one can't change the log levels of the process, which every worktree shares"
    (when config/ee-available?
      (worktree.tu/with-worktree [worktree-id]
        (let [trace-ns   (str (random-uuid))
              adjustment {:duration 2, :duration_unit :hours, :log_levels {trace-ns :trace}}
              opts       (worktree.tu/worktree-request-options worktree-id)
              refused    "This can only be done in the default worktree."]
          (logger/set-ns-log-level! trace-ns :info)
          (try
            (testing "POST /api/logger/adjustment"
              (is (= refused (mt/user-http-request :crowberto :post 400 "logger/adjustment" opts adjustment)))
              (is (= :info (logger/ns-log-level trace-ns))))
            (testing "DELETE /api/logger/adjustment"
              (mt/user-http-request :crowberto :post 204 "logger/adjustment" adjustment)
              (is (= refused (mt/user-http-request :crowberto :delete 400 "logger/adjustment" opts)))
              (is (= :trace (logger/ns-log-level trace-ns))))
            (finally
              (mt/user-http-request :crowberto :delete 204 "logger/adjustment")
              (logger/remove-ns-logger! trace-ns))))))))
