(ns metabase.notification.models-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.models-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.channel.rest.api.channel-test :as api.channel-test]
   [metabase.events.core :as events]
   [metabase.notification.db.write]
   [metabase.notification.models :as models.notification]
   [metabase.notification.stored :as notification.stored]
   [metabase.notification.task.send :as task.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.notification.write :as notification.write]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.recognitum :as u.rec]
   [recognitum.core :as rec]
   [toucan2.core :as t2])
  (:import
   (metabase.notification.write CreatorChanges)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :web-server))

(def default-system-event-notification
  {:payload_type :notification/system-event
   :active       true})

(def default-user-invited-subscription
  {:type       :notification-subscription/system-event
   :event_name :event/user-invited})

(def default-card-created-subscription
  {:type       :notification-subscription/system-event
   :event_name :event/card-create})

(defn- refusal
  "The message with which [[notification.stored/seal-stored-notification]] refuses `notification`; nil when it
  seals."
  [notification]
  (try
    (notification.stored/seal-stored-notification notification)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(defn- system-event-notification
  "A system event notification with `subscriptions` and `handlers`."
  [subscriptions handlers]
  (assoc default-system-event-notification :subscriptions subscriptions :handlers handlers))

;; ------------------------------------------------------------------------------------------------;;
;;                                      Life cycle test                                            ;;
;; ------------------------------------------------------------------------------------------------;;

(deftest writes-take-sealed-write-values-test
  (mt/with-model-cleanup [:model/Notification]
    (testing "control: a notification written with no actor is stored"
      (is (some? (notification.tu/create-notification! {:payload_type :notification/system-event} [] []))))
    (let [notification {:payload_type :notification/system-event :subscriptions [] :handlers []}
          insert       (notification.tu/notification-without-actor! notification)]
      (testing "a plain map with a write's entries is refused"
        (is (thrown-with-msg? Exception #"write! takes a sealed value, not an unsealed"
                              (u.rec/write! (into {} insert)))))
      (testing "a stored notification alone is not a write"
        (is (thrown-with-msg? IllegalArgumentException #"No implementation of method: :-write!"
                              (u.rec/write! (notification.stored/seal-stored-notification notification)))))))
  (mt/with-temp [:model/Notification {noti-id :id} {:payload_type :notification/card
                                                    :payload_id   1337
                                                    :creator_id   (mt/user->id :crowberto)}]
    (let [change (mt/with-current-user (mt/user->id :crowberto)
                   (notification.write/seal! (notification.write/creator-change-draft (models.notification/current-viewer)
                                                                                      {:id noti-id :payload {:card_id nil}}
                                                                                      (mt/user->id :rasta))))]
      (testing "a plain map among the creator changes fails the batch's check"
        (is (thrown-with-msg? Exception #"failed 1 check"
                              (rec/seal (assoc (rec/draft CreatorChanges) ::notification.write/changes [(into {} change)]))))
        (is (= (mt/user->id :crowberto) (t2/select-one-fn :creator_id :model/Notification :id noti-id))))
      (testing "control: the creator of a creator change is written"
        (u.rec/write! (rec/seal (assoc (rec/draft CreatorChanges) ::notification.write/changes [change])))
        (is (= (mt/user->id :rasta) (t2/select-one-fn :creator_id :model/Notification :id noti-id)))))))

(deftest notification-type-test
  (mt/with-model-cleanup [:model/Notification]
    (testing "success if :payload_type is supported"
      (is (some? (t2/select-one
                  :model/Notification
                  :id (:id (notification.tu/create-notification! {:payload_type :notification/system-event} [] []))))))
    (testing "failed if payload_type is invalid"
      (is (re-find #"Invalid notification: payload_type"
                   (str (refusal {:payload_type :notification/not-existed})))))))

(deftest delete-notification-clean-up-payload-test
  (testing "cleanup :model/NotificationCard on delete"
    (notification.tu/with-card-notification [notification {}]
      (let [notification-card-id (-> notification :payload :id)]
        (testing "sanity check"
          (is (t2/exists? :model/NotificationCard :id notification-card-id)))
        (testing "delete notification will delete notification card"
          (t2/delete! :model/Notification :id (:id notification))
          (is (not (t2/exists? :model/NotificationCard :id notification-card-id))))))))

(deftest delete-card-cleans-up-notifications-test
  (testing "deleting a card should remove all associated notifications, both active and inactive"
    (notification.tu/with-notification-cleanup!
      (mt/with-temp [:model/Card {card-id :id} {:name          "alert cleanup test card"
                                                :dataset_query (mt/mbql-query products {:aggregation [[:count]]})}]
        (let [active-notification   (notification.tu/create-notification!
                                     {:payload_type :notification/card
                                      :payload      {:card_id card-id}
                                      :creator_id   (mt/user->id :crowberto)}
                                     []
                                     [])
              inactive-notification (notification.tu/create-notification!
                                     {:payload_type :notification/card
                                      :payload      {:card_id card-id}
                                      :active       false
                                      :creator_id   (mt/user->id :crowberto)}
                                     []
                                     [])]
          (testing "sanity: both notifications and notification cards exist"
            (is (t2/exists? :model/Notification :id (:id active-notification)))
            (is (t2/exists? :model/Notification :id (:id inactive-notification)))
            (is (= 2 (t2/count :model/NotificationCard :card_id card-id))))
          (t2/delete! :model/Card :id card-id)
          (testing "both notifications should be removed when the card is deleted"
            (is (not (t2/exists? :model/Notification :id (:id active-notification))))
            (is (not (t2/exists? :model/Notification :id (:id inactive-notification)))))
          (testing "notification card payloads should also be removed"
            (is (not (t2/exists? :model/NotificationCard :card_id card-id)))))))))

(deftest notification-subscription-type-test
  (mt/with-model-cleanup [:model/Notification]
    (testing "success path"
      (let [noti (notification.tu/create-notification! default-system-event-notification
                                                       [{:type       :notification-subscription/system-event
                                                         :event_name :event/card-create}]
                                                       [])]
        (is (some? (t2/select-one :model/NotificationSubscription :notification_id (:id noti))))))
    (testing "fail if type is system event but event-name is nil"
      (is (re-find #"not valid for its type"
                   (str (refusal (system-event-notification [{:type :notification-subscription/system-event}] []))))))
    (testing "fail if type is cron but cron_schedule is nil"
      (is (re-find #"not valid for its type"
                   (str (refusal (system-event-notification [{:type :notification-subscription/cron}] []))))))
    (testing "fail if type is system event but has cron_schedule"
      (is (re-find #"not valid for its type"
                   (str (refusal (system-event-notification [{:type          :notification-subscription/system-event
                                                              :event_name    :event/card-create
                                                              :cron_schedule "0 * * * * ? *"}]
                                                            []))))))))

(deftest notification-subscription-event-name-test
  (mt/with-model-cleanup [:model/Notification]
    (testing "success path"
      ;; we derive other keywords into this hierarchy
      ;; like ::api-events, :metabase.audit-app.events.audit-log/remote-sync-event, etc. This was non-deterministic
      ;; for a long time
      (let [random-event (first (filter (comp #{"event"} namespace)
                                        (events/descendants :metabase/event)))
            noti         (notification.tu/create-notification! default-system-event-notification
                                                               [{:type       :notification-subscription/system-event
                                                                 :event_name random-event}]
                                                               [])]
        (is (some? (t2/select-one :model/NotificationSubscription :notification_id (:id noti))))))
    (testing "failed if type is invalid"
      (is (thrown-with-msg? Exception #"Must be a namespaced keyword under :event, got: :user-join"
                            (notification.tu/create-notification! default-system-event-notification
                                                                  [{:type       :notification-subscription/system-event
                                                                    :event_name :user-join}]
                                                                  []))))))

(deftest create-notification!+hydration-keys-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Channel         chn-1        (assoc api.channel-test/default-test-channel :name "Channel 1")
                   :model/Channel         chn-2        (assoc api.channel-test/default-test-channel :name "Channel 2")
                   :model/ChannelTemplate tmpl         {:channel_type (:type chn-1)
                                                        :name         "My Template"}
                   :model/PermissionsGroup group       {:name "Rasta and Lucky"}
                   :model/PermissionsGroupMembership _ {:group_id (:id group)
                                                        :user_id  (mt/user->id :rasta)}
                   :model/PermissionsGroupMembership _ {:group_id (:id group)
                                                        :user_id (mt/user->id :lucky)}]
      (testing "create a notification with 2 subscriptions with 2 handlers that has 2 recipients"
        (let [noti (notification.tu/create-notification!
                    default-system-event-notification
                    [default-user-invited-subscription
                     default-card-created-subscription]
                    [{:channel_type (:type chn-1)
                      :channel_id   (:id chn-1)
                      :template_id  (:id tmpl)
                      :recipients   [{:type     :notification-recipient/user
                                      :user_id  (mt/user->id :rasta)}
                                     {:type                 :notification-recipient/group
                                      :permissions_group_id (:id group)}]}
                     {:channel_type (:type chn-1)
                      :channel_id   (:id chn-2)
                      :recipients   [{:type     :notification-recipient/user
                                      :user_id  (mt/user->id :crowberto)}]}])]
          (testing "hydrate subscriptions"
            (is (=? [default-user-invited-subscription
                     default-card-created-subscription]
                    (:subscriptions (t2/hydrate noti :subscriptions)))))
          (testing "hydrate handlers"
            (is (=? [{:channel_type (:type chn-1)
                      :channel_id   (:id chn-1)
                      :template_id  (:id tmpl)}
                     {:channel_type (:type chn-2)
                      :channel_id   (:id chn-2)
                      :template_id  nil}]
                    (:handlers (t2/hydrate noti :handlers)))))
          (let [noti-handler (t2/select-one :model/NotificationHandler :channel_id (:id chn-1) :template_id (:id tmpl))]
            (testing "hydrate template + channel"
              (is (=? {:channel_type (:type chn-1)
                       :channel_id   (:id chn-1)
                       :channel      {:id (:id chn-1)
                                      :name "Channel 1"}
                       :template_id  (:id tmpl)
                       :template     {:id (:id tmpl)
                                      :name "My Template"}}
                      (t2/hydrate noti-handler :template :channel))))
            (testing "hydrate recipients will also hydrate users and members of groups"
              (is (=? [{:type     :notification-recipient/user
                        :user_id  (mt/user->id :rasta)
                        :user     {:id    (mt/user->id :rasta)
                                   :email "rasta@metabase.com"}}
                       {:type                 :notification-recipient/group
                        :permissions_group_id (:id group)
                        :permissions_group    {:name "Rasta and Lucky"
                                               :members [{:id    (mt/user->id :lucky)
                                                          :email "lucky@metabase.com"}
                                                         {:id    (mt/user->id :rasta)
                                                          :email "rasta@metabase.com"}]}}]
                      (:recipients (t2/hydrate noti-handler [:recipients :recipients-detail])))))))))))

