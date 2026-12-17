(ns metabase.task-history.models.task-history-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.models.interface :as mi]
   [metabase.task-history.models.task-history :as task-history]
   [metabase.task-history.models.task-run :as task-run]
   [metabase.task-history.schema :as task-history.schema]
   [metabase.task-history.task.task-history-cleanup :as task-history-cleanup]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2])
  (:import
   (java.time Clock Instant ZoneId)))

(set! *warn-on-reflection* true)

(defn add-second
  "Adds one second to `t`"
  [t]
  (t/plus t (t/seconds 1)))

(defn add-10-millis
  "Adds 10 milliseconds to `t`"
  [t]
  (t/plus t (t/millis 10)))

(defn make-10-millis-task
  "Creates a map suitable for a `with-temp*` call for `TaskHistory`. Uses the `started_at` param sets the `ended_at`
  to 10 milliseconds later"
  [started-at]
  (let [ended-at (add-10-millis started-at)]
    {:started_at started-at
     :ended_at   ended-at
     :duration   (.between java.time.temporal.ChronoUnit/MILLIS started-at ended-at)}))

(deftest cleanup-test
  (testing "Basic cleanup test where older rows are deleted and newer rows kept"
    (let [task-4   (mt/random-name)
          task-5   (mt/random-name)
          t1-start (t/zoned-date-time)
          t2-start (add-second t1-start)
          t3-start (add-second t2-start)
          t4-start (add-second t3-start)
          t5-start (add-second t4-start)]
      (mt/with-temp [:model/TaskHistory t1 (make-10-millis-task t1-start)
                     :model/TaskHistory t2 (make-10-millis-task t2-start)
                     :model/TaskHistory t3 (make-10-millis-task t3-start)
                     :model/TaskHistory t4 (assoc (make-10-millis-task t4-start)
                                                  :task task-4)
                     :model/TaskHistory t5 (assoc (make-10-millis-task t5-start)
                                                  :task task-5)]
        ;; When the sync process runs, it creates several TaskHistory rows. We just want to work with the
        ;; temp ones created, so delete any stale ones from previous tests
        (t2/delete! :model/TaskHistory :id [:not-in (map u/the-id [t1 t2 t3 t4 t5])])
        ;; Delete all but 2 task history rows
        (#'task-history-cleanup/delete-old-task-history! 2)
        (is (= #{task-4 task-5}
               (set (map :task (t2/select :model/TaskHistory)))))))))

(deftest no-op-test
  (testing "Basic cleanup test where no work needs to be done and nothing is deleted"
    (let [task-1   (mt/random-name)
          task-2   (mt/random-name)
          t1-start (t/zoned-date-time)
          t2-start (add-second t1-start)]
      (mt/with-temp [:model/TaskHistory t1 (assoc (make-10-millis-task t1-start)
                                                  :task task-1)
                     :model/TaskHistory t2 (assoc (make-10-millis-task t2-start)
                                                  :task task-2)]
        ;; Cleanup any stale TalkHistory entries that are not the two being tested
        (t2/delete! :model/TaskHistory :id [:not-in (map u/the-id [t1 t2])])
        ;; We're keeping 100 rows, but there are only 2 present, so there should be no affect on running this
        (is (= #{task-1 task-2}
               (set (map :task (t2/select :model/TaskHistory)))))
        (#'task-history-cleanup/delete-old-task-history! 100)
        (is (= #{task-1 task-2}
               (set (map :task (t2/select :model/TaskHistory)))))))))

(deftest with-task-history-test
  (mt/with-model-cleanup [:model/TaskHistory]
    (testing "success path:"
      (let [task-name (mt/random-name)]
        (testing "task history is created before executing the body"
          (task-history/with-task-history {:task task-name}
            (is (=? {:status     :started
                     :started_at (mt/malli=? some?)
                     :ended_at   (mt/malli=? nil?)
                     :duration   (mt/malli=? nil?)}
                    (t2/select-one :model/TaskHistory :task task-name)))))
        (testing "when the task is done, updates status and duration correctly"
          (is (=? {:status     :success
                   :started_at (mt/malli=? some?)
                   :ended_at   (mt/malli=? some?)
                   :duration   (mt/malli=? nat-int?)}
                  (t2/select-one :model/TaskHistory :task task-name))))))
    (testing "failed path:"
      (let [task-name (mt/random-name)]
        (try
          (task-history/with-task-history {:task task-name}
            (throw (Exception. "test")))
          (catch Exception _e
            (testing "if a task throws an exception, updates its status and duration correctly"
              (is (=? {:status     :failed
                       :started_at (mt/malli=? some?)
                       :ended_at   (mt/malli=? some?)
                       :duration   (mt/malli=? nat-int?)}
                      (t2/select-one :model/TaskHistory :task task-name))))))))))

(deftest with-task-history-using-callback-test
  (mt/with-model-cleanup [:model/TaskHistory]
    (testing "on-success-info"
      (let [task-name (mt/random-name)]
        (task-history/with-task-history {:task            task-name
                                         :task_details    {:success 1 :error 0}
                                         :on-success-info (fn [info result]
                                                            (testing "info should have task_details, logs, and updated status"
                                                              (is (=? {:task_details {:success 1 :error 0}
                                                                       :logs         (mt/malli=? vector?)
                                                                       :status       :success}
                                                                      info)))
                                                            (update info :task_details assoc :skipped result))}
          42)
        (is (= {:status       :success
                :task_details {:success 1
                               :error   0
                               :skipped 42}}
               (t2/select-one [:model/TaskHistory :status :task_details] :task task-name)))))
    (testing "on-fail-info"
      (let [task-name (mt/random-name)]
        (u/ignore-exceptions
          (task-history/with-task-history {:task         task-name
                                           :task_details {:success 1 :error 0}
                                           :on-fail-info (fn [info e]
                                                           (testing "info should have task_details and updated status"
                                                             (is (=? {:status       :failed
                                                                      :task_details {:status        :failed
                                                                                     :message       "test"
                                                                                     :stacktrace    (mt/malli=? :any)
                                                                                     :ex-data       {:reason :test}
                                                                                     :original-info {:success 1 :error 0}}}
                                                                     info)))
                                                           (update info :task_details assoc :reason (ex-message e)))}
            (throw (ex-info "test" {:reason :test}))))
        (is (=? {:status       :failed
                 :task_details {:status        "failed"
                                :exception     "class clojure.lang.ExceptionInfo"
                                :message       "test"
                                :stacktrace    (mt/malli=? :any)
                                :ex-data       {:reason "test"}
                                :original-info {:success 1 :error 0}
                                :reason         "test"}}
                (t2/select-one [:model/TaskHistory :status :task_details] :task task-name)))))))

(deftest log-capture-test
  (mt/with-model-cleanup [:model/TaskHistory]
    (testing "logs are captured on success"
      (let [task-name (mt/random-name)]
        (binding [task-history/*log-capture-clock* (Clock/fixed (Instant/ofEpochMilli 1000) (ZoneId/of "UTC"))]
          (task-history/with-task-history {:task task-name}
            (log/info "info message")
            (log/warn "warning message")
            (log/error "error message")))
        (let [{:keys [logs status]} (t2/select-one :model/TaskHistory :task task-name)]
          (is (= :success status))
          (is (=? [{:level "info",  :msg "info message",    :timestamp "1970-01-01T00:00:01Z", :fqns string?}
                   {:level "warn",  :msg "warning message", :timestamp "1970-01-01T00:00:01Z", :fqns string?}
                   {:level "error", :msg "error message",   :timestamp "1970-01-01T00:00:01Z", :fqns string?}]
                  logs)))))
    (testing "logs are captured on failure"
      (let [task-name (mt/random-name)]
        (u/ignore-exceptions
          (task-history/with-task-history {:task task-name}
            (log/info "before exception")
            (throw (ex-info "Test failure" {:reason :test}))))
        (let [{:keys [logs status]} (t2/select-one :model/TaskHistory :task task-name)]
          (is (= :failed status))
          (is (=? [{:level "info", :msg "before exception", :timestamp string?, :fqns string?}] logs)))))
    (testing "exception details are captured in logs"
      (let [task-name (mt/random-name)]
        (u/ignore-exceptions
          (task-history/with-task-history {:task task-name}
            (log/error (Exception. "Test exception") "error message")))
        (let [{:keys [logs status]} (t2/select-one :model/TaskHistory :task task-name)]
          (is (= :success status))
          (is (=? [{:level     "error"
                    :msg       "error message"
                    :timestamp string?
                    :fqns      string?
                    :exception (mt/malli=? [:sequential string?])}]
                  logs)))))
    (testing "the innermost cause of a long exception chain is kept"
      (let [task-name (mt/random-name)
            chain     (reduce (fn [cause i] (Exception. (str "wrapper " i) cause))
                              (Exception. "innermost cause")
                              (range 15))]
        (task-history/with-task-history {:task task-name}
          (log/error chain "error message"))
        (let [{[{:keys [exception]}] :logs} (t2/select-one :model/TaskHistory :task task-name)]
          (is (some #(re-find #"^Caused by: java.lang.Exception: innermost cause" %) exception))
          (is (some #(re-find #"more causes cut" %) exception)))))
    (testing "debug/trace are elided"
      (let [task-name (mt/random-name)]
        (task-history/with-task-history {:task task-name}
          (log/error "error")
          (log/fatal "fatal"))
        (let [{:keys [logs status]} (t2/select-one :model/TaskHistory :task task-name)]
          (is (= :success status))
          (is (=? [{:level "error"} {:level "fatal"}] logs)))))
    (testing "task with no logs"
      (let [task-name (mt/random-name)]
        (task-history/with-task-history {:task task-name})
        (let [{:keys [logs status]} (t2/select-one :model/TaskHistory :task task-name)]
          (is (= :success status))
          (is (= [] logs)))))))

(deftest log-truncation-test
  (mt/with-model-cleanup [:model/TaskHistory]
    (testing "logs are truncated when threshold is exceeded"
      (let [task-name (mt/random-name)
            threshold 5]
        (with-redefs [task-history/log-capture-truncation-threshold threshold]
          (binding [task-history/*log-capture-clock* (Clock/fixed (Instant/ofEpochMilli 1000) (ZoneId/of "UTC"))]
            (task-history/with-task-history {:task task-name}
              ;; Generate more messages than the threshold
              (dotimes [i 10]
                (set! task-history/*log-capture-clock* (Clock/fixed (Instant/ofEpochMilli (+ 1000 i)) (ZoneId/of "UTC")))
                (log/info (str "message " i))
                (log/warn (str "warning " i))))))
        (let [{:keys [logs status]} (t2/select-one :model/TaskHistory :task task-name)]
          (is (= :success status))
          (testing "logs include truncation message plus threshold entries"
            (is (= (inc threshold) (count logs))))
          (testing "first entry is truncation message"
            (let [{:keys [level timestamp msg trunc]} (first logs)]
              (is (= "info" level))
              (is (= "1970-01-01T00:00:01.007Z" timestamp) ":timestamp is of the last removed message")
              (is (= "[truncated] 15 messages" msg))
              (testing "truncation metadata tracks removed messages by level"
                (let [{:keys [start-timestamp last-timestamp levels]} trunc]
                  (is (= "1970-01-01T00:00:01Z" start-timestamp))
                  (is (= "1970-01-01T00:00:01.007Z" last-timestamp))
                  (is (= {:info 8, :warn 7} levels))))))
          (testing "remaining entries are the most recent messages"
            (let [remaining-logs (rest logs)]
              (is (= threshold (count remaining-logs)))
              ;; The last 5 entries should be the final messages
              (is (=? [{:level "warn" :msg "warning 7" :timestamp "1970-01-01T00:00:01.007Z" :fqns string?}
                       {:level "info" :msg "message 8" :timestamp "1970-01-01T00:00:01.008Z" :fqns string?}
                       {:level "warn" :msg "warning 8" :timestamp "1970-01-01T00:00:01.008Z" :fqns string?}
                       {:level "info" :msg "message 9" :timestamp "1970-01-01T00:00:01.009Z" :fqns string?}
                       {:level "warn" :msg "warning 9" :timestamp "1970-01-01T00:00:01.009Z" :fqns string?}]
                      remaining-logs)))))))))

(deftest status-must-be-known-test
  (testing "the schema refuses an unknown status and takes a known one, as a keyword or a string"
    (is (not (mr/validate ::task-history.schema/task-history.update {:status :bogus})))
    (is (mr/validate ::task-history.schema/task-history.update {:status :unknown}))
    (is (= {:status :unknown} (lib/normalize ::task-history.schema/task-history.update {:status "unknown"})))))

(deftest mark-started-tasks-unknown-statement-count-does-not-grow-with-rows-test
  (let [counted (fn [run-ids] (events.tu/statement-count! #(task-history/mark-task-history-unknown-for-task-runs! (set run-ids))))]
    (counted [Integer/MAX_VALUE])
    (is (= (counted (range 1000001 1000003)) (counted (range 1000003 1000009))))))

(deftest with-task-history-measures-task-with-database-clock-test
  (mt/with-model-cleanup [:model/TaskHistory]
    (let [task-name (mt/random-name)]
      (task-history/with-task-history {:task task-name}
        (Thread/sleep 300))
      (let [{:keys [started_at ended_at duration]} (t2/select-one :model/TaskHistory :task task-name)]
        (testing "the duration is the slept interval in whole milliseconds"
          (is (int? duration))
          (is (<= 250 duration 10000)))
        (testing "the end is the start plus the duration"
          (is (<= (Math/abs (- (.between java.time.temporal.ChronoUnit/MILLIS (t/instant started_at) (t/instant ended_at))
                               (long duration)))
                  1)))))))

(deftest permission-hydration-statements-do-not-grow-with-rows-test
  (mt/with-premium-features #{:advanced-permissions}
    (mt/with-current-user (mt/user->id :rasta)
      (let [hydrate (fn [n]
                      (t2/with-call-count [call-count]
                        (let [rows (doall (t2/hydrate (mapv #(t2/instance :model/TaskHistory {:id %}) (range 1 (inc n)))
                                                      :can_read :can_write))]
                          {:statements (call-count)
                           :values     (mapv (juxt mi/can-read? :can_write) rows)})))]
        (hydrate 1)
        (is (= (:statements (hydrate 2)) (:statements (hydrate 6))))
        (testing "each row gets the answer the per-row check gave"
          (let [answer (boolean (#'task-history/can-access?))]
            (is (= (repeat 6 [answer answer]) (:values (hydrate 6))))))))))

(deftest matching-rows-test
  (let [now   (t/truncate-to (t/offset-date-time) :micros)
        since (t/minus now (t/days 7))
        ago   #(t/minus now (t/minutes %))
        sends #{"notification-send" "channel-send"}]
    (mt/with-temp [:model/Card        {card-id :id}  {:name "Toucan sightings"}
                   :model/TaskRun     {run-id :id}   {:run_type :alert :entity_type :card :entity_id card-id
                                                      :notification_id 42 :status :success :started_at (ago 5)}
                   :model/TaskRun     {gone-run :id} {:run_type :subscription :entity_type :dashboard
                                                      :entity_id Integer/MAX_VALUE :notification_id 42 :status :success
                                                      :started_at (ago 5)}
                   :model/TaskHistory {send-id :id}  {:task "notification-send" :status :success :run_id run-id
                                                      :started_at (ago 4) :ended_at (ago 4)}
                   :model/TaskHistory {failed-id :id} {:task "channel-send" :status :failed :run_id run-id
                                                       :started_at (ago 3) :ended_at (ago 3)
                                                       :task_details {:message "Slack API error: invalid_auth"}}
                   :model/TaskHistory {no-run-id :id} {:task "channel-send" :status :success
                                                       :started_at (ago 2) :ended_at (ago 2)}
                   :model/TaskHistory {gone-id :id}  {:task "channel-send" :status :success :run_id gone-run
                                                      :started_at (ago 1) :ended_at (ago 1)}
                   :model/TaskHistory {other-id :id} {:task "sync" :status :success
                                                      :started_at (ago 1) :ended_at (ago 1)}
                   :model/TaskHistory {old-id :id}   {:task "channel-send" :status :success :run_id run-id
                                                      :started_at (t/minus now (t/days 8))
                                                      :ended_at (t/minus now (t/days 8))}]
      (let [ours  #{send-id failed-id no-run-id gone-id other-id old-id}
            ids   (fn [filters] (map :id (filter (comp ours :id) (:rows (task-history/matching-rows filters 1000)))))]
        (testing "it reads the rows of the tasks since `since`, newest first, with their run and its entity name"
          (is (=? [{:id gone-id :run_id gone-run :run_type "subscription" :entity_type :dashboard :entity_name nil}
                   {:id no-run-id :run_id nil :run_type nil :entity_type nil :entity_id nil :entity_name nil}
                   {:id failed-id :task "channel-send" :status :failed :run_id run-id :run_type "alert"
                    :entity_type :card :entity_id card-id :notification_id 42 :entity_name "Toucan sightings"
                    :task_details {:message "Slack API error: invalid_auth"}}
                   {:id send-id :task "notification-send" :entity_name "Toucan sightings"}]
                  (filter (comp ours :id) (:rows (task-history/matching-rows {:tasks sends :since since} 1000))))))
        (testing "it narrows to a status"
          (is (= [failed-id] (ids {:tasks sends :since since :status :failed}))))
        (testing "it narrows to the start time: `since` included, `until` excluded"
          (is (= [old-id] (ids {:until since})))
          (is (= [no-run-id failed-id] (ids {:tasks sends :since (ago 3) :until (ago 1)}))))
        (testing "it narrows to the run, its type, its entity and its notification"
          (is (= [failed-id send-id old-id] (ids {:run-id run-id})))
          (is (= [gone-id] (ids {:run-types #{:subscription}})))
          (is (= [gone-id failed-id send-id old-id] (ids {:run-types #{:alert :subscription}})))
          (is (= [failed-id send-id old-id] (ids {:entity-type :card :entity-id card-id})))
          (is (= [failed-id send-id old-id] (ids {:notification-id 42 :run-types #{:alert}})))
          (is (= [gone-id] (ids {:notification-id 42 :run-types #{:subscription}}))))
        (testing "a notification id with no alert or subscription run type is refused, as it can name both"
          (is (thrown? clojure.lang.ExceptionInfo (ids {:notification-id 42})))
          (is (thrown? clojure.lang.ExceptionInfo (ids {:notification-id 42 :run-types #{:sync}})))
          (is (thrown? clojure.lang.ExceptionInfo (ids {:notification-id 42 :run-types #{:alert :subscription}}))))
        (testing "with no filter it reads the rows of every task"
          (is (= #{send-id failed-id no-run-id gone-id other-id old-id} (set (ids {})))))
        (testing "it reads at most `limit` rows, and counts all matches"
          (let [{:keys [total rows]} (task-history/matching-rows {:run-id run-id} 1)]
            (is (= 1 (count rows)))
            (is (= 3 total))))))))

(deftest matching-rows-entity-type-and-id-test
  (testing "the entity filters match the type and the id of the entity of the run, each on its own"
    (let [now (t/offset-date-time)
          run (fn [entity-type entity-id]
                {:run_type :alert :entity_type entity-type :entity_id entity-id :status :success :started_at now})
          row (fn [run-id] {:task "notification-send" :status :success :run_id run-id :started_at now :ended_at now})]
      (mt/with-temp [:model/TaskRun     {card-run :id}  (run :card 7)
                     :model/TaskRun     {dash-run :id}  (run :dashboard 7)
                     :model/TaskRun     {other-run :id} (run :card 8)
                     :model/TaskHistory {card-row :id}  (row card-run)
                     :model/TaskHistory {dash-row :id}  (row dash-run)
                     :model/TaskHistory {other-row :id} (row other-run)]
        (let [ours #{card-row dash-row other-row}
              ids  (fn [filters] (into #{} (comp (map :id) (filter ours)) (:rows (task-history/matching-rows filters 1000))))]
          (is (= #{card-row} (ids {:entity-type :card :entity-id 7})))
          (is (= #{dash-row} (ids {:entity-type :dashboard :entity-id 7})))
          (is (= #{card-row other-row} (ids {:entity-type :card})))
          (is (= #{card-row dash-row} (ids {:entity-id 7}))))))))

(deftest matching-rows-statements-do-not-grow-with-rows-test
  (testing "`with-entity-names` and `matching-rows` run the same statements for 2 and 6 rows"
    (mt/with-model-cleanup [:model/TaskHistory :model/TaskRun :model/Card :model/Dashboard]
      (let [since   (t/minus (t/offset-date-time) (t/days 1))
            entity  (fn [i]
                      (let [[entity-type model] (if (even? i) [:card :model/Card] [:dashboard :model/Dashboard])]
                        {:entity_type entity-type
                         :entity_id   (t2/insert-returning-pk! model (mt/with-temp-defaults model))}))
            rows    (vec (for [i (range 6)]
                           (let [{:keys [entity_type entity_id] :as e} (entity i)
                                 run-id (t2/insert-returning-pk!
                                         :model/TaskRun
                                         {:run_type    (if (= :card entity_type) :alert :subscription)
                                          :entity_type entity_type
                                          :entity_id   entity_id
                                          :status      :success
                                          :started_at  (t/offset-date-time)})]
                             (t2/insert! :model/TaskHistory {:task "channel-send" :status :success :run_id run-id
                                                             :started_at (t/offset-date-time)
                                                             :ended_at   (t/offset-date-time)})
                             e)))
            counted (fn [thunk] (events.tu/statement-count! #(doall (thunk))))]
        (counted #(task-run/with-entity-names (take 1 rows)))
        (is (= (counted #(task-run/with-entity-names (take 2 rows)))
               (counted #(task-run/with-entity-names rows))))
        (counted #(:rows (task-history/matching-rows {:since since} 1)))
        (is (= (counted #(:rows (task-history/matching-rows {:since since} 2)))
               (counted #(:rows (task-history/matching-rows {:since since} 6)))))))))
