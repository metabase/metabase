(ns ^{:clj-kondo/config '{:linters {:unresolved-symbol {:exclude [(metabase.app-db.custom-migrations.pulse-to-notification-test/with-subscriptions-setup! [dash-id card-id])]}}}}
 metabase.app-db.custom-migrations.pulse-to-notification-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.scheduler :as qs]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.custom-migrations.pulse-to-notification :as pulse-to-notification]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.task.send :as task.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.pulse.models.pulse-channel-test :as pulse-channel-test]
   [metabase.pulse.task.send-pulses :as task.send-pulses]
   [metabase.pulse.task.send-pulses-trigger :as task.send-pulses-trigger]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.encryption :as encryption]
   [metabase.util.encryption-test :as encryption-test]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(defn- sort-handlers
  [notiification]
  (update notiification :handler #(sort-by :channel_type %)))

(defmacro with-test-setup!
  [& body]
  `(mt/with-model-cleanup [:model/Pulse :model/Notification]
     (mt/with-temp-scheduler!
       (task/init! ::task.send-pulses/SendPulses)
       ~@body)))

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

(defn- create-pulse!
  [pulse pulse-cards pcs+recipients]
  (let [pulse-id (t2/insert-returning-pk! :pulse (assoc (add-timestamp pulse) :entity_id (u/generate-nano-id)))]
    (t2/insert! :pulse_card (map #(assoc % :pulse_id pulse-id :entity_id (u/generate-nano-id)) pulse-cards))
    (doseq [pcr pcs+recipients]
      (let [pc-id (t2/insert-returning-pk! :model/PulseChannel (-> pcr (assoc :pulse_id pulse-id) (dissoc :recipients) add-timestamp))
            _     (task.send-pulses-trigger/update-send-pulse-trigger-if-needed!
                   pulse-id (t2/select-one :model/PulseChannel :id pc-id) :add-pc-ids #{pc-id})]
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
                alert    (t2/select-one :model/Pulse :id alert-id)
                alert-triggers (pulse-channel-test/send-pulse-triggers alert-id)
                notification (first (migrate-alert! (task/scheduler) alert-id))]
            (testing "sanity check that there is a trigger for the alert to begin with"
              (is (= 1 (count alert-triggers)))
              (testing "after the migration it got deleted"
                (is (zero? (count (pulse-channel-test/send-pulse-triggers alert-id))))))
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
  "Run `body` with a temporary dashboard `dash-id` and card `card-id`, and a scheduler with the SendPulse job."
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
  "Run the migration and delete the triggers it returns, as the changeset does. Return its pulse counts."
  []
  (let [{:keys [counts trigger-keys]} (#'pulse-to-notification/migrate-subscriptions!)]
    (run! #(qs/delete-trigger (task/scheduler) %) trigger-keys)
    counts))

(defn- notifications-of
  "The hydrated notifications migrated from the pulse `pulse-id`, by id."
  [pulse-id]
  (->> (t2/select :notification_dashboard :legacy_pulse_id pulse-id {:order-by [[:id :asc]]})
       (map #(t2/select-one :model/Notification :payload_type :notification/dashboard :payload_id (:id %)))
       (map models.notification/hydrate-notification)))

(defn- subscription-row-counts
  []
  (into {} (map (fn [table] [table (t2/count table)]))
        [:notification :notification_dashboard :notification_dashboard_card :notification_subscription
         :notification_handler :notification_recipient]))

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
        (is (= 1 (count (pulse-channel-test/send-pulse-triggers pulse-id))) "there is a trigger to begin with")
        (is (= {:migrated 1} (select-keys (migrate!) [:migrated])))
        (let [counts (subscription-row-counts)]
          (is (= 1 (:notification_dashboard counts)))
          (is (= 0 (count (pulse-channel-test/send-pulse-triggers pulse-id))) "the SendPulse trigger is gone")
          (testing "and a trigger that came back is deleted again"
            (task.send-pulses-trigger/update-send-pulse-trigger-if-needed!
             pulse-id (t2/select-one :model/PulseChannel :pulse_id pulse-id)
             :add-pc-ids #{(t2/select-one-pk :model/PulseChannel :pulse_id pulse-id)})
            (is (= 1 (count (pulse-channel-test/send-pulse-triggers pulse-id))))
            (is (= {:already-migrated 1} (select-keys (migrate!) [:already-migrated :migrated])))
            (is (= 0 (count (pulse-channel-test/send-pulse-triggers pulse-id)))))
          (is (= counts (subscription-row-counts))))
        (is (= before (pulse-rows pulse-id)))))))

(deftest migrate-subscription-triggers-test
  (testing "only the triggers of migrated pulses are deleted"
    (with-subscriptions-setup! [dash-id card-id]
      (let [migrated (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)])
            skipped  (create-subscription! dash-id {} [{:card_id card-id :position 0}]
                                           [(email-channel :recipients [])])]
        (is (= [1 1] (map #(count (pulse-channel-test/send-pulse-triggers %)) [migrated skipped])))
        (migrate!)
        (is (= [0 1] (map #(count (pulse-channel-test/send-pulse-triggers %)) [migrated skipped])))))))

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
        (is (= {:attachment_only false :include_pdf false} (subject-of "  \n ")))))))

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
            counts (migrate!)]
        (is (= 1 (count (notifications-of good))))
        (doseq [[k pulse-id] skipped-ids]
          (testing k
            (is (empty? (notifications-of pulse-id)))))
        (is (= {:migrated 1 :no-dashboard 1 :no-channel 5} counts))))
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
                  (t2/select :notification_dashboard_card {:order-by [:position]})))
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
      (let [card    [{:card_id card-id :position 0}]
            bad     (create-subscription! dash-id {} card [(email-channel)])
            good    (create-subscription! dash-id {} card [(email-channel)])
            counts  (mt/with-dynamic-fn-redefs [pulse-to-notification/insert-group!
                                                (fn [pulse & args]
                                                  (apply (mt/original-fn #'pulse-to-notification/insert-group!) pulse args)
                                                  (when (= bad (:id pulse))
                                                    (throw (ex-info "boom" {}))))]
                      (migrate!))]
        (is (= {:migrated 1 :failed 1} counts))
        (is (empty? (notifications-of bad)))
        (is (= 1 (count (notifications-of good))))
        (is (= 1 (t2/count :notification_dashboard)))
        (is (= 1 (count (t2/select :notification_dashboard_card))))))))

(deftest migrate-subscription-worktree-test
  (testing "the rows go into the worktree of the pulse"
    (with-subscriptions-setup! [dash-id card-id]
      (let [worktree-id (t2/insert-returning-pk! :remote_sync_worktree {:branch "subscription-migration-test"})]
        (try
          (mdb/with-worktree-scope worktree-id
            (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)]))
          (mdb/with-all-worktrees-scope (migrate!))
          (doseq [table [:notification :notification_dashboard :notification_dashboard_card
                         :notification_subscription :notification_handler :notification_recipient]]
            (testing table
              (is (= #{worktree-id} (mdb/with-all-worktrees-scope (t2/select-fn-set :worktree_id table))))))
          (finally
            (t2/delete! :remote_sync_worktree :id worktree-id)))))))

;;; ---------------------------------------- Restoring dashboard subscriptions ----------------------------------------

(defn- restore!
  "Run the restore and delete the triggers it returns, as the rollback does. Return its pulse counts."
  []
  (let [{:keys [counts trigger-keys]} (#'pulse-to-notification/restore-subscriptions!)]
    (run! #(qs/delete-trigger (task/scheduler) %) trigger-keys)
    counts))

(defn- decode-pc-details
  [details]
  (-> details encryption/maybe-decrypt-accepting-plaintext json/decode+kw))

(defn- restored-rows
  "[[pulse-rows]] of `pulse-id` without what a restore makes anew, the ids and entity_ids of its channels and cards:
  the cards and channels as sets, a channel with its details decoded and its recipients' user ids."
  [pulse-id]
  (let [{:keys [pulse pulse_card pulse_channel pulse_channel_recipient]} (pulse-rows pulse-id)
        pc-id->users (update-vals (group-by :pulse_channel_id pulse_channel_recipient) #(set (map :user_id %)))]
    {:pulse         pulse
     :pulse_card    (set (map #(dissoc % :id :entity_id) pulse_card))
     :pulse_channel (set (map (fn [pc] (-> pc
                                           (dissoc :id :entity_id)
                                           (update :details decode-pc-details)
                                           (assoc :users (get pc-id->users (:id pc) #{}))))
                              pulse_channel))}))

(defn- channels-of
  [pulse-id]
  (sort-by (juxt :channel_type :schedule_hour (comp :channel :details)) (:pulse_channel (restored-rows pulse-id))))

(defn- notification-ids-of
  "The ids of the notifications migrated from the pulse `pulse-id`, in id order."
  [pulse-id]
  (t2/select-pks-vec :model/Notification
                     {:where    [:and
                                 [:= :payload_type "notification/dashboard"]
                                 [:in :payload_id ^:allow-subquery {:select [:id]
                                                                    :from   [:notification_dashboard]
                                                                    :where  [:= :legacy_pulse_id pulse-id]}]]
                      :order-by [[:id :asc]]}))

(defn- handler-of
  [notification-id channel-type]
  (t2/select-one :notification_handler :notification_id notification-id :channel_type channel-type))

(deftest restore-subscription-round-trip-test
  (testing "a pulse that was not edited after the upgrade comes back as it was, split schedules recombined"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription!
                      dash-id
                      {:name          (t2/select-one-fn :name :report_dashboard :id dash-id)
                       :skip_if_empty true
                       :disable_links true
                       :parameters    (json/encode [{:id "p1" :type "category" :value ["a"]}])}
                      [{:card_id card-id :position 3 :include_csv true :include_xls false :format_rows false}]
                      [(email-channel :details {:emails ["a@metabase.com"] :subject "Weekly" :attachment_only true})
                       {:channel_type "slack" :schedule_hour 7 :details {:channel "#general" :channel_id "C1"}}
                       {:channel_type "http" :details {}}])
            before   (restored-rows pulse-id)]
        (migrate!)
        (is (= 2 (count (notification-ids-of pulse-id))) "it was split by schedule")
        (restore!)
        (is (= before (restored-rows pulse-id)))
        (is (empty? (notification-ids-of pulse-id)) "the dashboard notifications are gone")
        (is (= 2 (t2/count :notification_dashboard :legacy_pulse_id pulse-id))
            "their notification_dashboard rows stay for the table rollback")))))

(deftest restore-subscription-edits-test
  (testing "edits made to a migrated notification are in the restored pulse, which keeps its id and entity_id"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription!
                      dash-id {} [{:card_id card-id :position 0}]
                      [(email-channel :details {:emails ["a@metabase.com" "b@metabase.com"]}
                                      :recipients [{:user_id (mt/user->id :rasta)} {:user_id (mt/user->id :crowberto)}])
                       {:channel_type "slack" :details {:channel "#general"}}])
            pulse    (t2/select-one :pulse :id pulse-id)
            _        (migrate!)
            [nid]    (notification-ids-of pulse-id)
            email    (handler-of nid "channel/email")
            nd-id    (t2/select-one-fn :payload_id :notification :id nid)]
        (t2/update! :notification_subscription {:notification_id nid} {:cron_schedule "0 0 9 ? * 2 *"})
        (t2/delete! :notification_recipient :notification_handler_id (:id email) :user_id (mt/user->id :crowberto))
        (t2/delete! :notification_recipient :id (some #(when (= "b@metabase.com" (get (decode-pc-details (:details %)) :value))
                                                         (:id %))
                                                      (t2/select :notification_recipient :notification_handler_id (:id email))))
        (t2/update! :notification_handler :id (:id email) {:details (json/encode {:subject "New" :attachment_only false :include_pdf true})})
        (t2/update! :notification_handler :id (:id (handler-of nid "channel/slack")) {:active false})
        (t2/update! :notification :id nid {:creator_id (mt/user->id :lucky)})
        (t2/update! :notification_dashboard :id nd-id {:parameters (json/encode [{:id "p2" :value ["b"]}]) :skip_if_empty true})
        (t2/update! :notification_dashboard_card {:notification_dashboard_id nd-id} {:include_xls true})
        (restore!)
        (let [{[row] :pulse cards :pulse_card} (restored-rows pulse-id)]
          (is (=? {:entity_id     (:entity_id pulse)
                   :creator_id    (mt/user->id :lucky)
                   :skip_if_empty true
                   :archived      false}
                  row))
          (is (= [{:id "p2" :value ["b"]}] (json/decode+kw (:parameters row))))
          (is (=? [{:card_id card-id :include_xls true}] (vec cards))))
        (is (=? [{:channel_type  "email"
                  :schedule_type "weekly" :schedule_hour 9 :schedule_day "mon"
                  :enabled       true
                  :details       {:emails ["a@metabase.com"] :subject "New" :include_pdf true}
                  :users         #{(mt/user->id :rasta)}}
                 {:channel_type "slack"
                  :enabled      false
                  :details      {:channel "#general"}}]
                (channels-of pulse-id)))
        (is (not (contains? (:details (first (channels-of pulse-id))) :attachment_only)) "false flags are left out")))))

(deftest restore-subscription-archive-test
  (testing "an inactive notification archives its pulse and turns every channel off, the skipped ones too"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}]
                                           [(email-channel) {:channel_type "http" :details {}}])]
        (migrate!)
        (t2/update! :notification :id (first (notification-ids-of pulse-id)) {:active false})
        (restore!)
        (is (=? [{:archived true :archived_directly true}] (t2/select :pulse :id pulse-id)))
        (is (= {"email" false "http" false}
               (t2/select-fn->fn :channel_type :enabled :pulse_channel :pulse_id pulse-id))))))
  (testing "an archived pulse whose notification was made active again is unarchived, with its channels on"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {:archived true :archived_directly true} [{:card_id card-id :position 0}]
                                           [(email-channel :enabled false) {:channel_type "http" :enabled false :details {}}])]
        (migrate!)
        (t2/update! :notification :id (first (notification-ids-of pulse-id)) {:active true})
        (restore!)
        (is (=? [{:archived false :archived_directly false}] (t2/select :pulse :id pulse-id)))
        (is (= {"email" true "http" true}
               (t2/select-fn->fn :channel_type :enabled :pulse_channel :pulse_id pulse-id)))))))

(deftest restore-subscription-deleted-test
  (testing "a pulse whose notification was deleted is deleted, and the pulses the migration skipped stay"
    (with-subscriptions-setup! [dash-id card-id]
      (let [card     [{:card_id card-id :position 0}]
            deleted  (create-subscription! dash-id {} card [(email-channel)])
            kept     (create-subscription! dash-id {} card [(email-channel)])
            skipped  {:collection-pulse (create-subscription! nil {} card [(email-channel)])
                      :http             (create-subscription! dash-id {} card [{:channel_type "http" :details {}}])
                      :no-recipients    (create-subscription! dash-id {} card [(email-channel :recipients [])])
                      :alert            (create-alert! {:dashboard_id dash-id} card-id [(email-channel)])}]
        (migrate!)
        (models.notification/delete-notifications! (notification-ids-of deleted))
        (restore!)
        (is (empty? (t2/select :pulse :id deleted)))
        (is (= 1 (t2/count :pulse :id kept)))
        (doseq [[k pulse-id] skipped]
          (testing k
            (is (= 1 (t2/count :pulse :id pulse-id)))))))))

(deftest restore-subscription-only-skipped-pulses-test
  (testing "with only pulses the migration skipped, and so no notification_dashboard row, the restore leaves them alone"
    ;; an empty app DB, as any notification_dashboard row naming a pulse hides the case
    (mt/with-empty-h2-app-db!
      (with-subscriptions-setup! [dash-id card-id]
        (let [pulse-id (create-subscription! dash-id {:name (t2/select-one-fn :name :report_dashboard :id dash-id)}
                                             [{:card_id card-id :position 0}]
                                             [{:channel_type "http" :details {}}])
              before   (pulse-rows pulse-id)]
          (is (= {:no-channel 1} (migrate!)))
          (is (= 0 (t2/count :notification_dashboard)))
          (is (= {} (restore!)))
          (is (= before (pulse-rows pulse-id))))))))

(deftest restore-subscription-twice-test
  (testing "running the restore again changes nothing, as the notification_dashboard rows it keeps mark the pulses"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)])]
        (migrate!)
        (t2/update! :notification_subscription {:notification_id (first (notification-ids-of pulse-id))}
                    {:cron_schedule "0 0 9 * * ? *"})
        (restore!)
        (is (=? [{:schedule_hour 9}] (channels-of pulse-id)))
        (let [after (restored-rows pulse-id)]
          (restore!)
          (is (= after (restored-rows pulse-id))))))))

(deftest restore-subscription-new-notification-test
  (testing "a dashboard notification made after the upgrade becomes a new pulse"
    (with-subscriptions-setup! [dash-id card-id]
      (task/init! ::task.notification/SendNotifications)
      (mt/with-temp [:model/Collection    {coll-id :id}  {}
                     :model/DashboardCard {dashcard :id} {:dashboard_id dash-id :card_id card-id}]
        (t2/update! :model/Dashboard :id dash-id {:collection_id coll-id :name "Sales"})
        (let [[{nid :id}] (models.notification/create-notifications!
                           [{:payload_type  :notification/dashboard
                             :creator_id    (mt/user->id :rasta)
                             :payload       {:dashboard_id dash-id
                                             :parameters   [{:id "p1" :type :category :value ["a"]}]
                                             :dashboard_subscription_dashcards
                                             [{:card_id card-id :dashboard_card_id dashcard :include_csv true}]}
                             :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 8 ? * 6L *"}]
                             :handlers      [{:channel_type :channel/email
                                              :details      {:subject "Sales" :attachment_only false :include_pdf false}
                                              :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                                                             {:type    :notification-recipient/raw-value
                                                              :details {:value "x@metabase.com"}}]}]}])]
          (restore!)
          (let [[pulse :as pulses] (t2/select :pulse :dashboard_id dash-id)]
            (is (= 1 (count pulses)))
            (is (=? {:dashboard_id      dash-id
                     :name              "Sales"
                     :collection_id     coll-id
                     :creator_id        (mt/user->id :rasta)
                     :archived          false
                     :archived_directly false
                     :alert_condition   nil
                     :entity_id         #"\S{21}"}
                    pulse))
            (is (= [{:id "p1" :type "category" :value ["a"]}] (json/decode+kw (:parameters pulse))))
            (is (=? [{:card_id card-id :dashboard_card_id dashcard :include_csv true :position 0}]
                    (vec (:pulse_card (restored-rows (:id pulse))))))
            (is (=? [{:channel_type   "email"
                      :schedule_type  "monthly" :schedule_hour 8 :schedule_day "fri" :schedule_frame "last"
                      :enabled        true
                      :details        {:emails ["x@metabase.com"] :subject "Sales"}
                      :users          #{(mt/user->id :rasta)}}]
                    (channels-of (:id pulse))))
            (is (not= nid (:id pulse)) "sanity check: the ids are unrelated")))))))

(deftest restore-subscription-new-notification-twice-test
  (testing "a pulse restored from a dashboard notification made after the upgrade survives a second restore, and a
           migration after it moves the pulse once"
    (with-subscriptions-setup! [dash-id card-id]
      (task/init! ::task.notification/SendNotifications)
      (mt/with-temp [:model/DashboardCard {dashcard :id} {:dashboard_id dash-id :card_id card-id}]
        (models.notification/create-notifications!
         [{:payload_type  :notification/dashboard
           :creator_id    (mt/user->id :rasta)
           :payload       {:dashboard_id dash-id
                           :dashboard_subscription_dashcards [{:card_id card-id :dashboard_card_id dashcard}]}
           :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 8 * * ? *"}]
           :handlers      [{:channel_type :channel/email
                            :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}])
        (restore!)
        (let [[pulse-id :as ids] (t2/select-pks-vec :pulse :dashboard_id dash-id)
              after              (restored-rows pulse-id)]
          (is (= 1 (count ids)))
          (is (=? [{:channel_type "email" :schedule_hour 8 :users #{(mt/user->id :rasta)}}] (channels-of pulse-id)))
          (restore!)
          (is (= [pulse-id] (t2/select-pks-vec :pulse :dashboard_id dash-id)))
          (is (= after (restored-rows pulse-id)))
          (migrate!)
          (is (= 1 (count (notification-ids-of pulse-id)))))))))

(deftest restore-subscription-split-pulse-test
  (testing "the notifications of a split pulse go back to it when they share a payload"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}]
                                           [(email-channel) (email-channel :schedule_hour 7 :enabled false)])]
        (migrate!)
        (restore!)
        (is (= [pulse-id] (t2/select-pks-vec :pulse :dashboard_id dash-id)))
        (is (=? [{:schedule_hour 6 :enabled true} {:schedule_hour 7 :enabled false}] (channels-of pulse-id))))))
  (testing "a notification whose payload changed apart from the others becomes a new pulse"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id   (create-subscription! dash-id {} [{:card_id card-id :position 0}]
                                             [(email-channel) (email-channel :schedule_hour 7)])
            _          (migrate!)
            [_ second-nid] (notification-ids-of pulse-id)]
        (t2/update! :notification_dashboard :id (t2/select-one-fn :payload_id :notification :id second-nid) {:skip_if_empty true})
        (restore!)
        (is (=? [{:schedule_hour 6}] (channels-of pulse-id)))
        (let [[new-pulse :as new-pulses] (t2/select :pulse :dashboard_id dash-id :id [:not= pulse-id])]
          (is (= 1 (count new-pulses)))
          (is (=? {:skip_if_empty true :dashboard_id dash-id} new-pulse))
          (is (=? [{:schedule_hour 7}] (channels-of (:id new-pulse))))
          (testing "and survives a second restore"
            (restore!)
            (is (= #{pulse-id (:id new-pulse)} (set (t2/select-pks-vec :pulse :dashboard_id dash-id))))))))))

(defn- warnings
  [messages]
  (into [] (comp (filter #(= :warn (:level %))) (map :message)) messages))

(deftest restore-subscription-losses-test
  (testing "what a pulse cannot hold is logged and dropped, and the rest is restored"
    (with-subscriptions-setup! [dash-id card-id]
      (mt/with-temp [:model/User             {inactive-id :id} {:is_active false}
                     :model/PermissionsGroup {group-id :id}    {}]
        (let [pulse-id (create-subscription!
                        dash-id {} [{:card_id card-id :position 0}]
                        [(email-channel :recipients [{:user_id (mt/user->id :rasta)} {:user_id inactive-id}])
                         {:channel_type "slack" :details {:channel "#general"}}])
              other-id (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)])
              _        (migrate!)
              [nid]    (notification-ids-of pulse-id)
              [other]  (notification-ids-of other-id)
              email    (handler-of nid "channel/email")
              slack    (handler-of nid "channel/slack")
              now      {:created_at [:now] :updated_at [:now]}]
          ;; a second cron, a cron a pulse cannot express, and a non-cron subscription
          (t2/insert! :notification_subscription [{:notification_id nid :type "notification-subscription/cron"
                                                   :cron_schedule "0 0 10 * * ? *" :created_at [:now]}
                                                  {:notification_id nid :type "notification-subscription/cron"
                                                   :cron_schedule "0 30 8 * * ? *" :created_at [:now]}
                                                  {:notification_id nid :type "notification-subscription/system-event"
                                                   :event_name "event/user-invited" :created_at [:now]}])
          ;; the other notification has only a non-cron subscription
          (t2/update! :notification_subscription {:notification_id other}
                      {:type "notification-subscription/system-event" :cron_schedule nil :event_name "event/user-invited"})
          (t2/insert! :notification_recipient [(merge now {:notification_handler_id (:id email)
                                                           :type "notification-recipient/group"
                                                           :permissions_group_id group-id})
                                               (merge now {:notification_handler_id (:id slack)
                                                           :type "notification-recipient/raw-value"
                                                           :details (encryption/maybe-encrypt (json/encode {:value "#sales"}))})])
          (mt/with-log-messages-for-level [messages [metabase.app-db.custom-migrations.pulse-to-notification :warn]]
            (restore!)
            (let [logged (warnings (messages))]
              (is (some #(re-find #"dropped its \"notification-subscription/system-event\" subscription" %) logged))
              (is (some #(re-find #"dropped its schedule \"0 30 8 \* \* \? \*\"" %) logged))
              (is (some #(re-find #"dropped 1 notification-recipient/group recipient" %) logged))
              (is (some #(re-find (re-pattern (str "Dashboard notification " other ": has no schedule")) %) logged))))
          (testing "one channel for each handler, cron and Slack channel; the deactivated user stays a recipient"
            (is (=? [{:channel_type "email" :schedule_hour 6  :users #{(mt/user->id :rasta) inactive-id}}
                     {:channel_type "email" :schedule_hour 10 :users #{(mt/user->id :rasta) inactive-id}}
                     {:channel_type "slack" :schedule_hour 6  :details {:channel "#general"}}
                     {:channel_type "slack" :schedule_hour 6  :details {:channel "#sales"}}
                     {:channel_type "slack" :schedule_hour 10 :details {:channel "#general"}}
                     {:channel_type "slack" :schedule_hour 10 :details {:channel "#sales"}}]
                    (channels-of pulse-id))))
          (testing "the pulse of a notification with no schedule a pulse can hold stays, without its channels"
            (is (= 1 (t2/count :pulse :id other-id)))
            (is (empty? (channels-of other-id)))))))))

(deftest restore-subscription-encryption-test
  (testing "with an encryption key, the restored channel details are encrypted"
    (encryption-test/with-secret-key "dashboard-subscription-restore-key"
      (with-subscriptions-setup! [dash-id card-id]
        (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}]
                                             [(email-channel :details {:emails ["enc@metabase.com"]} :recipients [])])]
          (migrate!)
          (t2/update! :notification_subscription {:notification_id (first (notification-ids-of pulse-id))}
                      {:cron_schedule "0 0 9 * * ? *"})
          (restore!)
          (is (= 9 (t2/select-one-fn :schedule_hour :pulse_channel :pulse_id pulse-id)) "the channel was rebuilt")
          (let [stored (t2/select-one-fn :details :pulse_channel :pulse_id pulse-id)]
            (is (not (str/includes? stored "enc@metabase.com")))
            (is (= {:emails ["enc@metabase.com"]} (decode-pc-details stored)))))))))

(deftest restore-subscription-triggers-test
  (testing "the SendNotification triggers of dashboard notifications are deleted, those of card alerts stay"
    (with-subscriptions-setup! [dash-id card-id]
      (task/init! ::task.notification/SendNotifications)
      (let [cron      {:type :notification-subscription/cron :cron_schedule "0 0 8 * * ? *"}
            handlers  [{:channel_type :channel/email
                        :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]
            [dash-n card-n] (models.notification/create-notifications!
                             [{:payload_type  :notification/dashboard
                               :creator_id    (mt/user->id :rasta)
                               :payload       {:dashboard_id dash-id
                                               :dashboard_subscription_dashcards [{:card_id card-id}]}
                               :subscriptions [cron]
                               :handlers      handlers}
                              {:payload_type  :notification/card
                               :creator_id    (mt/user->id :rasta)
                               :payload       {:card_id card-id}
                               :subscriptions [cron]
                               :handlers      handlers}])]
        (is (= [1 1] (map (comp count notification.tu/notification-triggers :id) [dash-n card-n])))
        (let [dash-sub-id (t2/select-one-pk :notification_subscription :notification_id (:id dash-n))]
          (restore!)
          (is (empty? (notification.tu/send-notification-triggers dash-sub-id)))
          (is (= 1 (count (notification.tu/notification-triggers (:id card-n))))))))))

(deftest restore-subscription-send-pulse-triggers-test
  (testing "after a restore, the SendPulse startup job makes triggers for the enabled channels of live pulses"
    (with-subscriptions-setup! [dash-id card-id]
      (let [card     [{:card_id card-id :position 0}]
            live     (create-subscription! dash-id {} card [(email-channel)])
            archived (create-subscription! dash-id {} card [(email-channel)])]
        (migrate!)
        (t2/update! :notification :id (first (notification-ids-of archived)) {:active false})
        (t2/update! :notification_subscription {:notification_id (first (notification-ids-of live))}
                    {:cron_schedule "0 0 9 * * ? *"})
        (restore!)
        (task.send-pulses-trigger/init-dashboard-subscription-triggers!)
        (is (=? [{:schedule "0 0 9 * * ? *"}] (vec (pulse-channel-test/send-pulse-triggers live))))
        (is (empty? (pulse-channel-test/send-pulse-triggers archived)))))))

(deftest restore-then-migrate-again-test
  (testing "migrating again after a restore moves the restored pulse once more, and adds no duplicate"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)])]
        (migrate!)
        (t2/update! :notification_subscription {:notification_id (first (notification-ids-of pulse-id))}
                    {:cron_schedule "0 0 9 * * ? *"})
        (restore!)
        (migrate!)
        (let [nids (notification-ids-of pulse-id)]
          (is (= 1 (count nids)))
          (is (= ["0 0 9 * * ? *"] (t2/select-fn-vec :cron_schedule :notification_subscription :notification_id (first nids)))))
        (migrate!)
        (is (= 1 (count (notification-ids-of pulse-id))))))))

(defn- insert-bare-pulse!
  []
  (t2/insert-returning-pk! :pulse {:creator_id (mt/user->id :rasta)
                                   :name       "bare"
                                   :parameters "[]"
                                   :entity_id  (u/generate-nano-id)
                                   :created_at [:now]
                                   :updated_at [:now]}))

(deftest restore-subscription-missing-pulse-test
  (testing "with the pulse rows gone after the upgrade, as when the pulse tables come back empty, each migrated pulse
           comes back with its legacy id, its channels, recipients and cards, and a new entity_id"
    (with-subscriptions-setup! [dash-id card-id]
      (let [split    (create-subscription!
                      dash-id
                      {:name       (t2/select-one-fn :name :report_dashboard :id dash-id)
                       :parameters (json/encode [{:id "p1" :type "category" :value ["a"]}])}
                      [{:card_id card-id :position 2 :include_csv true}]
                      [(email-channel :details {:emails ["a@metabase.com"] :subject "Weekly"})
                       {:channel_type "slack" :schedule_hour 7 :details {:channel "#general" :channel_id "C1"}}])
            single   (create-subscription!
                      dash-id
                      {:name (t2/select-one-fn :name :report_dashboard :id dash-id)}
                      [{:card_id card-id :position 0}]
                      [(email-channel :recipients [{:user_id (mt/user->id :rasta)} {:user_id (mt/user->id :crowberto)}])])
            ids      [split single]
            without  (fn [rows] (update rows :pulse (partial mapv #(-> %
                                                                       (dissoc :entity_id)
                                                                       (update :parameters json/decode)))))
            before   (into {} (map (juxt identity restored-rows)) ids)
            eids     (t2/select-fn-set :entity_id :pulse :id [:in ids])]
        (migrate!)
        (t2/delete! :pulse :id [:in ids])
        (restore!)
        (is (= (set ids) (set (t2/select-pks-vec :pulse :dashboard_id dash-id))))
        (doseq [id ids]
          (testing id
            (is (= (without (before id)) (without (restored-rows id))))))
        (is (empty? (filter eids (t2/select-fn-set :entity_id :pulse :id [:in ids]))) "they have new entity_ids")
        (testing "a second restore keeps them"
          (let [after (into {} (map (juxt identity restored-rows)) ids)]
            (restore!)
            (is (= after (into {} (map (juxt identity restored-rows)) ids))))))))
  (testing "the legacy id is kept above the ids the database generates next, and a later pulse gets a free id"
    (with-subscriptions-setup! [dash-id card-id]
      (let [pulse-id (create-subscription! dash-id {} [{:card_id card-id :position 0}] [(email-channel)])
            _        (migrate!)
            next-id  (let [id (insert-bare-pulse!)]
                       (t2/delete! :pulse :id id)
                       (inc id))]
        (t2/update! :notification_dashboard {:legacy_pulse_id pulse-id} {:legacy_pulse_id next-id})
        (t2/delete! :pulse :id pulse-id)
        (restore!)
        (is (=? [{:dashboard_id dash-id}] (t2/select :pulse :id next-id)))
        (is (< next-id (insert-bare-pulse!)))))))