(deftest delete-template-set-null-on-existing-handlers-test
  (testing "if a channel template is deleted, then set null on existing notification_handler"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Channel         chn-1   (assoc api.channel-test/default-test-channel :name "Channel 1")
                     :model/ChannelTemplate tmpl-1 {:channel_type (:type chn-1)}]
        (let [noti (notification.tu/create-notification!
                    default-system-event-notification
                    [default-user-invited-subscription]
                    [{:channel_type (:type chn-1)
                      :channel_id   (:id chn-1)
                      :template_id  (:id tmpl-1)
                      :recipients   [{:type     :notification-recipient/user
                                      :user_id  (mt/user->id :rasta)}]}])]
          (t2/delete! :model/ChannelTemplate :id (:id tmpl-1))
          (is (=? {:template_id nil} (t2/select-one :model/NotificationHandler :notification_id (:id noti)))))))))

(deftest cross-check-channel-type-and-template-type-test
  (testing "can't create a handler with a template that has different channel type"
    (mt/with-temp [:model/Channel         chn-1  {:type    :channel/slack
                                                  :details {:channel "#general"}}
                   :model/ChannelTemplate tmpl-1 notification.tu/channel-template-email-with-handlebars-body]
      (is (= "The template is for a different channel than the destination."
             (refusal (system-event-notification [] [{:channel_type :channel/slack
                                                      :channel_id   (:id chn-1)
                                                      :template_id  (:id tmpl-1)}]))))))
  (testing "can't update a handler with a template that has different channel type"
    (mt/with-temp [:model/ChannelTemplate     email-tmpl notification.tu/channel-template-email-with-handlebars-body
                   :model/ChannelTemplate     slack-tmpl {:channel_type :channel/slack}
                   :model/Notification        noti       {}
                   :model/NotificationHandler handler    {:channel_type    :channel/slack
                                                          :notification_id (:id noti)
                                                          :template_id     (:id slack-tmpl)}]
      (let [update-to (fn [template-id]
                        (refusal (assoc (system-event-notification [] [{:id           (:id handler)
                                                                        :channel_type :channel/slack
                                                                        :template_id  template-id}])
                                        :id (:id noti))))]
        (testing "control: the handler's own template"
          (is (nil? (update-to (:id slack-tmpl)))))
        (is (= "The template is for a different channel than the destination."
               (update-to (:id email-tmpl))))))))

