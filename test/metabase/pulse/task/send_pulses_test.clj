(ns metabase.pulse.task.send-pulses-test
  (:require
   [clojure.set :as set]
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.triggers :as triggers]
   [java-time.api :as t]
   [metabase.channel.core :as channel]
   [metabase.driver :as driver]
   [metabase.notification.send :as notification.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.models.pulse-channel :as pulse-channel]
   [metabase.pulse.models.pulse-channel-test :as pulse-channel-test]
   [metabase.pulse.send :as pulse.send]
   [metabase.pulse.task.send-pulses :as task.send-pulses]
   [metabase.pulse.task.send-pulses-trigger :as task.send-pulses-trigger]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.util :as mt.util]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest clear-pulse-channels-test
  (pulse-channel-test/with-send-pulse-setup!
    (testing "Removes empty PulseChannel"
      (mt/with-temp [:model/Pulse        {pulse-id :id} {}
                     :model/PulseChannel _ {:pulse_id pulse-id}]
        (#'task.send-pulses/clear-pulse-channels-no-recipients! pulse-id)
        (is (= 0
               (t2/count :model/PulseChannel)))
        (is (:archived (t2/select-one :model/Pulse :id pulse-id)))))
    (testing "emails"
      (testing "keep if has PulseChannelRecipient"
        (mt/with-temp [:model/Pulse                 {pulse-id :id} {}
                       :model/PulseChannel          {pc-id :id} {:pulse_id     pulse-id
                                                                 :channel_type :email}
                       :model/PulseChannelRecipient _           {:user_id          (mt/user->id :rasta)
                                                                 :pulse_channel_id pc-id}]
          (#'task.send-pulses/clear-pulse-channels-no-recipients! pulse-id)
          (is (= 1
                 (t2/count :model/PulseChannel)))))
      (testing "keep if has external email"
        (mt/with-temp [:model/Pulse        {pulse-id :id} {}
                       :model/PulseChannel _ {:pulse_id     pulse-id
                                              :channel_type :email
                                              :details      {:emails ["test@metabase.com"]}}]
          (#'task.send-pulses/clear-pulse-channels-no-recipients! pulse-id)
          (is (= 1
                 (t2/count :model/PulseChannel)))))
      (testing "clear if no recipients"
        (mt/with-temp [:model/Pulse        {pulse-id :id} {}
                       :model/PulseChannel _ {:pulse_id     pulse-id
                                              :channel_type :email}]
          (#'task.send-pulses/clear-pulse-channels-no-recipients! pulse-id)
          (is (= 0
                 (t2/count :model/PulseChannel))))))
    (testing "slack"
      (testing "Has channel"
        (mt/with-temp [:model/Pulse        {pulse-id :id} {}
                       :model/PulseChannel _ {:pulse_id     pulse-id
                                              :channel_type :slack
                                              :details      {:channel "#test"}}]
          (#'task.send-pulses/clear-pulse-channels-no-recipients! pulse-id)
          (is (= 1
                 (t2/count :model/PulseChannel)))))
      (testing "No channel"
        (mt/with-temp [:model/Pulse        {pulse-id :id} {}
                       :model/PulseChannel _ {:pulse_id     pulse-id
                                              :channel_type :slack
                                              :details      {:channel nil}}]
          (#'task.send-pulses/clear-pulse-channels-no-recipients! pulse-id)
          (is (= 0
                 (t2/count :model/PulseChannel))))))
    (testing "http"
      (testing "do not clear if has a channel_id"
        (mt/with-temp [:model/Channel {channel-id :id} {:type :channel/metabase-test
                                                        :details {}}
                       :model/Pulse  {pulse-id :id} {}
                       :model/PulseChannel _ {:pulse_id     pulse-id
                                              :channel_id   channel-id
                                              :channel_type "http"}]
          (#'task.send-pulses/clear-pulse-channels-no-recipients! pulse-id)
          (is (= 1
                 (t2/count :model/PulseChannel)))))
      (testing "clear if there is no channel_id"
        (mt/with-temp [:model/Pulse  {pulse-id :id} {}
                       :model/PulseChannel _ {:pulse_id     pulse-id
                                              :channel_type :http}]
          (#'task.send-pulses/clear-pulse-channels-no-recipients! pulse-id)
          (is (= 0
                 (t2/count :model/PulseChannel))))))))

(def ^:private daily-at-1am
  {:schedule_type  "daily"
   :schedule_hour  1
   :schedule_day   nil
   :schedule_frame nil})

(def ^:private daily-at-6pm
  {:schedule_type  "daily"
   :schedule_hour  18
   :schedule_day   nil
   :schedule_frame nil})

(deftest send-pulse!*-delete-pcs-no-recipients-test
  (testing "send-pulse!* should delete PulseChannels and only send to enabled channels"
    (let [sent-channel-ids (atom #{})]
      (mt/with-dynamic-fn-redefs [pulse.send/send-pulse! (fn [_pulse-id & {:keys [channel-ids]}]
                                                           (swap! sent-channel-ids set/union channel-ids))]
        (mt/with-temp
          [:model/Pulse        {pulse :id}            {}
           :model/PulseChannel {pc :id}               (merge
                                                       {:pulse_id     pulse
                                                        :channel_type :slack
                                                        :details      {:channel "#random"}}
                                                       daily-at-1am)
           :model/PulseChannel {pc-disabled :id}      (merge
                                                       {:enabled      false
                                                        :pulse_id     pulse
                                                        :channel_type :slack
                                                        :details      {:channel "#random"}}
                                                       daily-at-1am)
           :model/PulseChannel {pc-no-recipient :id}  (merge
                                                       {:pulse_id     pulse
                                                        :channel_type :slack
                                                        :details      {}}
                                                       daily-at-1am)]
          (#'task.send-pulses/send-pulse!* pulse #{pc pc-disabled pc-no-recipient})
          (testing "only send to enabled channels that has recipients"
            (is (= #{pc} @sent-channel-ids)))
          (testing "channels that has no recipients are deleted"
            (is (false? (t2/exists? :model/PulseChannel :id pc-no-recipient)))))))))

(deftest send-pulse!*-skips-archived-dashboard-test
  (testing "a trigger firing for a trashed Dashboard sends nothing and records no task run"
    (let [sent-channel-ids (atom #{})]
      (mt/with-dynamic-fn-redefs [pulse.send/send-pulse! (fn [_pulse & {:keys [channel-ids]}]
                                                           (swap! sent-channel-ids set/union channel-ids))]
        (mt/with-temp [:model/Dashboard    {dash-id :id}  {}
                       :model/Pulse        {pulse-id :id} {:dashboard_id dash-id}
                       :model/PulseChannel {pc-id :id}    (merge {:pulse_id     pulse-id
                                                                  :channel_type :slack
                                                                  :details      {:channel "#random"}}
                                                                 daily-at-1am)]
          ;; keyed on the Dashboard rather than the Pulse: subscription runs are recorded this way on both the Pulse and
          ;; the Notification send paths
          (let [task-runs #(t2/select-pks-set :model/TaskRun :entity_type :dashboard :entity_id dash-id)]
            (try
              (t2/update! :model/Dashboard :id dash-id {:archived true})
              (#'task.send-pulses/send-pulse!* pulse-id #{pc-id})
              (is (= #{} @sent-channel-ids))
              (is (empty? (task-runs)))
              (testing "once the Dashboard is restored, the same fire sends and records a task run"
                (t2/update! :model/Dashboard :id dash-id {:archived false})
                (#'task.send-pulses/send-pulse!* pulse-id #{pc-id})
                (is (= #{pc-id} @sent-channel-ids))
                (is (= 1 (count (task-runs)))))
              (finally
                (t2/delete! :model/TaskHistory :run_id [:in (conj (task-runs) -1)])
                (t2/delete! :model/TaskRun :entity_type :dashboard :entity_id dash-id)))))))))

(defn- scheduled-send-run!
  "Send the scheduled subscription of a new Dashboard to an email and a Slack channel through the job's `send-pulse!`,
  and return the task run, whether its `notification_id` is the pulse id, and its `notification-send` statuses.
  `render!` replaces `channel/render-notification`. The job queues each channel send for a worker; here each send runs
  on the job's thread instead, so the run sees the sends end before the `send-pulse` row does."
  [render!]
  (notification.tu/with-notification-testing-setup!
    (mt/with-temp [:model/Dashboard    {dash-id :id}  {}
                   :model/Pulse        {pulse-id :id} {:dashboard_id dash-id}
                   :model/PulseChannel {email-id :id} (merge {:pulse_id     pulse-id
                                                              :channel_type :email
                                                              :details      {:emails ["foo@metabase.com"]}}
                                                             daily-at-1am)
                   :model/PulseChannel {slack-id :id} (merge {:pulse_id     pulse-id
                                                              :channel_type :slack
                                                              :details      {:channel "#general"}}
                                                             daily-at-1am)]
      (with-redefs [notification.send/send-notification-async! #'notification.send/send-notification-sync!
                    channel/render-notification                 render!
                    channel/send!                               (constantly nil)]
        (#'task.send-pulses/send-pulse! pulse-id #{email-id slack-id}))
      (let [run (t2/select-one :model/TaskRun :entity_type :dashboard :entity_id dash-id)]
        {:run       (:status run)
         :pulse-id? (= pulse-id (:notification_id run))
         :sends     (frequencies (t2/select-fn-vec :status :model/TaskHistory :run_id (:id run) :task "notification-send"))
         :ended?    (some? (:ended_at run))}))))

(deftest scheduled-send-run-status-test
  (mt/with-model-cleanup [:model/TaskRun :model/TaskHistory]
    (testing "a scheduled send to two channels records the run as success when both deliver (GDGT-3331)"
      (is (= {:run :success :pulse-id? true :sends {:success 2} :ended? true}
             (scheduled-send-run! (fn [& _] [{:stub-message true}])))))
    (testing "a scheduled send to two channels records the run as failed when the second channel fails after the first delivered (GDGT-3331)"
      ;; the channels come in the pulse's channel order, which the test does not fix, so fail the second render
      (let [renders (atom 0)]
        (is (= {:run :failed :pulse-id? true :sends {:success 1 :failed 1} :ended? true}
               (scheduled-send-run! (fn [& _]
                                      (if (= 1 (swap! renders inc))
                                        [{:stub-message true}]
                                        (throw (ex-info "second channel failed" {})))))))))))

(deftest send-pulse-job-failure-fails-run-test
  (testing "when the job's send fails before it queues any channel send, the job records the run as failed (GDGT-3331)"
    (mt/with-model-cleanup [:model/TaskRun :model/TaskHistory]
      (mt/with-temp [:model/Dashboard    {dash-id :id}  {}
                     :model/Pulse        {pulse-id :id} {:dashboard_id dash-id}
                     :model/PulseChannel {pc-id :id}    (merge {:pulse_id     pulse-id
                                                                :channel_type :slack
                                                                :details      {:channel "#general"}}
                                                               daily-at-1am)]
        (mt/with-dynamic-fn-redefs [pulse.send/send-pulse! (fn [& _] (throw (ex-info "send failed" {})))]
          (#'task.send-pulses/send-pulse! pulse-id #{pc-id}))
        (let [run (t2/select-one :model/TaskRun :entity_type :dashboard :entity_id dash-id)]
          (is (= :failed (:status run)))
          (is (some? (:ended_at run)))
          (is (= [:failed] (t2/select-fn-vec :status :model/TaskHistory :run_id (:id run) :task "send-pulse"))))))))

(deftest dashboard-archived?-test
  (mt/with-temp [:model/Dashboard {live-id :id}     {}
                 :model/Dashboard {archived-id :id} {:archived true}]
    (is (false? (pulse.db/dashboard-archived? live-id)))
    (is (true? (pulse.db/dashboard-archived? archived-id)))
    (testing "a Pulse with no Dashboard, or a missing Dashboard, is not archived"
      (is (false? (pulse.db/dashboard-archived? nil)))
      (is (false? (pulse.db/dashboard-archived? Integer/MAX_VALUE))))))

(deftest init-dashboard-subscription-triggers!-group-runs-test
  (testing "a SendPulse trigger will send pulse to channels that have the same schedueld time"
    (pulse-channel-test/with-send-pulse-setup!
      (mt/with-temp
        [:model/Dashboard    {dash-id :id} {}
         :model/Pulse        {pulse-1 :id} {:dashboard_id dash-id}
         :model/PulseChannel {pc-1-1 :id}  (merge
                                            {:pulse_id     pulse-1
                                             :channel_type :slack
                                             :details      {:channel "#random"}}
                                            daily-at-1am)
         :model/PulseChannel {pc-1-2 :id}  (merge
                                            {:pulse_id     pulse-1
                                             :channel_type :slack
                                             :details      {:channel "#general"}}
                                            daily-at-1am)
         :model/Pulse        {pulse-2 :id} {:dashboard_id dash-id}
         :model/PulseChannel {pc-2-1 :id}  (merge
                                            {:pulse_id     pulse-2
                                             :channel_type :slack
                                             :details      {:channel "#random"}}
                                            daily-at-1am)
         :model/PulseChannel {pc-2-2 :id}  (merge
                                            {:pulse_id     pulse-2
                                             :channel_type :slack
                                             :details      {:channel "#general"}}
                                            daily-at-6pm)
         :model/PulseChannel {_pc-2-3 :id} (merge
                                            {:enabled     false
                                             :pulse_id     pulse-2
                                             :channel_type :slack
                                             :details      {:channel "#general"}}
                                            daily-at-6pm)
         :model/Pulse        {pulse-3 :id} {:dashboard_id dash-id}
         :model/PulseChannel {pc-3-1 :id}  (merge
                                            {:enabled      true
                                             :pulse_id     pulse-3
                                             :channel_type :slack
                                             :details      {:channel "#general"}}
                                            daily-at-6pm)
         ;; pulse of archived dashboard shouldn't be scheduled
         :model/Dashboard    {dash-id-2 :id} {:archived true}
         :model/Pulse        {pulse-4 :id}   {:dashboard_id dash-id-2}
         :model/PulseChannel {_pc-4-1 :id}   (merge
                                              {:enabled      true
                                               :pulse_id     pulse-4
                                               :channel_type :slack
                                               :details      {:channel "#general"}}
                                              daily-at-6pm)]
        (let [all-send-pulse-triggers #(set/union
                                        (pulse-channel-test/send-pulse-triggers pulse-1)
                                        (pulse-channel-test/send-pulse-triggers pulse-2)
                                        (pulse-channel-test/send-pulse-triggers pulse-3)
                                        (pulse-channel-test/send-pulse-triggers pulse-4))]
          ;; delete all triggers created by PulseChanne hooks
          (doseq [trigger-info (all-send-pulse-triggers)]
            (task/delete-trigger! (triggers/key (:key trigger-info))))
          (testing "sanity check that there are no triggers"
            (is (empty? (all-send-pulse-triggers))))
          (testing "init-send-pulse-triggers! should create triggers for each pulse-channel"
            (#'task.send-pulses-trigger/init-dashboard-subscription-triggers!)
            (is (=? #{(pulse-channel-test/pulse->trigger-info pulse-1 daily-at-1am [pc-1-1 pc-1-2])
                      ;; pc-2-1 has the same schedule as pc-1-1 and pc-1-2 but it's not on the same trigger because it's a
                      ;; different schedule
                      (pulse-channel-test/pulse->trigger-info pulse-2 daily-at-1am [pc-2-1])
                      ;; there is no pc-2--3 because it's disabled
                      (pulse-channel-test/pulse->trigger-info pulse-2 daily-at-6pm [pc-2-2])
                      (pulse-channel-test/pulse->trigger-info pulse-3 daily-at-6pm [pc-3-1])}
                    (all-send-pulse-triggers)))))))))

(deftest init-dashboard-subscription-triggers-repairs-timezone-test
  (testing "startup moves an existing trigger whose timezone is out of date"
    (mt/with-temporary-setting-values [driver/report-timezone "UTC"]
      (pulse-channel-test/with-send-pulse-setup!
        (mt/with-model-cleanup [:model/PulseChannel]
          (mt/with-temp [:model/Dashboard {dash-id :id}  {}
                         :model/Pulse     {pulse-id :id} {:dashboard_id dash-id}]
            (pulse-channel/create-pulse-channels! [(merge {:pulse_id     pulse-id
                                                           :channel_type :slack
                                                           :enabled      true
                                                           :details      {:channel "#random"}}
                                                          daily-at-6pm)])
            (let [trigger #(first (pulse-channel-test/send-pulse-triggers pulse-id :additional-keys [:timezone]))
                  before  (trigger)]
              (is (= "UTC" (:timezone before)))
              ;; an environment variable changes the timezone without a save, so nothing moves the triggers
              (mt/with-temp-env-var-value! [mb-report-timezone "America/Los_Angeles"]
                (is (= "UTC" (:timezone (trigger))))
                (task.send-pulses-trigger/init-dashboard-subscription-triggers!)
                (is (= (assoc before :timezone "America/Los_Angeles")
                       (trigger)))))))))))

(deftest send-pulses-exceed-thread-pool-test
  (testing "test that if we have more send-pulse triggers than the number of available threads, all channels will still be sent"
    (pulse-channel-test/with-send-pulse-setup!
      (mt/with-model-cleanup [:model/Pulse]
        (let [sent-channel-ids (atom #{})]
          ;; with-redefs (cross-thread): quartz scheduler threads don't inherit *local-redefs*
          ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
          #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
          (with-redefs [;; run the job every second
                        u.cron/schedule-map->cron-string (constantly "* * * 1/1 * ? *")
                        ;; quartz scheduler threads don't inherit *local-redefs*, so we have to swap the
                        ;; root — see dynamic-redefs.clj docstring
                        task.send-pulses/send-pulse!     (fn [_pulse-id channel-ids]
                                                           (swap! sent-channel-ids set/union channel-ids))]
            (let [pc-count  (+ 2 mt.util/in-memory-scheduler-thread-count)
                  pulse-ids (t2/insert-returning-pks! :model/Pulse
                                                      (repeat pc-count {:creator_id (mt/user->id :rasta)
                                                                        :name       (mt/random-name)}))
                  pc-ids    (mapv :id (pulse-channel/create-pulse-channels!
                                       (mapv #(merge {:pulse_id     %
                                                      :channel_type :slack
                                                      :enabled      true
                                                      :details      {:channel "#random"}}
                                                     daily-at-6pm)
                                             pulse-ids)))]
              (testing "sanity check that we have the correct number of triggers and no channel has been sent yet"
                (is (= pc-count (->> pulse-ids (map pulse-channel-test/send-pulse-triggers) (apply set/union) count))))
              (testing "make sure that all channels will be sent even though number of jobs exceed the thread pool"
                (u/poll {:thunk      (fn [] @sent-channel-ids)
                         :done?      #(= pc-count (count %))
                         :timeout-ms 3000})
                (is (= (set pc-ids) @sent-channel-ids))))))))))

(deftest send-pulse-skip-alert-test
  (testing "alerts should not be sent even if they have triggers (#63189)"
    (mt/test-helpers-set-global-values!
      (pulse-channel-test/with-send-pulse-setup!
        (mt/with-model-cleanup [:model/Pulse :model/PulseChannel]
          (notification.tu/with-captured-channel-send!
            (let [sent-pulse-ids (atom #{})
                  send-pulse-called (atom 0)
                  original-send-pulse!* (mt/original-fn #'task.send-pulses/send-pulse!*)]
              ;; quartz scheduler threads don't inherit *local-redefs*, so we have to swap the
              ;; root — see dynamic-redefs.clj docstring
              ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
              #_{:clj-kondo/ignore [:metabase/prefer-with-dynamic-fn-redefs]}
              (with-redefs [;; run the job every second - must be before creating PulseChannel
                            u.cron/schedule-map->cron-string (constantly "* * * 1/1 * ? *")
                            task.send-pulses/send-pulse!*    (fn [pulse-id channel-ids]
                                                               (swap! send-pulse-called inc)
                                                               (original-send-pulse!* pulse-id channel-ids))
                            pulse.send/send-pulse! (fn [pulse-id & _args]
                                                     (swap! sent-pulse-ids conj pulse-id))]
                (mt/with-temp [:model/Pulse {pulse-id :id} {:creator_id      (mt/user->id :rasta)
                                                            :name            (mt/random-name)
                                                            :alert_condition "rows"}]
                  (:id (first (pulse-channel/create-pulse-channels! [(merge {:pulse_id     pulse-id
                                                                             :channel_type :slack
                                                                             :enabled      true
                                                                             :details      {:channel "#random"}}
                                                                            daily-at-6pm)])))
                  (testing "trigger exists after creation"
                    (is (= 1 (count (pulse-channel-test/send-pulse-triggers pulse-id)))))
                  (testing "waiting for cron job to fire"
                    (is (u/poll {:thunk      #(pos? @send-pulse-called)
                                 :done?      identity
                                 :timeout-ms 5000})
                        "send-pulse!* was never called - cron job may not be firing"))
                  (testing "alert was not sent (no call to pulse.send/send-pulse!)"
                    (is (empty? @sent-pulse-ids))))))))))))

(def ^:private daily-at-8am
  {:schedule_type  "daily"
   :schedule_hour  8
   :schedule_day   nil
   :schedule_frame nil})

(defn- send-pusle-triggers-next-fire-time
  [pulse-id]
  (first (map :next-fire-time (pulse-channel-test/send-pulse-triggers pulse-id :additional-keys [:next-fire-time]))))

(defn next-fire-hour
  [expected-hour]
  (let [now       (t/offset-date-time (t/zone-offset 0))
        next-day? (>= (.getHour now) expected-hour)]
    (cond-> (t/offset-date-time (.getYear now)
                                (.. now getMonth getValue)
                                (.getDayOfMonth now)
                                expected-hour
                                0 0 0 (t/zone-offset 0))
      ;; if the current hour is greater than the expected hour, then it should be fired tomorrow
      next-day? (t/plus (t/days 1))
      true      t/java-date)))

(deftest send-pulse-trigger-respect-report-timezone-test
  (pulse-channel-test/with-send-pulse-setup!
    (mt/with-temporary-setting-values [report-timezone "Asia/Ho_Chi_Minh" #_utc+7]
      (mt/with-temp [:model/Pulse {pulse :id} {}]
        (mt/with-model-cleanup [:model/PulseChannel]
          (:id (first (pulse-channel/create-pulse-channels! [(merge
                                                              {:pulse_id     pulse
                                                               :channel_type :slack
                                                               :enabled      true
                                                               :details      {:channel "#random"}}
                                                              daily-at-8am)])))
          ;; if its want to be fired at 8 am utc+7, then it should be fired at 1am utc
          (is (= (next-fire-hour 1)
                 (send-pusle-triggers-next-fire-time pulse))))))
    (mt/with-temporary-setting-values [report-timezone "UTC"]
      (mt/with-temp [:model/Pulse {pulse :id} {}]
        (mt/with-model-cleanup [:model/PulseChannel]
          (:id (first (pulse-channel/create-pulse-channels! [(merge
                                                              {:pulse_id     pulse
                                                               :channel_type :slack
                                                               :enabled      true
                                                               :details      {:channel "#random"}}
                                                              daily-at-8am)])))
          (is (= (next-fire-hour 8)
                 (send-pusle-triggers-next-fire-time pulse))))))))

(deftest change-report-timezone-will-update-triggers-timezone-test
  (pulse-channel-test/with-send-pulse-setup!
    (mt/discard-setting-changes [report-timezone]
      (mt/with-temp [:model/Pulse {pulse :id} {}]
        (mt/with-model-cleanup [:model/PulseChannel]
          (let [pc (:id (first (pulse-channel/create-pulse-channels! [(merge
                                                                       {:pulse_id     pulse
                                                                        :channel_type :slack
                                                                        :enabled      true
                                                                        :details      {:channel "#random"}}
                                                                       daily-at-8am)])))]
            (testing "Sanity check"
              (is (= #{(assoc (pulse-channel-test/pulse->trigger-info pulse daily-at-8am #{pc})
                              :timezone "UTC"
                              :next-fire-time (next-fire-hour 8))}
                     (pulse-channel-test/send-pulse-triggers pulse :additional-keys [:next-fire-time :timezone]))))
            (driver/report-timezone! "Asia/Ho_Chi_Minh")
            (testing "changing report timezone will change the timezone and fire time of the trigger"
              (is (= #{(assoc (pulse-channel-test/pulse->trigger-info pulse daily-at-8am #{pc})
                              :timezone "Asia/Ho_Chi_Minh"
                              :next-fire-time (next-fire-hour 1))}
                     (pulse-channel-test/send-pulse-triggers pulse :additional-keys [:next-fire-time :timezone]))))))))))

(deftest init-send-pulse-triggers-idempotent-test
  (pulse-channel-test/with-send-pulse-setup!
    (mt/with-temp-scheduler!
      (task/init! ::task.send-pulses/SendPulses)
      (mt/with-temp
        [:model/Dashboard {dash-id :id}  {}
         :model/Pulse     {pulse-id :id} {:dashboard_id dash-id}]
        (mt/with-model-cleanup [:model/PulseChannel]
          (:id (first (pulse-channel/create-pulse-channels! [(merge
                                                              {:pulse_id     pulse-id
                                                               :channel_type :slack
                                                               :enabled      true
                                                               :details      {:channel "#random"}}
                                                              daily-at-1am)])))
          (let [pulse-triggers (pulse-channel-test/send-pulse-triggers pulse-id)]
            (testing "sanity check that it has triggers to begin with"
              (is (not-empty pulse-triggers)))
            (testing "init send pulse triggers are idempotent if the pulse channel doesn't change"
              (#'task.send-pulses-trigger/init-dashboard-subscription-triggers!)
              (is (= pulse-triggers (pulse-channel-test/send-pulse-triggers pulse-id))))))))))

(deftest init-send-pulse-triggers-skip-alert-test
  (pulse-channel-test/with-send-pulse-setup!
    (mt/with-temp-scheduler!
      (task/init! ::task.send-pulses/SendPulses)
      (mt/with-temp
        [:model/Pulse        {pulse-id :id} {:alert_condition "goal"}
         :model/PulseChannel {pc-id :id}    (merge
                                             {:pulse_id     pulse-id
                                              :channel_type :slack
                                              :details      {:channel "#random"}}
                                             daily-at-1am)]
        (is (not (contains? (set (map :id (#'task.send-pulses-trigger/active-dashsub-pcs))) pc-id)))))))
