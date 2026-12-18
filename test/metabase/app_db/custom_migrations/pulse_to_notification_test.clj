(ns ^{:clj-kondo/config '{:linters {:unresolved-symbol {:exclude [(metabase.app-db.custom-migrations.pulse-to-notification-test/with-subscriptions-setup! [dash-id card-id])]}}}}
 metabase.app-db.custom-migrations.pulse-to-notification-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.schedule.cron :as cron]
   [clojurewerkz.quartzite.scheduler :as qs]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.custom-migrations.pulse-to-notification :as pulse-to-notification]
   [metabase.app-db.custom-migrations.util :as custom-migrations.util]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [metabase.util.json :as json]
   [toucan2.core :as t2])
  (:import
   (java.sql SQLException SQLTransientConnectionException)))

(set! *warn-on-reflection* true)

(defn- sort-handlers
  [notiification]
  (update notiification :handler #(sort-by :channel_type %)))

(def ^:private send-pulse-job-key
  "metabase.task.send-pulses.send-pulse.job")

(defn- add-send-pulse-job!
  "Add a durable stand-in for the legacy SendPulse job, which held the triggers the migration deletes."
  []
  (task/add-job! (jobs/build
                  (jobs/of-type (Class/forName "metabase.task.job_factory.NoOpJob"))
                  (jobs/with-identity (jobs/key send-pulse-job-key))
                  (jobs/store-durably))))

(defn- add-send-pulse-trigger!
  "Add the stand-in SendPulse trigger of the pulse `pulse-id` for the schedule of the channel `pc`, keyed as the legacy
  scheduler keyed it. Channels of a pulse on the same schedule share one trigger."
  [pulse-id pc]
  (let [cron-str (u.cron/schedule-map->cron-string (select-keys pc u.cron/schedule-keys))
        key      (triggers/key (format "metabase.task.send-pulse.trigger.%d.%s" pulse-id (str/replace cron-str " " "_")))]
    (when-not (qs/get-trigger (task/scheduler) key)
      (task/add-trigger! (triggers/build
                          (triggers/with-identity key)
                          (triggers/for-job send-pulse-job-key)
                          (triggers/using-job-data {"pulse-id" pulse-id})
                          (triggers/with-schedule (cron/cron-schedule cron-str)))))))

(defn- send-pulse-triggers
  "The stand-in SendPulse triggers of the pulse `pulse-id`."
  [pulse-id]
  (filter #(= pulse-id (get-in % [:data "pulse-id"]))
          (:triggers (task/job-info send-pulse-job-key))))

(defn- do-with-pulse-cleanup
  "Call `f`, then delete the rows of the pulse table it added, and what they cascade to."
  [f]
  (let [max-id (or (:max-id (t2/query-one {:select [[[:max :id] :max-id]] :from [:pulse]})) 0)]
    (try
      (f)
      (finally
        (t2/delete! :pulse :id [:> max-id])))))

(defmacro with-test-setup!
  [& body]
  `(do-with-pulse-cleanup
    (fn []
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp-scheduler!
          (add-send-pulse-job!)
          ~@body)))))

(defn migrate-alert!
  [scheduler pulse-id]
  (->> (#'pulse-to-notification/alert->notification! scheduler (t2/select-one :pulse :id pulse-id))
       (map :id)
       (map (partial t2/select-one :model/Notification))
       (map models.notification/hydrate-notification)
       (map sort-handlers)))

(def schedule-daily-6-am
  {:schedule_type "daily"
   :schedule_hour 6})

(def timestamp-now
  {:created_at [:now]
   :updated_at [:now]})

(def cron-daily-6-am
  "0 0 6 * * ? *")

(defn- add-timestamp
  [x]
  (if (sequential? x)
    (map #(merge timestamp-now %) x)
    (merge timestamp-now x)))

(defn- insert-raw-channel!
  "Insert a pulse channel without the model, so it can hold what the model refuses."
  [pulse-id props]
  (t2/insert-returning-pk! :pulse_channel
                           (merge schedule-daily-6-am
                                  timestamp-now
                                  {:pulse_id     pulse-id
                                   :channel_type "email"
                                   :enabled      true
                                   :entity_id    (u/generate-nano-id)}
                                  props
                                  {:details (encryption/maybe-encrypt (json/encode (:details props {})))})))

(defn- create-pulse!
  [pulse pulse-cards pcs+recipients]
  (let [pulse-id (t2/insert-returning-pk! :pulse (assoc (add-timestamp pulse) :entity_id (u/generate-nano-id) :worktree_id (mdb/worktree-id)))]
    (t2/insert! :pulse_card (map #(assoc % :pulse_id pulse-id :entity_id (u/generate-nano-id)) pulse-cards))
    (doseq [pcr pcs+recipients]
      (let [pc    (-> pcr (assoc :pulse_id pulse-id) (dissoc :recipients) add-timestamp)
            pc-id (insert-raw-channel! pulse-id pc)]
        (add-send-pulse-trigger! pulse-id pc)
        (when (seq (:recipients pcr))
          (t2/insert! :pulse_channel_recipient (map #(assoc % :pulse_channel_id pc-id) (:recipients pcr))))))
    pulse-id))

(defn create-alert!
  [alert-prop card-id pcs+recipients]
  (create-pulse! (merge {:alert_condition "rows"
                         :skip_if_empty   true
                         :name            (mt/random-name)
                         :parameters      "{}"
                         :creator_id      (mt/user->id :crowberto)}
                        alert-prop)
                 [{:card_id  card-id
                   :position 0}]
                 (map #(merge schedule-daily-6-am {:details {}} %) pcs+recipients)))

(deftest migrate-alert-test
  (testing "basic alert migration"
    (with-test-setup!
      (mt/with-temp [:model/Card {card-id :id} {}]
        (testing "has one subscription, one email handler with one recipient"
          (let [alert-id (create-alert! {} card-id [{:channel_type "email"
                                                     :recipients  [{:user_id (mt/user->id :rasta)}]}])
                alert    (t2/select-one :pulse :id alert-id)
                alert-triggers (send-pulse-triggers alert-id)
                notification (first (migrate-alert! (task/scheduler) alert-id))]
            (testing "sanity check that there is a trigger for the alert to begin with"
              (is (= 1 (count alert-triggers)))
              (testing "after the migration it got deleted"
                (is (zero? (count (send-pulse-triggers alert-id))))))
            (is (=? {:payload_type :notification/card
                     :active       true
                     :creator_id   (mt/user->id :crowberto)
                     :subscriptions [{:type          :notification-subscription/cron
                                      :cron_schedule cron-daily-6-am}]
                     :handlers      [{:channel_type :channel/email
                                      :recipients   [{:type :notification-recipient/user
                                                      :user_id (mt/user->id :rasta)}]}]
                     :created_at   (:created_at alert)
                     :updated_at   (:updated_at alert)}
                    notification))))))))

(deftest migrate-alert-http-test
  (testing "migrate alert with http channel"
    (with-test-setup!
      (mt/with-temp [:model/Card {card-id :id} {}
                     :model/Channel {channel-id :id} {}]
        (let [alert-id (create-alert! {} card-id [{:channel_type "http"
                                                   :channel_id   channel-id}])
              notification (first (migrate-alert! (task/scheduler) alert-id))]
          (is (=? {:payload_type :notification/card
                   :payload      {:card_id        card-id
                                  :send_once      false
                                  :send_condition :has_result}
                   :active       true
                   :creator_id   (mt/user->id :crowberto)
                   :subscriptions [{:type          :notification-subscription/cron
                                    :cron_schedule cron-daily-6-am}]
                   :handlers      [{:channel_type :channel/http
                                    :channel_id   channel-id}]}
                  notification)))))))

(deftest migrate-alert-multiple-channels-test
  (testing "migrate alert with multiple channels 1 slack, 1 email with 1 external recipient and one user, 1 disabled email, one http"
    (with-test-setup!
      (mt/with-temp [:model/Card {card-id :id} {}
                     :model/Channel {channel-id :id} {:type    "channel/http"
                                                      :details {:url "https://example.com/hook", :auth-method "none"}}]
        (let [alert-id (create-alert! {} card-id [{:channel_type "email"
                                                   :enabled      true
                                                   :details      {:emails ["ngoc@metabase.com"]}
                                                   :recipients   [{:user_id (mt/user->id :rasta)}]}
                                                  {:channel_type "slack"
                                                   :enabled      true
                                                   :details      {:channel "#test-channel"}}
                                                  {:channel_type "http"
                                                   :enabled      true
                                                   :channel_id   channel-id}
                                                  {:channel_type "email"
                                                   :enabled      false
                                                   :recipients   [{:user_id (mt/user->id :crowberto)}]}])
              notification (first (migrate-alert! (task/scheduler) alert-id))]
          (testing "are correctly migrated, the disabled channel is not migrated"
            (is (=? {:payload_type :notification/card
                     :active       true
                     :creator_id   (mt/user->id :crowberto)
                     :subscriptions [{:type          :notification-subscription/cron
                                      :cron_schedule cron-daily-6-am}]
                     :handlers      [{:channel_type :channel/email
                                      :recipients   [{:type    :notification-recipient/user
                                                      :user_id (mt/user->id :rasta)}
                                                     {:type    :notification-recipient/raw-value
                                                      :details {:value "ngoc@metabase.com"}}]}
                                     {:channel_type :channel/slack
                                      :recipients   [{:type    :notification-recipient/raw-value
                                                      :details {:value "#test-channel"}}]}
                                     {:channel_type :channel/http
                                      :channel_id   channel-id}]}
                    notification))))))))

(deftest migrate-alert-send-condition-test
  (testing "migrate alert with different send conditions"
    (with-test-setup!
      (mt/with-temp [:model/Card {card-id :id} {}]
        (doseq [{:keys [expected alert-props]} [{:expected    {:send_condition :has_result
                                                               :send_once      false}
                                                 :alert-props {:alert_condition "rows"
                                                               :alert_above_goal nil
                                                               :alert_first_only false}}
                                                {:expected    {:send_condition :goal_above
                                                               :send_once       false}
                                                 :alert-props {:alert_condition "goal"
                                                               :alert_above_goal true
                                                               :alert_first_only false}}
                                                {:expected    {:send_condition :goal_below
                                                               :send_once       true}
                                                 :alert-props {:alert_condition "goal"
                                                               :alert_above_goal false
                                                               :alert_first_only true}}]]
          (testing (format "testing %s condition" alert-props)
            (let [alert-id (create-alert! alert-props card-id [{:channel_type "email"
                                                                :recipients  [{:user_id (mt/user->id :rasta)}]}])
                  notification (first (migrate-alert! (task/scheduler) alert-id))]
              (is (=? {:payload_type :notification/card
                       :payload      (merge {:card_id card-id} expected)
                       :active       true
                       :creator_id   (mt/user->id :crowberto)}
                      notification)))))))))

;;; ------------------------------------------- Dashboard subscriptions -------------------------------------------

(defmacro ^:private with-subscriptions-setup!
  "Run `body` with a temporary dashboard `dash-id` and card `card-id`, and a scheduler with the stand-in SendPulse job."
  [[dash-id card-id] & body]
  `(with-test-setup!
     (mt/with-temp [:model/Dashboard {~dash-id :id} {}
                    :model/Card      {~card-id :id} {}]
       ~@body)))

(defn- create-subscription!
  "Insert the pulse of a dashboard subscription with its cards and channels. A channel with `:raw?` is inserted
  without the model, so it can hold what the model refuses."
  [dash-id props pulse-cards pcs+recipients]
  (create-pulse! (merge {:name         (mt/random-name)
                         :parameters   "[]"
                         :dashboard_id dash-id
                         :creator_id   (mt/user->id :crowberto)}
                        props)
                 pulse-cards
                 (map #(merge schedule-daily-6-am {:details {}} %) pcs+recipients)))

(defn- migrate!
  "Run the migration and delete the triggers it returns, as the changeset does. Return the outcome of each pulse, by
  pulse id."
  []
  (let [outcomes (atom {})
        {:keys [trigger-keys]}
        (mt/with-dynamic-fn-redefs [pulse-to-notification/migrate-pulse!
                                    (fn [pulse ctx]
                                      (let [result ((mt/original-fn #'pulse-to-notification/migrate-pulse!) pulse ctx)]
                                        (swap! outcomes assoc (:id pulse) (:outcome result))
                                        result))]
          (#'pulse-to-notification/migrate-subscriptions!))]
    (run! #(qs/delete-trigger (task/scheduler) %) trigger-keys)
    @outcomes))

(defn- migrated-rows
  "The rows of the notification tables migrated from the pulses `pulse-ids`, by table."
  [pulse-ids]
  (let [select   (fn [table column ids]
                   (when (seq ids)
                     (t2/select table column [:in ids] {:order-by [[:id :asc]]})))
        nds      (select :notification_dashboard :legacy_pulse_id pulse-ids)
        ns*      (when (seq nds)
                   (t2/select :notification :payload_type "notification/dashboard" :payload_id [:in (map :id nds)]
                              {:order-by [[:id :asc]]}))
        handlers (select :notification_handler :notification_id (map :id ns*))]
    {:notification                ns*
     :notification_dashboard      nds
     :notification_dashboard_card (select :notification_dashboard_card :notification_dashboard_id (map :id nds))
     :notification_subscription   (select :notification_subscription :notification_id (map :id ns*))
     :notification_handler        handlers
     :notification_recipient      (select :notification_recipient :notification_handler_id (map :id handlers))}))

(defn- notifications-of
  "The hydrated notifications migrated from the pulse `pulse-id`, by id."
  [pulse-id]
  (->> (t2/select :notification_dashboard :legacy_pulse_id pulse-id {:order-by [[:id :asc]]})
       (map #(t2/select-one :model/Notification :payload_type :notification/dashboard :payload_id (:id %)))
       (map models.notification/hydrate-notification)))

(defn- pulse-rows
  "Every row of the tables of the pulse `pulse-id`."
  [pulse-id]
  (let [pc-ids (t2/select-fn-vec :id :pulse_channel :pulse_id pulse-id)]
    {:pulse                   (t2/select :pulse :id pulse-id)
     :pulse_card              (t2/select :pulse_card :pulse_id pulse-id {:order-by [:id]})
     :pulse_channel           (t2/select :pulse_channel :pulse_id pulse-id {:order-by [:id]})
     :pulse_channel_recipient (when (seq pc-ids)
                                (t2/select :pulse_channel_recipient :pulse_channel_id [:in pc-ids] {:order-by [:id]}))}))

(deftest migrate-subscription-basic-test
  (testing "a subscription with every option becomes one dashboard notification that hydrates"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription!
                      dash-id
                      {:skip_if_empty true
                       :disable_links true
                       :created_at    #t "2024-03-01T10:00:00Z"
                       :updated_at    #t "2024-03-02T11:00:00Z"
                       :parameters    (json/encode [{:id "p1" :type "category" :value ["a"]}])}
                      [{:card_id card-id :position 0 :include_csv true :include_xls false :format_rows false}]
                      [{:channel_type "email"
                        :details      {:emails          ["ngoc@metabase.com"]
                                       :subject         "Weekly numbers"
                                       :attachment_only true}
                        :recipients   [{:user_id (mt/user->id :rasta)}]}])
            pulse    (t2/select-one :pulse :id pulse-id)]
        (migrate!)
        (let [[notification :as notifications] (notifications-of pulse-id)]
          (is (= 1 (count notifications)))
          (is (=? {:payload_type  :notification/dashboard
                   :active        true
                   :creator_id    (mt/user->id :crowberto)
                   :payload       {:dashboard_id dash-id
                                   :skip_if_empty true
                                   :disable_links true
                                   :parameters    [{:id "p1" :value ["a"]}]
                                   :dashboard_subscription_dashcards
                                   [{:card_id card-id :include_csv true :include_xls false :format_rows false}]}
                   :subscriptions [{:type          :notification-subscription/cron
                                    :cron_schedule cron-daily-6-am}]
                   :handlers      [{:channel_type :channel/email
                                    :active       true
                                    :details      {:subject "Weekly numbers" :attachment_only true :include_pdf false}
                                    :recipients   [{:type    :notification-recipient/user
                                                    :user_id (mt/user->id :rasta)}
                                                   {:type    :notification-recipient/raw-value
                                                    :details {:value "ngoc@metabase.com"}}]}]}
                  notification))
          (testing "the pulse's id, creator and timestamps are on the rows"
            (let [row (t2/select-one :notification :id (:id notification))]
              (is (= pulse-id (t2/select-one-fn :legacy_pulse_id :notification_dashboard :id (:payload_id row))))
              (is (= [(:created_at pulse) (:updated_at pulse)]
                     [(:created_at row) (:updated_at row)])))))))))

(deftest migrate-subscription-sends-test
  (testing "a migrated notification sends an email to its recipient"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}]
                                           [{:channel_type "email"
                                             :recipients   [{:user_id (mt/user->id :rasta)}]}])]
        (migrate!)
        (let [sent (notification.tu/with-captured-channel-send!
                     (notification/send-notification! (first (notifications-of pulse-id))
                                                      :notification/sync? true))]
          (is (= 1 (count (:channel/email sent)))))))))

(defn- email-channel
  [& {:as props}]
  (merge {:channel_type "email" :recipients [{:user_id (mt/user->id :rasta)}]} props))

(deftest migrate-subscription-split-by-schedule-test
  (testing "a pulse with channels on different schedules becomes one notification for each schedule"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription!
                      dash-id {} [{:card_id card-id :position 0}]
                      [(email-channel)
                       (email-channel :schedule_hour 7 :recipients [{:user_id (mt/user->id :crowberto)}])
                       {:channel_type "slack" :details {:channel "#general"}}])]
        (migrate!)
        (let [notifications (notifications-of pulse-id)]
          (is (= 2 (count notifications)))
          (is (= #{cron-daily-6-am "0 0 7 * * ? *"}
                 (set (map (comp :cron_schedule first :subscriptions) notifications))))
          (is (= [#{:channel/email :channel/slack} #{:channel/email}]
                 (->> notifications
                      (sort-by (comp :cron_schedule first :subscriptions))
                      (map #(set (map :channel_type (:handlers %)))))))
          (is (= 2 (t2/count :notification_dashboard :legacy_pulse_id pulse-id)))
          (testing "each has its own copy of the cards"
            (is (= [1 1] (map #(count (get-in % [:payload :dashboard_subscription_dashcards])) notifications)))))))))

(deftest migrate-subscription-split-by-cron-test
  (testing "channels on different crons of the same kind become one notification each"
    (doseq [schedules [[{:schedule_type "weekly" :schedule_hour 8 :schedule_day "mon"}
                        {:schedule_type "weekly" :schedule_hour 8 :schedule_day "tue"}]
                       [{:schedule_type "monthly" :schedule_hour 8 :schedule_frame "first"}
                        {:schedule_type "monthly" :schedule_hour 8 :schedule_frame "last"}]]]
      (testing (pr-str schedules)
        (with-subscriptions-setup! [dash-id card-id]
          (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}]
                                               (map #(merge (email-channel) %) schedules))]
            (migrate!)
            (is (= (set (map #'pulse-to-notification/subscription-cron schedules))
                   (set (map (comp :cron_schedule first :subscriptions) (notifications-of pulse-id)))))
            (is (= 2 (count (notifications-of pulse-id))))))))))

(deftest migrate-subscription-leftover-schedule-fields-test
  (testing "channels whose schedules differ only in fields their kind ignores share one notification"
    (doseq [[schedules cron] [[[{:schedule_hour 6}
                                {:schedule_hour 6 :schedule_day "mon" :schedule_frame "first"}]
                               cron-daily-6-am]
                              [[{:schedule_hour nil} {:schedule_hour 0}]
                               "0 0 0 * * ? *"]
                              [[{:schedule_type "hourly" :schedule_hour nil}
                                {:schedule_type "hourly" :schedule_hour 3 :schedule_day "mon"}]
                               "0 0 * * * ? *"]]]
      (testing (pr-str schedules)
        (with-subscriptions-setup! [dash-id card-id]
          (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}] [])]
            (doseq [schedule schedules]
              (insert-raw-channel! pulse-id (assoc schedule :details {:emails ["a@metabase.com"]}))
              (add-send-pulse-trigger! pulse-id (merge schedule-daily-6-am schedule)))
            (is (= 1 (count (send-pulse-triggers pulse-id))) "they send on one SendPulse trigger")
            (migrate!)
            (let [notifications (notifications-of pulse-id)]
              (is (= [[cron]] (map #(map :cron_schedule (:subscriptions %)) notifications)))
              (is (= [2] (map (comp count :handlers) notifications))))
            (is (= 0 (count (send-pulse-triggers pulse-id))))))))))

(deftest migrate-subscription-single-schedule-test
  (testing "channels that share a schedule share a notification (control for the split)"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription!
                      dash-id {} [{:card_id card-id :position 0}]
                      [(email-channel) {:channel_type "slack" :details {:channel "#general" :channel_id "C1"}}])]
        (migrate!)
        (let [[notification :as notifications] (notifications-of pulse-id)]
          (is (= 1 (count notifications)))
          (is (= [#{:channel/email :channel/slack}] [(set (map :channel_type (:handlers notification)))]))
          (testing "the Slack channel is one raw-value recipient with its id"
            (is (=? [{:details {:value "#general" :channel_id "C1"}}]
                    (->> (:handlers notification)
                         (filter #(= :channel/slack (:channel_type %)))
                         (mapcat :recipients))))))))))

(deftest migrate-subscription-active-test
  (testing "enabled maps to the handler's active, and archived to the notification's"
    (with-subscriptions-setup! [dash-id card-id]
      (let [live     (create-subscription!
                      dash-id {} [{:card_id card-id :position 0}]
                      [(email-channel :enabled true)
                       (email-channel :enabled false :schedule_hour 8)])
            archived (create-subscription!
                      dash-id {:archived true} [{:card_id card-id :position 0}]
                      [(email-channel :enabled false)])]
        (migrate!)
        (is (= [true false] (->> (notifications-of live)
                                 (sort-by (comp :cron_schedule first :subscriptions))
                                 (map (comp :active first :handlers)))))
        (is (= [true true] (map :active (notifications-of live))) "a live pulse is active even when a channel is off")
        (testing "an archived pulse is inactive, and its handlers are active, as archiving turned them off"
          (is (=? [{:active false :handlers [{:active true}]}]
                  (notifications-of archived))))))))

(deftest migrate-subscription-idempotent-test
  (testing "running it again adds nothing, and the pulse rows stay as they were"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)])
            before   (pulse-rows pulse-id)]
        (is (= 1 (count (send-pulse-triggers pulse-id))) "there is a trigger to begin with")
        (is (= :migrated (get (migrate!) pulse-id)))
        (let [rows (migrated-rows [pulse-id])]
          (is (= 1 (count (:notification_dashboard rows))))
          (is (= 0 (count (send-pulse-triggers pulse-id))) "the SendPulse trigger is gone")
          (testing "and a trigger that came back is deleted again"
            (add-send-pulse-trigger! pulse-id (t2/select-one :pulse_channel :pulse_id pulse-id))
            (is (= 1 (count (send-pulse-triggers pulse-id))))
            (is (= :already-migrated (get (migrate!) pulse-id)))
            (is (= 0 (count (send-pulse-triggers pulse-id)))))
          (is (= rows (migrated-rows [pulse-id]))))
        (is (= before (pulse-rows pulse-id)))))))

(deftest migrate-subscription-triggers-test
  (testing "only the triggers of migrated pulses are deleted"
    (with-subscriptions-setup! [dash-id card-id]
      (let [migrated (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)])
            skipped  (create-subscription! dash-id {} [{:card_id card-id :position 0}]
                                           [(email-channel :recipients [])])]
        (is (= [1 1] (map #(count (send-pulse-triggers %)) [migrated skipped])))
        (migrate!)
        (is (= [0 1] (map #(count (send-pulse-triggers %)) [migrated skipped])))))))

(deftest migrate-subscription-parameters-test
  (testing "parameter entries without an id are dropped, the rest migrate and hydrate"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription!
                      dash-id
                      {:parameters (json/encode [{:id "p1" :type "category" :value ["a"]}
                                                 {:type "category" :value ["b"]}
                                                 {:id "" :value ["c"]}])}
                      [{:card_id card-id :position 0}]
                      [(email-channel)])]
        (migrate!)
        (is (=? [{:payload {:parameters [{:id "p1" :value ["a"]}]}}]
                (notifications-of pulse-id)))))
    (testing "parameters that are not a list become an empty list"
      (with-subscriptions-setup! [dash-id card-id]
        (let [pulse-id (create-subscription! dash-id {:parameters "{}"} [{:card_id card-id :position 0}]
                                             [(email-channel)])]
          (migrate!)
          (is (=? [{:payload {:parameters []}}] (notifications-of pulse-id))))))))

(defn- migrated-parameters
  "The parameters stored for the notifications of the pulse `pulse-id`, decoded."
  [pulse-id]
  (map (comp json/decode+kw :parameters) (:notification_dashboard (migrated-rows [pulse-id]))))

(deftest migrate-subscription-parameter-keys-test
  (testing "a parameter keeps only the keys the subscription UI saves, so it hydrates and round-trips through the API"
    (with-subscriptions-setup! [dash-id card-id]
      (let [ui-entry {:id "p1" :name "Category" :slug "category" :type "category" :value ["a"] :default ["b"]}
            pulse-id (create-subscription!
                      dash-id
                      {:parameters (json/encode [(assoc ui-entry
                                                        :fields              [{:id 1}]
                                                        :hasOnlyFieldTargets true
                                                        :sectionId           "string"
                                                        :options             {:case-sensitive false})])}
                      [{:card_id card-id :position 0}]
                      [(email-channel)])]
        (migrate!)
        (is (= [[ui-entry]] (migrated-parameters pulse-id)))
        (let [[notification] (notifications-of pulse-id)
              url            (str "notification/" (:id notification))
              body           (mt/user-http-request :crowberto :get 200 url)]
          (is (=? {:payload {:parameters [{:id "p1" :value ["a"]}]}} body))
          (is (=? {:payload {:parameters [{:id "p1" :value ["a"]}]}}
                  (mt/user-http-request :crowberto :put 200 url body)))))))
  (testing "an entry with only the UI keys migrates unchanged"
    (with-subscriptions-setup! [dash-id card-id]
      (let [entry    {:id "p1" :name "Date" :slug "date" :type "date/single" :value "2024-01-01"}
            pulse-id (create-subscription! dash-id {:parameters (json/encode [entry])}
                                           [{:card_id card-id :position 0}] [(email-channel)])]
        (migrate!)
        (is (= [[entry]] (migrated-parameters pulse-id)))
        (is (=? [{:payload {:parameters [{:id "p1" :value "2024-01-01"}]}}] (notifications-of pulse-id)))))))

(deftest migrate-subscription-invalid-parameters-test
  (testing "an entry whose value is not a scalar or a list of scalars is dropped and turns the subscription off, and a
            key whose value a notification refuses is dropped and logged"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription!
                      dash-id
                      {:parameters (json/encode [{:id "p1" :type "category" :value ["a"]}
                                                 {:id "p2" :type "category" :value {:a 1}}
                                                 {:id "p3" :value [["b"]]}
                                                 {:id "p4" :type "bogus/x" :name nil :slug 3 :default {:x 1}
                                                  :value ["c"]}])}
                      [{:card_id card-id :position 0}]
                      [(email-channel)])]
        (mt/with-log-messages-for-level [messages [metabase.app-db.custom-migrations.pulse-to-notification :warn]]
          (migrate!)
          (is (=? [{:level :warn :message #(str/includes? % "the parameter keys [\"default\" \"name\" \"slug\" \"type\"]")}
                   {:level :error :message #(str/includes? % "the values of its filters [\"p2\" \"p3\"] cannot be converted")}]
                  (filter #(str/includes? (:message %) (format "Pulse %d" pulse-id)) (messages)))))
        (is (= [[{:id "p1" :type "category" :value ["a"]} {:id "p4" :value ["c"]}]]
               (migrated-parameters pulse-id)))
        (is (=? [{:active  false
                  :payload {:parameters [{:id "p1" :value ["a"]} {:id "p4" :value ["c"]}]}}]
                (notifications-of pulse-id)))))))

(defn- migrate-logged!
  "Run [[migrate!]], and return its outcomes and the ERROR messages it logged."
  []
  (mt/with-log-messages-for-level [messages [metabase.app-db.custom-migrations.pulse-to-notification :error]]
    {:outcomes (migrate!)
     :errors   (mapv :message (messages))}))

(defn- errors-of
  "The ERROR messages among `errors` about the pulse `pulse-id`."
  [errors pulse-id]
  (filterv #(str/starts-with? % (format "Pulse %d (" pulse-id)) errors))

(deftest migrate-subscription-turned-off-parameters-test
  (testing "a filter value that cannot be converted turns the subscription off, and the readable filters are kept"
    (with-subscriptions-setup! [dash-id card-id]
      (let [card    [{:card_id card-id :position 0}]
            entry   {:id "p1" :type "category" :value ["a"]}
            bad     (create-subscription! dash-id {:parameters (json/encode [entry {:id "p2" :value {:a 1}}])}
                                          card [(email-channel)])
            control (create-subscription! dash-id {:parameters (json/encode [entry])} card [(email-channel)])
            {:keys [outcomes errors]} (migrate-logged!)]
        (is (= {bad :turned-off control :migrated} (select-keys outcomes [bad control])))
        (is (=? [{:active   false
                  :payload  {:parameters [{:id "p1" :value ["a"]}]}
                  :handlers [{:active true :recipients [{:user_id (mt/user->id :rasta)}]}]}]
                (notifications-of bad)))
        (is (=? [{:active true :payload {:parameters [{:id "p1" :value ["a"]}]}}]
                (notifications-of control)))
        (is (=? [#(and (str/includes? % (format "(dashboard %d): migrated turned off" dash-id))
                       (str/includes? % "[\"p2\"]"))]
                (errors-of errors bad)))
        (is (empty? (errors-of errors control)))
        (testing "the turned-off subscription sends nothing, its control does"
          (is (empty? (notification.tu/send-dashboard-notification! (first (notifications-of bad)))))
          (is (= 1 (count (:channel/email (notification.tu/send-dashboard-notification!
                                           (first (notifications-of control)))))))))))
  (testing "parameters that cannot be read as a list turn it off, and empty ones do not"
    (doseq [[parameters active?] [["not json" false] ["{\"a\":1}" false] ["42" false]
                                  ["{}" true] ["null" true] ["" true] ["[]" true]]]
      (testing (pr-str parameters)
        (with-subscriptions-setup! [dash-id card-id]
          (let [pulse-id (create-subscription! dash-id {:parameters parameters} [{:card_id card-id :position 0}]
                                               [(email-channel)])
                {:keys [outcomes errors]} (migrate-logged!)]
            (is (= (if active? :migrated :turned-off) (get outcomes pulse-id)))
            (is (=? [{:active active? :payload {:parameters []}}] (notifications-of pulse-id)))
            (is (= (if active? 0 1) (count (errors-of errors pulse-id)))))))))
  (testing "a default that cannot be converted turns it off when the entry has no value, as the default applies"
    (doseq [[entry active?] [[{:id "p1" :type "category" :default {:x 1}} false]
                             [{:id "p1" :type "category" :value nil :default {:x 1}} false]
                             [{:id "p1" :type "category" :default ["b"]} true]
                             [{:id "p1" :type "category" :value ["a"] :default {:x 1}} true]]]
      (testing (pr-str entry)
        (with-subscriptions-setup! [dash-id card-id]
          (let [pulse-id (create-subscription! dash-id {:parameters (json/encode [entry])}
                                               [{:card_id card-id :position 0}] [(email-channel)])]
            (migrate!)
            (is (=? [{:active active? :payload {:parameters [{:id "p1"}]}}] (notifications-of pulse-id))))))))
  (testing "an archived pulse with a bad filter stays inactive"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {:archived   true
                                                    :parameters (json/encode [{:id "p2" :value {:a 1}}])}
                                           [{:card_id card-id :position 0}] [(email-channel)])]
        (is (= :turned-off (get (migrate!) pulse-id)))
        (is (=? [{:active false :payload {:parameters []}}] (notifications-of pulse-id)))))))

(deftest migrate-subscription-unreadable-details-test
  (testing "channel details that cannot be decrypted turn the subscription off"
    (doseq [migration-key ["dashboard-subscription-migration-other-key" nil]]
      (with-subscriptions-setup! [dash-id card-id]
        (let [card    [{:card_id card-id :position 0}]
              slack   {:channel_type "slack" :details {:channel "#general"}}
              [mixed slack-only]
              (encryption-test/with-secret-key "dashboard-subscription-migration-key"
                [(create-subscription! dash-id {} card [(email-channel :details {:emails          ["x@metabase.com"]
                                                                                 :attachment_only true})
                                                        slack])
                 (create-subscription! dash-id {} card [slack])])
              control (encryption-test/with-secret-key nil
                        (create-subscription! dash-id {} card [(email-channel :details {:emails ["x@metabase.com"]})]))
              pc-ids  #(t2/select-fn-vec :id :pulse_channel :pulse_id % {:order-by [[:id :asc]]})]
          (encryption-test/with-secret-key migration-key
            (let [{:keys [outcomes errors]} (migrate-logged!)
                  [email-pc slack-pc]       (pc-ids mixed)]
              (is (= {mixed :turned-off slack-only :failed control :migrated}
                     (select-keys outcomes [mixed slack-only control])))
              (testing "the email channel keeps its user recipient, and the Slack channel, left with none, is dropped"
                (is (=? [{:active   false
                          :handlers [{:channel_type :channel/email
                                      :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}]
                        (notifications-of mixed)))
                (is (= 1 (count (:handlers (first (notifications-of mixed))))))
                (is (= 1 (count (:recipients (first (:handlers (first (notifications-of mixed)))))))))
              (is (=? [#(and (str/includes? % (format "(dashboard %d): migrated turned off" dash-id))
                             (str/includes? % (format "the details of its channels [%d %d] cannot be read" email-pc slack-pc))
                             (str/includes? % (format "its channels [%d]" slack-pc))
                             (not (str/includes? % "x@metabase.com")))]
                      (errors-of errors mixed)))
              (testing "a pulse left with no channel is not migrated, and logged"
                (is (empty? (notifications-of slack-only)))
                (is (=? [#(str/includes? % (format "not migrated, the details of its channels [%d]"
                                                   (first (pc-ids slack-only))))]
                        (errors-of errors slack-only))))
              (is (=? [{:active true :handlers [{:recipients [{} {:details {:value "x@metabase.com"}}]}]}]
                      (notifications-of control))))))))))

(deftest migrate-subscription-subject-test
  (testing "the subject is cleaned to what a handler accepts, and a valid one is kept as it is"
    (with-subscriptions-setup! [dash-id card-id]
      (let [subject-of (fn [subject]
                         (let [pulse-id (create-subscription!
                                         dash-id {} [{:card_id card-id :position 0}]
                                         [(email-channel :details {:subject subject})])]
                           (migrate!)
                           (get-in (first (notifications-of pulse-id)) [:handlers 0 :details])))]
        (is (= {:subject "Weekly numbers" :attachment_only false :include_pdf false}
               (subject-of "Weekly numbers")))
        (is (= {:subject "a b c" :attachment_only false :include_pdf false}
               (subject-of "  a\nb\r\nc  ")))
        (is (= {:subject (apply str (repeat 255 "x")) :attachment_only false :include_pdf false}
               (subject-of (apply str (repeat 300 "x")))))
        (is (= {:attachment_only false :include_pdf false} (subject-of "  \n ")))
        (testing "a cleaned subject is logged by its length, without its text"
          (mt/with-log-messages-for-level [messages [metabase.app-db.custom-migrations.pulse-to-notification :info]]
            (subject-of "  Secret\nrevenue  ")
            (let [logged (filter #(str/includes? % "subject") (map :message (messages)))]
              (is (some #(str/includes? % "from 18 to 14 characters") logged))
              (is (not-any? #(str/includes? % "Secret") logged)))))))))

(deftest migrate-subscription-handler-details-test
  (testing "attachment_only and include_pdf are copied, and false when absent"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription!
                      dash-id {} [{:card_id card-id :position 0}]
                      [(email-channel :details {:attachment_only true :include_pdf true})
                       (email-channel :schedule_hour 9)])]
        (migrate!)
        (is (= [{:attachment_only true :include_pdf true} {:attachment_only false :include_pdf false}]
               (->> (notifications-of pulse-id)
                    (sort-by (comp :cron_schedule first :subscriptions))
                    (map #(get-in % [:handlers 0 :details])))))))))

(deftest migrate-subscription-recipients-test
  (testing "users, raw emails and a deactivated user are recipients, once each"
    (with-subscriptions-setup! [dash-id card-id]
      (mt/with-temp [:model/User {inactive-id :id} {:is_active false}]
        (let [pulse-id (create-subscription!
                        dash-id {} [{:card_id card-id :position 0}]
                        [(email-channel :details {:emails ["a@metabase.com" "a@metabase.com" " "]}
                                        :recipients [{:user_id (mt/user->id :rasta)}
                                                     {:user_id inactive-id}])])]
          (migrate!)
          (is (=? [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                   {:type :notification-recipient/user :user_id inactive-id}
                   {:type :notification-recipient/raw-value :details {:value "a@metabase.com"}}]
                  (->> (notifications-of pulse-id) first :handlers first :recipients))
              "")
          (is (= 3 (count (->> (notifications-of pulse-id) first :handlers first :recipients))))))))
  (testing "a recipient list that is encrypted at rest is read and written encrypted"
    (encryption-test/with-secret-key "dashboard-subscription-migration-key"
      (with-subscriptions-setup! [dash-id card-id]
        (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}]
                                             [(email-channel :details {:emails ["enc@metabase.com"]}
                                                             :recipients [])])]
          (is (not (str/includes? (t2/select-one-fn :details :pulse_channel :pulse_id pulse-id) "enc@metabase.com"))
              "the stored details are encrypted")
          (migrate!)
          (is (not (str/includes? (str (t2/select-fn-vec :details :notification_recipient)) "enc@metabase.com"))
              "so are the recipient's")
          (is (=? [{:handlers [{:recipients [{:details {:value "enc@metabase.com"}}]}]}]
                  (notifications-of pulse-id))))))))

(deftest migrate-subscription-skips-test
  (testing "what cannot be migrated is skipped, and a good pulse beside it still migrates"
    (with-subscriptions-setup! [dash-id card-id]
      (let [card [{:card_id card-id :position 0}]
            good (create-subscription! dash-id {} card [(email-channel)])
            skipped-ids
            {:collection-pulse (create-subscription! nil {:collection_id nil} card [(email-channel)])
             :http             (create-subscription! dash-id {} card [{:channel_type "http" :details {}}])
             :no-recipients    (create-subscription! dash-id {} card [(email-channel :recipients [])])
             :blank-slack      (create-subscription! dash-id {} card [{:channel_type "slack" :details {:channel " "}}])
             :bad-schedule     (let [id (create-subscription! dash-id {} card [])]
                                 (insert-raw-channel! id {:details         {:emails ["a@metabase.com"]}
                                                          :schedule_type   "monthly"
                                                          :schedule_hour   3
                                                          :schedule_frame  "mid"
                                                          :schedule_day    "mon"})
                                 id)
             :unknown-type     (let [id (create-subscription! dash-id {} card [])]
                                 (insert-raw-channel! id {:channel_type "carrier-pigeon"
                                                          :details      {:emails ["a@metabase.com"]}})
                                 id)}
            outcomes (migrate!)]
        (is (= 1 (count (notifications-of good))))
        (doseq [[k pulse-id] skipped-ids]
          (testing k
            (is (empty? (notifications-of pulse-id)))))
        (is (= (into {good :migrated}
                     (map (fn [[k pulse-id]] [pulse-id (if (= k :collection-pulse) :no-dashboard :no-channel)]))
                     skipped-ids)
               (select-keys outcomes (cons good (vals skipped-ids)))))))
    (testing "a legacy alert is left alone"
      (with-subscriptions-setup! [dash-id card-id]
        (let [alert-id (create-alert! {:dashboard_id dash-id} card-id [(email-channel)])]
          (migrate!)
          (is (empty? (notifications-of alert-id))))))))

(deftest migrate-subscription-cards-test
  (testing "cards keep their position (with gaps) and options, and a null dashcard stays null"
    (with-subscriptions-setup! [dash-id card-id]
      (mt/with-temp [:model/Card          {card-2 :id}  {}
                     :model/Card          {card-3 :id}  {}
                     :model/DashboardCard {dashcard :id} {:dashboard_id dash-id :card_id card-id}]
        (let [pulse-id (create-subscription!
                        dash-id {}
                        (map #(merge {:include_csv false :include_xls false :format_rows true :pivot_results false
                                      :dashboard_card_id nil}
                                     %)
                             [{:card_id card-2 :position 5 :include_xls true :format_rows nil :pivot_results true}
                              {:card_id card-id :position 2 :include_csv true :dashboard_card_id dashcard}
                              {:card_id card-3 :position 9}])
                        [(email-channel)])]
          (migrate!)
          (is (=? [{:card_id card-id :position 2 :include_csv true :dashboard_card_id dashcard}
                   {:card_id card-2 :position 5 :include_xls true :format_rows nil :pivot_results true
                    :dashboard_card_id nil}
                   {:card_id card-3 :position 9 :dashboard_card_id nil}]
                  (sort-by :position (:notification_dashboard_card (migrated-rows [pulse-id])))))
          (is (= 3 (count (get-in (first (notifications-of pulse-id))
                                  [:payload :dashboard_subscription_dashcards])))))))))

(deftest subscription-cron-test
  (testing "every legacy schedule kind is a cron the schedule readers read back, with second and minute 0"
    (doseq [[pc cron]
            [[{:schedule_type "hourly"} "0 0 * * * ? *"]
             [{:schedule_type "daily" :schedule_hour 6} "0 0 6 * * ? *"]
             [{:schedule_type "daily"} "0 0 0 * * ? *"]
             [{:schedule_type "weekly" :schedule_hour 8 :schedule_day "mon"} "0 0 8 ? * 2 *"]
             [{:schedule_type "monthly" :schedule_hour 8 :schedule_frame "first"} "0 0 8 1 * ? *"]
             [{:schedule_type "monthly" :schedule_hour 8 :schedule_frame "mid"} "0 0 8 15 * ? *"]
             [{:schedule_type "monthly" :schedule_hour 8 :schedule_frame "last"} "0 0 8 L * ? *"]
             [{:schedule_type "monthly" :schedule_hour 8 :schedule_frame "first" :schedule_day "fri"} "0 0 8 ? * 6#1 *"]
             [{:schedule_type "monthly" :schedule_hour 8 :schedule_frame "last" :schedule_day "fri"} "0 0 8 ? * 6L *"]]]
      (testing (pr-str pc)
        (is (= cron (#'pulse-to-notification/subscription-cron pc)))
        (is (= cron (-> cron u.cron/cron-string->schedule-map u.cron/schedule-map->cron-string))))))
  (testing "a schedule no legacy kind describes has no cron"
    (doseq [pc [{:schedule_type "yearly"}
                {:schedule_type "weekly" :schedule_hour 8 :schedule_day "someday"}
                {:schedule_type "monthly" :schedule_hour 8 :schedule_frame "mid" :schedule_day "mon"}
                {:schedule_type "monthly" :schedule_hour 8 :schedule_frame "never"}
                {:schedule_type "monthly" :schedule_hour 8}]]
      (is (nil? (#'pulse-to-notification/subscription-cron pc)) (pr-str pc)))))

(deftest migrate-subscription-failure-rolls-back-the-pulse-test
  (testing "a pulse that fails midway leaves no rows, and the others migrate"
    (with-subscriptions-setup! [dash-id card-id]
      (mt/with-temp [:model/User {creator-id :id} {}]
        (let [card     [{:card_id card-id :position 0}]
              bad      (create-subscription! dash-id {:creator_id creator-id} card [(email-channel)])
              good     (create-subscription! dash-id {} card [(email-channel)])
              outcomes (mt/with-dynamic-fn-redefs [pulse-to-notification/insert-group!
                                                   (fn [pulse & args]
                                                     (apply (mt/original-fn #'pulse-to-notification/insert-group!) pulse args)
                                                     (when (= bad (:id pulse))
                                                       (throw (ex-info "boom" {}))))]
                         (migrate!))
              rows     (migrated-rows [bad good])]
          (is (= {bad :failed good :migrated} (select-keys outcomes [bad good])))
          (is (empty? (notifications-of bad)))
          (is (= 1 (count (notifications-of good))))
          (is (= 1 (count (:notification_dashboard rows))))
          (is (= 1 (count (:notification_dashboard_card rows))))
          (is (= 0 (t2/count :notification :creator_id creator-id)) "the failed pulse left no notification"))))))

(defn- migrate-through-changeset!
  "Run [[pulse-to-notification/migrate-dashboard-subscriptions!]] as the changeset does, with the test scheduler as
  its temporary one. Return the outcome of each pulse, by pulse id, and the ERROR messages it logged."
  []
  (let [outcomes (atom {})]
    (mt/with-log-messages-for-level [messages [metabase.app-db.custom-migrations.pulse-to-notification :error]]
      (mt/with-dynamic-fn-redefs [custom-migrations.util/do-with-temp-schedule (fn [f] (f (task/scheduler)))
                                  pulse-to-notification/migrate-pulse!
                                  (fn [pulse ctx]
                                    (let [result ((mt/original-fn #'pulse-to-notification/migrate-pulse!) pulse ctx)]
                                      (swap! outcomes assoc (:id pulse) (:outcome result))
                                      result))]
        (pulse-to-notification/migrate-dashboard-subscriptions!))
      {:outcomes @outcomes
       :errors   (mapv :message (messages))})))

(defn- throwing-for
  "The function `var-sym` that throws `e` for the pulse `pulse-id`, its first argument."
  [fn-var pulse-id e]
  (let [f (mt/original-fn fn-var)]
    (fn [pulse & args]
      (when (= pulse-id (:id pulse))
        (throw e))
      (apply f pulse args))))

(deftest migrate-subscription-failure-logged-test
  (testing "a pulse that fails is logged at ERROR with its dashboard and in the summary, and the others migrate"
    (with-subscriptions-setup! [dash-id card-id]
      (let [card       [{:card_id card-id :position 0}]
            bad-insert (create-subscription! dash-id {} card [(email-channel)])
            bad-group  (create-subscription! dash-id {} card [(email-channel)])
            off        (create-subscription! dash-id {:parameters (json/encode [{:id "p1" :value {:a 1}}])} card
                                             [(email-channel)])
            good       (create-subscription! dash-id {} card [(email-channel)])
            errors     (mt/with-dynamic-fn-redefs [pulse-to-notification/insert-group!
                                                   (throwing-for #'pulse-to-notification/insert-group! bad-insert
                                                                 (ex-info "boom" {}))
                                                   pulse-to-notification/channel->handler
                                                   (throwing-for #'pulse-to-notification/channel->handler bad-group
                                                                 (ex-info "boom" {}))]
                         (:errors (migrate-through-changeset!)))]
        (is (= [0 0 1 1] (map (comp count notifications-of) [bad-insert bad-group off good])))
        (doseq [pulse-id [bad-insert bad-group]]
          (is (=? [#(str/includes? % (format "(dashboard %d): not migrated" dash-id))] (errors-of errors pulse-id))))
        (is (some #{(format "Dashboard subscriptions to check: 2 not migrated, pulse ids [%d %d]; 1 migrated turned off, pulse ids [%d]"
                            bad-insert bad-group off)}
                  errors))
        (is (= [1 1 0 0] (map (comp count send-pulse-triggers) [bad-insert bad-group off good]))
            "only the triggers of the migrated pulses are deleted"))))
  (testing "no summary when every pulse migrates"
    (with-subscriptions-setup! [dash-id card-id]
      (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)])
      (is (not-any? #(str/starts-with? % "Dashboard subscriptions to check") (:errors (migrate-through-changeset!))))))
  (testing "a constraint violation fails only its pulse"
    (with-subscriptions-setup! [dash-id card-id]
      (let [card     [{:card_id card-id :position 0}]
            bad      (create-subscription! dash-id {} card [(email-channel)])
            good     (create-subscription! dash-id {} card [(email-channel)])
            outcomes (mt/with-dynamic-fn-redefs [pulse-to-notification/insert-group!
                                                 (throwing-for #'pulse-to-notification/insert-group! bad
                                                               (SQLException. "duplicate key" "23505"))]
                       (migrate!))]
        (is (= {bad :failed good :migrated} (select-keys outcomes [bad good])))
        (is (= [0 1] (map (comp count notifications-of) [bad good])))))))

(deftest migrate-subscription-connection-failure-test
  (testing "the app DB going away stops the migration, the pulses migrated before stay, and no trigger is deleted"
    (with-subscriptions-setup! [dash-id card-id]
      (let [card   [{:card_id card-id :position 0}]
            before (create-subscription! dash-id {} card [(email-channel)])
            gone   (create-subscription! dash-id {} card [(email-channel)])
            after  (create-subscription! dash-id {} card [(email-channel)])]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"connection is gone"
                              (mt/with-dynamic-fn-redefs [pulse-to-notification/insert-group!
                                                          (throwing-for #'pulse-to-notification/insert-group! gone
                                                                        (ex-info "connection is gone" {}
                                                                                 (SQLTransientConnectionException. "gone")))]
                                (migrate-through-changeset!))))
        (is (=? [{:active true}] (notifications-of before)))
        (is (= [0 0] (map (comp count notifications-of) [gone after])))
        (is (= [1 1 1] (map (comp count send-pulse-triggers) [before gone after])))))))

(deftest migrate-subscription-orphaned-notification-dashboard-test
  (testing "a notification_dashboard row without its notification does not mark its pulse migrated"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)])
            orphan   (t2/insert-returning-pk! :notification_dashboard {:dashboard_id    dash-id
                                                                       :parameters      "[]"
                                                                       :legacy_pulse_id pulse-id
                                                                       :created_at      [:now]
                                                                       :updated_at      [:now]})]
        (is (= :migrated (get (migrate!) pulse-id)))
        (let [rows (migrated-rows [pulse-id])]
          (is (= 2 (count (:notification_dashboard rows))))
          (is (=? [{:active true :payload_id #(not= orphan %)}] (:notification rows)))
          (is (=? [{:user_id (mt/user->id :rasta)}] (:notification_recipient rows))))
        (is (= 0 (count (send-pulse-triggers pulse-id))))))))

(deftest migrate-subscription-half-run-test
  (testing "a migration that stopped midway, run again, migrates the rest and nothing twice"
    (with-subscriptions-setup! [dash-id card-id]
      (let [card      [{:card_id card-id :position 0}]
            pulse-ids (vec (repeatedly 3 #(create-subscription! dash-id {} card [(email-channel)])))
            [done gone rest*] pulse-ids]
        (is (thrown? clojure.lang.ExceptionInfo
                     (mt/with-dynamic-fn-redefs [pulse-to-notification/insert-group!
                                                 (throwing-for #'pulse-to-notification/insert-group! gone
                                                               (ex-info "connection is gone" {}
                                                                        (SQLTransientConnectionException. "gone")))]
                       (migrate-through-changeset!))))
        (is (= [1 0 0] (map (comp count notifications-of) pulse-ids)))
        (is (= [1 1 1] (map (comp count send-pulse-triggers) pulse-ids)) "no trigger is deleted yet")
        (is (= {done :already-migrated gone :migrated rest* :migrated}
               (select-keys (:outcomes (migrate-through-changeset!)) pulse-ids)))
        (is (= [1 1 1] (map #(t2/count :notification_dashboard :legacy_pulse_id %) pulse-ids)))
        (doseq [pulse-id pulse-ids]
          (is (=? [{:active true :handlers [{:recipients [{:user_id (mt/user->id :rasta)}]}]}]
                  (notifications-of pulse-id))))
        (is (= [0 0 0] (map (comp count send-pulse-triggers) pulse-ids)))))))

(deftest migrate-subscription-changeset-triggers-test
  (testing "the changeset deletes the SendPulse triggers of migrated pulses, again for one already migrated, and keeps
            those of a skipped pulse"
    (with-subscriptions-setup! [dash-id card-id]
      (let [card     [{:card_id card-id :position 0}]
            migrated (create-subscription! dash-id {} card [(email-channel) (email-channel :schedule_hour 9)])
            off      (create-subscription! dash-id {:parameters (json/encode [{:id "p1" :value {:a 1}}])} card
                                           [(email-channel)])
            skipped  (create-subscription! dash-id {} card [(email-channel :recipients [])])]
        (is (= [2 1 1] (map (comp count send-pulse-triggers) [migrated off skipped])))
        (is (= {migrated :migrated off :turned-off skipped :no-channel}
               (select-keys (:outcomes (migrate-through-changeset!)) [migrated off skipped])))
        (is (= [0 0 1] (map (comp count send-pulse-triggers) [migrated off skipped])))
        (add-send-pulse-trigger! migrated (t2/select-one :pulse_channel :pulse_id migrated {:order-by [[:id :asc]]}))
        (is (= :already-migrated (get (:outcomes (migrate-through-changeset!)) migrated)))
        (is (= [0 0 1] (map (comp count send-pulse-triggers) [migrated off skipped])))))))

(deftest migrate-subscription-pages-test
  (testing "more pulses than a page holds are each migrated once"
    (with-subscriptions-setup! [dash-id card-id]
      (let [n         (inc @#'pulse-to-notification/subscription-page-size)
            pulse-ids (t2/insert-returning-pks! :pulse (repeatedly n #(assoc timestamp-now
                                                                             :name         (mt/random-name)
                                                                             :parameters   "[]"
                                                                             :dashboard_id dash-id
                                                                             :creator_id   (mt/user->id :crowberto)
                                                                             :entity_id    (u/generate-nano-id)
                                                                             :worktree_id  (mdb/worktree-id))))
            _         (t2/insert! :pulse_card (for [id pulse-ids]
                                                {:pulse_id id :card_id card-id :position 0
                                                 :entity_id (u/generate-nano-id)}))
            pc-ids    (t2/insert-returning-pks! :pulse_channel
                                                (for [id pulse-ids]
                                                  (merge schedule-daily-6-am timestamp-now
                                                         {:pulse_id     id
                                                          :channel_type "email"
                                                          :enabled      true
                                                          :details      (encryption/maybe-encrypt "{}")
                                                          :entity_id    (u/generate-nano-id)})))
            _         (t2/insert! :pulse_channel_recipient (for [pc-id pc-ids]
                                                             {:pulse_channel_id pc-id :user_id (mt/user->id :rasta)}))
            outcomes  (migrate!)]
        (is (= 201 n))
        (is (= {:migrated n} (frequencies (vals (select-keys outcomes pulse-ids)))))
        (is (= {1 n} (frequencies (map #(t2/count :notification_dashboard :legacy_pulse_id %) pulse-ids))))
        (is (= n (count (:notification_recipient (migrated-rows pulse-ids)))))))))

(deftest migrate-subscription-worktree-test
  (testing "the rows go into the worktree of the pulse"
    (with-subscriptions-setup! [dash-id card-id]
      (let [worktree-id (t2/insert-returning-pk! :remote_sync_worktree {:branch "subscription-migration-test"})]
        (try
          (let [pulse-id (mdb/with-worktree-scope worktree-id
                           (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)]))
                rows     (mdb/with-all-worktrees-scope
                           (migrate!)
                           (migrated-rows [pulse-id]))]
            (doseq [[table table-rows] rows]
              (testing table
                (is (= #{worktree-id} (set (map :worktree_id table-rows)))))))
          (finally
            (t2/delete! :remote_sync_worktree :id worktree-id)))))))