(deftest notification-recipient-types-test
  (mt/with-model-cleanup [:model/Notification]
    (let [insert! (fn [info]
                    (notification.tu/create-notification! default-system-event-notification
                                                          []
                                                          [{:channel_type :channel/email
                                                            :recipients   [info]}]))
          refused (fn [info]
                    (str (refusal (system-event-notification [] [{:channel_type :channel/email
                                                                  :recipients   [info]}]))))]
      (testing "notifciation-recipient/user"
        (testing "success with user_id"
          (is (some? (insert! {:type :notification-recipient/user
                               :user_id (mt/user->id :rasta)}))))
        (testing "fail without user_id"
          (is (re-find #"not valid for its type"
                       (refused {:type :notification-recipient/user}))))
        (testing "fail if has group_id"
          (is (re-find #"not valid for its type"
                       (refused {:type                 :notification-recipient/user
                                 :user_id              (mt/user->id :rasta)
                                 :permissions_group_id 1}))))
        (testing "fail if has details"
          (is (re-find #"not valid for its type"
                       (refused {:type    :notification-recipient/user
                                 :user_id (mt/user->id :rasta)
                                 :details {:something :new}})))))
      (testing "notifciation-recipient/group"
        (testing "success with group_id"
          (is (some? (insert! {:type                 :notification-recipient/group
                               :permissions_group_id (t2/select-one-pk :model/PermissionsGroup)}))))
        (testing "fail without group_id"
          (is (re-find #"not valid for its type"
                       (refused {:type :notification-recipient/group}))))
        (testing "fail if has user_id"
          (is (re-find #"not valid for its type"
                       (refused {:type                 :notification-recipient/group
                                 :permissions_group_id (t2/select-one-pk :model/PermissionsGroup)
                                 :user_id              1}))))
        (testing "fail if has details"
          (is (re-find #"not valid for its type"
                       (refused {:type                 :notification-recipient/group
                                 :permissions_group_id (t2/select-one-pk :model/PermissionsGroup)
                                 :details              {:something :new}})))))
      (testing "notifciation-recipient/raw-value"
        (testing "success with value"
          (is (some? (insert! {:type    :notification-recipient/raw-value
                               :details {:value "ngoc@metabase.com"}}))))
        (testing "fail if details does not match schema"
          (is (re-find #"not valid for its type"
                       (refused {:type    :notification-recipient/raw-value
                                 :details {:value "ngoc@metabase.com"
                                           :extra true}}))))
        (testing "fail without value"
          (is (re-find #"not valid for its type"
                       (refused {:type :notification-recipient/raw-value}))))
        (testing "if has user_id"
          (is (re-find #"not valid for its type"
                       (refused {:type    :notification-recipient/raw-value
                                 :user_id 1
                                 :details {:value "ngoc@metabase.com"}}))))
        (testing "if has permissions_group_id"
          (is (re-find #"not valid for its type"
                       (refused {:type                 :notification-recipient/raw-value
                                 :permissions_group_id 1
                                 :details              {:value "ngoc@metabase.com"}}))))))))

(deftest update-subscription-trigger-test
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (mt/with-temp [:model/Notification {noti-id :id}]
      (testing "a trigger is created when create a notification subscription"
        (let [sub-id (u.rec/with-unproven-write [:model/NotificationSubscription]
                       "test: the act; the insert hook creates the trigger"
                       (t2/insert-returning-pk! :model/NotificationSubscription {:type            :notification-subscription/cron
                                                                                 :cron_schedule   "0 * * * * ? *"
                                                                                 :notification_id noti-id}))]
          (is (= [(notification.tu/subscription->trigger-info
                   sub-id
                   "0 * * * * ? *")]
                 (notification.tu/send-notification-triggers sub-id)))
          (testing "update trigger when cron schedule is changed"
            (u.rec/with-unproven-write [:model/NotificationSubscription]
              "test: the act; the update hook moves the trigger"
              (t2/update! :model/NotificationSubscription :id sub-id {:cron_schedule "1 * * * * ? *"}))
            (is (= [(notification.tu/subscription->trigger-info
                     sub-id
                     "1 * * * * ? *")]
                   (notification.tu/send-notification-triggers sub-id))))
          (testing "delete the trigger when type changes"
            (u.rec/with-unproven-write [:model/NotificationSubscription]
              "test: the act; the update hook removes the trigger"
              (t2/update! :model/NotificationSubscription :id sub-id {:type :notification-subscription/system-event
                                                                  :cron_schedule nil
                                                                  :event_name :event/card-create}))
            (is (empty? (notification.tu/send-notification-triggers sub-id))))))
      (testing "delete the trigger when delete subscription"
        (let [sub-id (u.rec/with-unproven-write [:model/NotificationSubscription]
                       "test setup: a subscription whose trigger the delete removes"
                       (t2/insert-returning-pk! :model/NotificationSubscription {:type            :notification-subscription/cron
                                                                                 :cron_schedule   "0 * * * * ? *"
                                                                                 :notification_id noti-id}))]
          (is (not-empty (notification.tu/send-notification-triggers sub-id)))
          (t2/delete! :model/NotificationSubscription :id sub-id)
          (is (empty? (notification.tu/send-notification-triggers sub-id)))))
      (testing "delete notification will delete all subscription triggers"
        (let [sub-id (u.rec/with-unproven-write [:model/NotificationSubscription]
                       "test setup: a subscription whose trigger the delete removes"
                       (t2/insert-returning-pk! :model/NotificationSubscription {:type            :notification-subscription/cron
                                                                                 :cron_schedule   "0 * * * * ? *"
                                                                                 :notification_id noti-id}))]
          (is (not-empty (notification.tu/send-notification-triggers sub-id)))
          (t2/delete! :model/Notification :id noti-id)
          (is (empty? (notification.tu/send-notification-triggers sub-id))))))))

(deftest subscription-trigger-timezone-is-report-timezone-test
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (mt/with-temporary-setting-values [report-timezone "Asia/Ho_Chi_Minh"]
      (mt/with-temp [:model/Notification {noti-id :id}]
        (testing "trigger timezone is report timezone"
          (let [sub-id (u.rec/with-unproven-write [:model/NotificationSubscription]
                         "test: the act; the insert hook creates the trigger"
                         (t2/insert-returning-pk! :model/NotificationSubscription {:type            :notification-subscription/cron
                                                                                   :cron_schedule   "0 * * * * ? *"
                                                                                   :notification_id noti-id}))]
            (is (= [(notification.tu/subscription->trigger-info
                     sub-id
                     "0 * * * * ? *"
                     "Asia/Ho_Chi_Minh")]
                   (notification.tu/send-notification-triggers sub-id)))))))))

(deftest archive-notification-triggers-test
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (notification.tu/with-temp-notification
      [{id :id} {:notification  {:active true :payload_type :notification/testing}
                 :subscriptions [{:type          :notification-subscription/cron
                                  :cron_schedule "0 * * * * ? *"}
                                 {:type          :notification-subscription/cron
                                  :cron_schedule "1 * * * * ? *"}]}]
      (testing "sanity check that it has a trigger to begin with"
        (is (= 2 (count (notification.tu/notification-triggers id)))))
      (testing "disabled notification should remove triggers"
        (u.rec/with-unproven-write [:model/Notification]
          "test: the act; the update hook removes the triggers"
          (t2/update! :model/Notification :id id {:active false}))
        (is (empty? (notification.tu/notification-triggers id))))
      (testing "activate notification should restore triggers"
        (u.rec/with-unproven-write [:model/Notification]
          "test: the act; the update hook restores the triggers"
          (t2/update! :model/Notification :id id {:active true}))
        (is (= 2 (count (notification.tu/notification-triggers id))))))))

(deftest v-alerts-schedule-type-test
  (mt/when-ee-evailable
   (testing "schedule types"
     (doseq [[schedule-type cron-schedule ui-display-type]
             [["by the minute" "0 * * * * ? *"    :cron/builder] ;; every minute
              ["by the minute" "0 0/10 * * * ? *" :cron/builder] ;; every 10 minutes
              ["hourly"        "0 8 * * * ? *"    :cron/builder] ;; every hour
              ["daily"         "0 0 2 * * ? *"    :cron/builder] ;; every day
              ["custom"        "0 0 0/4 * * ? *"   :cron/raw]     ;; every 4 hours starting at midnight #60427
              ["monthly"       "0 0 8 1 * ? *"    :cron/builder] ;; every first day of the month
              ["custom"        "0 * * * * ? *"    :cron/raw]]]
       (notification.tu/with-card-notification
         [notification {:subscriptions [{:type            :notification-subscription/cron
                                         :cron_schedule   cron-schedule
                                         :ui_display_type ui-display-type}]}]
         (let [get-schedule-type (fn []
                                   (:schedule_type (t2/select-one :v_alerts :entity_id (:id notification))))]
           (testing (str schedule-type " schedule with cron " cron-schedule "result" (t2/select-one :v_alerts :entity_id (:id notification)))
             (is (= schedule-type (get-schedule-type))))))))))

(deftest ^:parallel not-null-columns-refuse-nil-test
  (testing "a column the app DB declares NOT NULL refuses nil in a stored notification"
    (let [passes? (fn [notification]
                    (true? (rec/check (notification.stored/stored-notification-draft notification) rec/every)))
          card    {:payload_type :notification/card :creator_id 1}]
      (testing "control: an active notification, an active handler, and card settings with an id"
        (is (passes? {:payload_type :notification/system-event :active true}))
        (is (passes? (system-event-notification [] [{:channel_type :channel/email :active true}])))
        (is (passes? (assoc card :payload {:id 1 :card_id 1 :send_condition :has_result :send_once false}))))
      (testing "a notification whose active flag is nil"
        (is (not (passes? {:payload_type :notification/system-event :active nil}))))
      (testing "a handler whose active flag is nil"
        (is (not (passes? (system-event-notification [] [{:channel_type :channel/email :active nil}])))))
      (testing "card settings whose id is nil"
        (is (not (passes? (assoc card :payload {:id nil :card_id 1 :send_condition :has_result :send_once false}))))))))
