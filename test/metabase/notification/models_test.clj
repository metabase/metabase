(ns metabase.notification.models-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.models-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.channel.rest.api.channel-test :as api.channel-test]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.payload.core :as notification.payload]
   [metabase.notification.permissions :as notification.permissions]
   [metabase.notification.stored :as notification.stored]
   [metabase.notification.task.send :as task.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.notification.write :as notification.write]
   [metabase.permissions.core :as perms]
   [metabase.queries.models.card :as queries.card]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.malli.registry :as mr]
   [toucan2.core :as t2]
   [toucan2.tools.with-temp :as t2.with-temp]))

(def ^:private per-part-update-growth
  "The statements the update of a Notification adds for the 4 handlers between 2 and 6 when each handler gets its own
  template id: the before-update SELECT and UPDATE of a template and of its handler, 4 for each."
  16)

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

;; ------------------------------------------------------------------------------------------------;;
;;                                      Life cycle test                                            ;;
;; ------------------------------------------------------------------------------------------------;;

(defn- refusal
  "The message with which `notification`, in the API's shape, is refused as a stored notification; nil when it is
  valid."
  [notification]
  (try
    (notification.stored/seal-stored-notification notification)
    nil
    (catch clojure.lang.ExceptionInfo e
      (ex-message e))))

(deftest notification-type-test
  (testing "success if :payload_type is supported"
    (is (nil? (refusal {:payload_type :notification/system-event}))))
  (testing "failed if payload_type is invalid"
    (is (some? (refusal {:payload_type :notification/not-existed})))))

(deftest direct-writes-are-refused-test
  (doseq [model [:model/Notification :model/NotificationSubscription :model/NotificationHandler
                 :model/NotificationRecipient :model/NotificationCard :model/NotificationDashboard
                 :model/NotificationDashboardCard]]
    (testing model
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is a proven model"
                            (t2/insert! model {:created_at :%now}))))))

(defn- permitted?
  "Whether `thunk`, which seals a write of the current user, throws no 403."
  [thunk]
  (try
    (thunk)
    true
    (catch clojure.lang.ExceptionInfo e
      (if (= 403 (:status-code (ex-data e))) false (throw e)))))

(defn- may-create? [notification]
  (permitted? #(notification.write/new-notification notification nil)))

(defn- may-update?
  "Whether the current user may make `existing`, a hydrated notification, the same with `changes`."
  [existing changes]
  (permitted? #(notification.write/notification-update (merge existing changes) existing nil nil)))

(deftest reassign-creator-test
  (notification.tu/with-card-notification
    [noti {:notification {:creator_id (mt/user->id :rasta)}}]
    (let [reassign {:creator_id (mt/user->id :lucky)}]
      (testing "non-superusers cannot reassign creator_id, not even the creator"
        (mt/with-current-user (mt/user->id :rasta)
          (is (false? (may-update? noti reassign)))))
      (testing "superusers can reassign creator_id"
        (mt/with-current-user (mt/user->id :crowberto)
          (is (true? (may-update? noti reassign)))))
      (testing "echoing the unchanged creator_id is allowed for the creator"
        (mt/with-current-user (mt/user->id :rasta)
          (is (true? (may-update? noti {:creator_id (mt/user->id :rasta)}))))))))

(deftest subscription-schema-checks-cron-schedule-test
  (let [subscription {:type :notification-subscription/cron :notification_id 1}]
    (is (mr/validate ::models.notification/NotificationSubscription (assoc subscription :cron_schedule "0 * * * * ? *")))
    (is (not (mr/validate ::models.notification/NotificationSubscription (assoc subscription :cron_schedule "not a cron"))))))

(deftest delete-notification-clean-up-payload-test
  (testing "cleanup :model/NotificationCard on delete"
    (notification.tu/with-card-notification [notification {}]
      (let [notification-card-id (-> notification :payload :id)]
        (testing "sanity check"
          (is (t2/exists? :model/NotificationCard :id notification-card-id)))
        (testing "delete notification will delete notification card"
          (models.notification/delete-notifications! [(:id notification)])
          (is (not (t2/exists? :model/NotificationCard :id notification-card-id))))))))

(deftest delete-card-cleans-up-notifications-test
  (testing "deleting a card should remove all associated notifications, both active and inactive"
    (notification.tu/with-notification-cleanup!
      (mt/with-temp [:model/Card {card-id :id} {:name          "alert cleanup test card"
                                                :dataset_query (mt/mbql-query products {:aggregation [[:count]]})}]
        (let [[active-notification]   (notification.tu/create-notifications! [{:payload_type :notification/card
                                                                               :payload      {:card_id card-id}
                                                                               :creator_id   (mt/user->id :crowberto)
                                                                               :subscriptions []
                                                                               :handlers []}])
              inactive-notification (first (notification.tu/create-notifications! [{:payload_type :notification/card
                                                                                    :payload      {:card_id card-id}
                                                                                    :active       false
                                                                                    :creator_id   (mt/user->id :crowberto)
                                                                                    :subscriptions []
                                                                                    :handlers []}]))]
          (testing "sanity: both notifications and notification cards exist"
            (is (t2/exists? :model/Notification :id (:id active-notification)))
            (is (t2/exists? :model/Notification :id (:id inactive-notification)))
            (is (= 2 (t2/count :model/NotificationCard :card_id card-id))))
          (queries.card/delete-cards! [card-id])
          (testing "both notifications should be removed when the card is deleted"
            (is (not (t2/exists? :model/Notification :id (:id active-notification))))
            (is (not (t2/exists? :model/Notification :id (:id inactive-notification)))))
          (testing "notification card payloads should also be removed"
            (is (not (t2/exists? :model/NotificationCard :card_id card-id)))))))))

(defn- subscription-refusal
  "The message with which a system event notification with `subscription` is refused; nil when it is valid."
  [subscription]
  (refusal {:payload_type :notification/system-event, :subscriptions [subscription]}))

(deftest notification-subscription-type-test
  (testing "success path"
    (is (nil? (subscription-refusal {:type :notification-subscription/system-event, :event_name :event/card-create}))))
  (testing "fail if type is system event but event-name is nil"
    (is (some? (subscription-refusal {:type :notification-subscription/system-event}))))
  (testing "fail if type is cron but cron_schedule is nil"
    (is (some? (subscription-refusal {:type :notification-subscription/cron}))))
  (testing "fail if type is system event but has cron_schedule"
    (is (some? (subscription-refusal {:type          :notification-subscription/system-event
                                      :event_name    :event/card-create
                                      :cron_schedule "0 * * * * ? *"})))))

(deftest notification-subscription-event-name-test
  (testing "success path"
    ;; we derive other keywords into this hierarchy
    ;; like ::api-events, :metabase.audit-app.events.audit-log/remote-sync-event, etc. This was non-deterministic
    ;; for a long time
    (let [random-event (first (filter (comp #{"event"} namespace)
                                      (events/descendants :metabase/event)))]
      (is (nil? (subscription-refusal {:type :notification-subscription/system-event, :event_name random-event})))))
  (testing "failed if the event name has no event namespace"
    (is (thrown-with-msg? Exception #"Must be a namespaced keyword under :event, got: :user-join"
                          (notification.tu/create-notifications!
                           [(assoc default-system-event-notification
                                   :subscriptions [{:type       :notification-subscription/system-event
                                                    :event_name :user-join}])])))))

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
        (let [[noti] (notification.tu/create-notifications! [(assoc default-system-event-notification :subscriptions [default-user-invited-subscription
                                                                                                                      default-card-created-subscription] :handlers [{:channel_type (:type chn-1)
                                                                                                                                                                     :channel_id   (:id chn-1)
                                                                                                                                                                     :template_id  (:id tmpl)
                                                                                                                                                                     :recipients   [{:type     :notification-recipient/user
                                                                                                                                                                                     :user_id  (mt/user->id :rasta)}
                                                                                                                                                                                    {:type                 :notification-recipient/group
                                                                                                                                                                                     :permissions_group_id (:id group)}]}
                                                                                                                                                                    {:channel_type (:type chn-1)
                                                                                                                                                                     :channel_id   (:id chn-2)
                                                                                                                                                                     :recipients   [{:type     :notification-recipient/user
                                                                                                                                                                                     :user_id  (mt/user->id :crowberto)}]}])])]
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
        (let [[noti] (notification.tu/create-notifications! [(assoc default-system-event-notification :subscriptions [default-user-invited-subscription] :handlers [{:channel_type (:type chn-1)
                                                                                                                                                                     :channel_id   (:id chn-1)
                                                                                                                                                                     :template_id  (:id tmpl-1)
                                                                                                                                                                     :recipients   [{:type     :notification-recipient/user
                                                                                                                                                                                     :user_id  (mt/user->id :rasta)}]}])])]
          (t2/delete! :model/ChannelTemplate :id (:id tmpl-1))
          (is (=? {:template_id nil} (t2/select-one :model/NotificationHandler :notification_id (:id noti)))))))))

(deftest cross-check-channel-type-and-template-type-test
  (let [handler (fn [template]
                  {:channel_type :channel/email
                   :template     template
                   :recipients   [{:type :notification-recipient/user, :user_id (mt/user->id :rasta)}]})]
    (mt/with-current-user (mt/user->id :crowberto)
      (testing "can't create a handler with a template that has different channel type"
        (is (thrown-with-msg? Exception #"Channel type and template type mismatch"
                              (notification.write/new-notification
                               {:payload_type :notification/testing
                                :handlers     [(handler {:channel_type :channel/slack})]}
                               nil))))
      (testing "can't update a handler with a template that has different channel type"
        (notification.tu/with-temp-notification
          [existing {:notification {:payload_type :notification/testing}
                     :handlers     [(handler notification.tu/channel-template-email-with-handlebars-body)]}]
          (is (thrown-with-msg? Exception #"Channel type and template type mismatch"
                                (notification.write/notification-update
                                 (assoc-in existing [:handlers 0 :template] {:channel_type :channel/slack})
                                 existing nil nil))))))))

(deftest notification-recipient-types-test
  (let [refusal (fn [recipient]
                  (refusal {:payload_type :notification/testing
                            :handlers     [{:channel_type :channel/email :recipients [recipient]}]}))]
    (testing "notifciation-recipient/user"
      (testing "success with user_id"
        (is (nil? (refusal {:type :notification-recipient/user
                            :user_id (mt/user->id :rasta)}))))
      (testing "fail without user_id"
        (is (some? (refusal {:type :notification-recipient/user}))))
      (testing "fail if has group_id"
        (is (some? (refusal {:type                 :notification-recipient/user
                             :user_id              (mt/user->id :rasta)
                             :permissions_group_id 1}))))
      (testing "fail if has details"
        (is (some? (refusal {:type    :notification-recipient/user
                             :user_id (mt/user->id :rasta)
                             :details {:something :new}})))))
    (testing "notifciation-recipient/group"
      (testing "success with group_id"
        (is (nil? (refusal {:type                 :notification-recipient/group
                            :permissions_group_id (t2/select-one-pk :model/PermissionsGroup)}))))
      (testing "fail without group_id"
        (is (some? (refusal {:type :notification-recipient/group}))))
      (testing "fail if has user_id"
        (is (some? (refusal {:type                 :notification-recipient/group
                             :permissions_group_id (t2/select-one-pk :model/PermissionsGroup)
                             :user_id              1}))))
      (testing "fail if has details"
        (is (some? (refusal {:type                 :notification-recipient/group
                             :permissions_group_id (t2/select-one-pk :model/PermissionsGroup)
                             :details              {:something :new}})))))
    (testing "notifciation-recipient/raw-value"
      (testing "success with value"
        (is (nil? (refusal {:type    :notification-recipient/raw-value
                            :details {:value "ngoc@metabase.com"}}))))
      (testing "fail if details does not match schema"
        (is (some? (refusal {:type    :notification-recipient/raw-value
                             :details {:value "ngoc@metabase.com"
                                       :extra true}}))))
      (testing "fail without value"
        (is (some? (refusal {:type :notification-recipient/raw-value}))))
      (testing "if has user_id"
        (is (some? (refusal {:type    :notification-recipient/raw-value
                             :user_id 1
                             :details {:value "ngoc@metabase.com"}}))))
      (testing "if has permissions_group_id"
        (is (some? (refusal {:type                 :notification-recipient/raw-value
                             :permissions_group_id 1
                             :details              {:value "ngoc@metabase.com"}})))))))

(defn- set-subscriptions!
  "Replace the subscriptions of the notification `noti-id` with `subscriptions` through its update."
  [noti-id subscriptions]
  (let [existing (models.notification/hydrate-notification (t2/select-one :model/Notification :id noti-id))]
    (notification.tu/update-notification! existing (assoc existing :subscriptions subscriptions))))

(defn- create-cron-subscription!
  "Add a cron subscription to the notification `noti-id` through its update and return its id."
  [noti-id cron-schedule]
  (let [existing (models.notification/hydrate-notification (t2/select-one :model/Notification :id noti-id))
        known    (into #{} (map :id) (:subscriptions existing))]
    (set-subscriptions! noti-id (conj (vec (:subscriptions existing))
                                      {:type          :notification-subscription/cron
                                       :cron_schedule cron-schedule}))
    (first (remove known (t2/select-pks-vec :model/NotificationSubscription :notification_id noti-id)))))

(deftest update-subscription-trigger-test
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (mt/with-temp [:model/Notification {noti-id :id}]
      (testing "a trigger is created when create a notification subscription"
        (let [sub-id (create-cron-subscription! noti-id "0 * * * * ? *")]
          (is (= [(notification.tu/subscription->trigger-info
                   sub-id
                   "0 * * * * ? *")]
                 (notification.tu/send-notification-triggers sub-id)))
          (testing "update trigger when cron schedule is changed"
            (set-subscriptions! noti-id [{:id sub-id :type :notification-subscription/cron :cron_schedule "1 * * * * ? *"}])
            (is (= [(notification.tu/subscription->trigger-info
                     sub-id
                     "1 * * * * ? *")]
                   (notification.tu/send-notification-triggers sub-id))))
          (testing "delete the trigger when type changes"
            (set-subscriptions! noti-id [{:id            sub-id
                                          :type          :notification-subscription/system-event
                                          :cron_schedule nil
                                          :event_name    :event/card-create}])
            (is (empty? (notification.tu/send-notification-triggers sub-id))))))
      (testing "delete the trigger when delete subscription"
        (let [sub-id (create-cron-subscription! noti-id "0 * * * * ? *")]
          (is (not-empty (notification.tu/send-notification-triggers sub-id)))
          (set-subscriptions! noti-id [])
          (is (empty? (notification.tu/send-notification-triggers sub-id)))))
      (testing "delete notification will delete all subscription triggers"
        (let [sub-id (create-cron-subscription! noti-id "0 * * * * ? *")]
          (is (not-empty (notification.tu/send-notification-triggers sub-id)))
          (models.notification/delete-notifications! [noti-id])
          (is (empty? (notification.tu/send-notification-triggers sub-id))))))))

(deftest subscription-trigger-timezone-is-report-timezone-test
  (mt/with-temporary-setting-values [report-timezone "Asia/Ho_Chi_Minh"]
    (mt/with-temp-scheduler!
      (task/init! ::task.notification/SendNotifications)
      (mt/with-temp [:model/Notification {noti-id :id}]
        (testing "trigger timezone is report timezone"
          (let [sub-id (create-cron-subscription! noti-id "0 * * * * ? *")]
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
        (notification.tu/set-active! false [id])
        (is (empty? (notification.tu/notification-triggers id))))
      (testing "activate notification should restore triggers"
        (notification.tu/set-active! true [id])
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

(defn- notification-rows
  "`n` Notification rows that differ in what they hold: a Card or a system event payload, a cron or a system event
  subscription, an email handler with a template of its own and users and raw values as recipients, or a Slack handler
  on a Channel."
  [n card-id channel-id]
  (mapv (fn [i]
          (if (even? i)
            {:payload_type  :notification/card
             :active        true
             :creator_id    (mt/user->id :crowberto)
             :payload       {:card_id card-id :send_condition :has_result :send_once false}
             :subscriptions [{:type          :notification-subscription/cron
                              :cron_schedule "0 0 8 * * ? *"}]
             :handlers      [{:channel_type :channel/email
                              :template     (assoc notification.tu/channel-template-email-with-handlebars-body
                                                   :name (mt/random-name))
                              :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}
                                             {:type    :notification-recipient/raw-value
                                              :details {:value "ngoc@metabase.com"}}]}]}
            {:payload_type  :notification/system-event
             :active        true
             :subscriptions [default-user-invited-subscription default-card-created-subscription]
             :handlers      [{:channel_type :channel/slack
                              :channel_id   channel-id
                              :recipients   [{:type    :notification-recipient/raw-value
                                              :details {:value "#general"}}]}
                             {:channel_type :channel/email
                              :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :lucky)}]}]}))
        (range n)))

(defn- do-with-notification-rows!
  "Call `f` with a function of `n` Notification rows, a Card and a Channel, in a scheduler and with the rows it creates
  cleaned up."
  [f]
  (mt/with-temp-scheduler!
    (task/init! ::task.notification/SendNotifications)
    (mt/with-temp [:model/Card    {card-id :id}    {}
                   :model/Channel {channel-id :id} notification.tu/default-can-connect-channel]
      (mt/with-model-cleanup [:model/Notification :model/NotificationCard :model/NotificationSubscription
                              :model/NotificationHandler :model/NotificationRecipient :model/ChannelTemplate]
        (f (fn [n] (notification-rows n card-id channel-id)) card-id channel-id)))))

(deftest write-function-statement-counts-do-not-grow-with-rows-test
  (do-with-notification-rows!
   (fn [rows _card-id _channel-id]
     (testing "creating Notifications with parts of every kind"
       (let [counted (fn [n] (events.tu/statement-count! #(notification.tu/create-notifications! (rows n))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "updating Notifications, some of them already inactive"
       (let [counted (fn [n]
                       (let [ids (mapv :id (notification.tu/create-notifications! (rows n)))]
                         (notification.tu/set-active! false (vec (take-nth 2 ids)))
                         (events.tu/statement-count! #(notification.tu/set-active! false ids))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "reactivating Notifications, some of them already active"
       (let [counted (fn [n]
                       (let [ids (mapv :id (notification.tu/create-notifications! (rows n)))]
                         (notification.tu/set-active! false ids)
                         (notification.tu/set-active! true (vec (take-nth 2 ids)))
                         (events.tu/statement-count! #(notification.tu/set-active! true ids))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "deleting Notifications"
       (let [counted (fn [n]
                       (let [ids (mapv :id (notification.tu/create-notifications! (rows n)))]
                         (events.tu/statement-count! #(models.notification/delete-notifications! ids))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "deleting NotificationRecipients"
       (let [counted (fn [n]
                       (let [ids (mapv :id (notification.tu/create-notifications! (rows n)))
                             recipient-ids (t2/select-pks-vec :model/NotificationRecipient
                                                              :notification_handler_id [:in (t2/select-pks-vec :model/NotificationHandler
                                                                                                               :notification_id [:in ids])])]
                         (events.tu/statement-count! #(models.notification/delete-notification-recipients! recipient-ids))))]
         (counted 2)
         (is (= (counted 2) (counted 6)))))
     (testing "deleting the NotificationRecipients of Users"
       (let [counted (fn [n]
                       (notification.tu/create-notifications! (rows n))
                       (events.tu/statement-count! #(models.notification/delete-notification-recipients-for-users!
                                                     [(mt/user->id :rasta) (mt/user->id :lucky)])))]
         (counted 2)
         (is (= (counted 2) (counted 6))))))))

(deftest update-notification-statement-counts-do-not-grow-with-parts-test
  (do-with-notification-rows!
   (fn [_rows card-id channel-id]
     (let [slack-handler (fn [i]
                           {:channel_type :channel/slack
                            :channel_id   channel-id
                            :recipients   [{:type    :notification-recipient/raw-value
                                            :details {:value (str "#channel-" i)}}]})
           email-handler (fn [_i]
                           {:channel_type :channel/email
                            :template     (assoc notification.tu/channel-template-email-with-handlebars-body
                                                 :name (mt/random-name))
                            :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]})
           cron          (fn [expression] {:type :notification-subscription/cron :cron_schedule expression})
           without-channels (fn [handlers] (mapv #(dissoc % :channel) handlers))
           counted       (fn [handler change n]
                           (let [[created] (notification.tu/create-notifications!
                                            [{:payload_type  :notification/card
                                              :active        true
                                              :creator_id    (mt/user->id :crowberto)
                                              :payload       {:card_id card-id :send_condition :has_result :send_once false}
                                              :subscriptions (vec (repeat n (cron "0 0 8 * * ? *")))
                                              :handlers      (mapv handler (range n))}])
                                 existing  (models.notification/hydrate-notification created)]
                             (events.tu/statement-count! #(notification.tu/update-notification! existing (change existing n)))))]
       (doseq [[part-kind handler change]
               [["removing subscriptions" slack-handler
                 (fn [existing _n] (assoc existing :subscriptions []))]
                ["adding subscriptions" slack-handler
                 (fn [existing n] (update existing :subscriptions into (repeat n (cron "0 0 10 * * ? *"))))]
                ["changing subscriptions" slack-handler
                 (fn [existing _n] (update existing :subscriptions (fn [subscriptions] (mapv #(assoc % :cron_schedule "0 0 9 * * ? *") subscriptions))))]
                ["adding handlers with recipients" slack-handler
                 (fn [existing n] (update existing :handlers (fn [handlers] (into (without-channels handlers) (map slack-handler (range n n))))))]
                ["changing handlers" slack-handler
                 (fn [existing _n] (update existing :handlers (fn [handlers] (mapv #(assoc % :active false) (without-channels handlers)))))]
                ["adding a recipient to each handler" slack-handler
                 (fn [existing _n]
                   (update existing :handlers
                           (fn [handlers]
                             (mapv (fn [handler i]
                                     (update handler :recipients conj {:type    :notification-recipient/raw-value
                                                                       :details {:value (str "#extra-" i)}}))
                                   (without-channels handlers) (range)))))]
                ["changing the recipient of each handler" slack-handler
                 (fn [existing _n]
                   (update existing :handlers
                           (fn [handlers]
                             (mapv (fn [handler]
                                     (update handler :recipients (fn [recipients] (mapv #(assoc-in % [:details :value] "#changed") recipients))))
                                   (without-channels handlers)))))]
                ["changing the template of each handler" email-handler
                 (fn [existing _n]
                   (update existing :handlers
                           (fn [handlers]
                             (mapv (fn [handler] (assoc-in handler [:template :name] "Renamed template"))
                                   (without-channels handlers)))))]
                ["removing handlers" slack-handler
                 (fn [existing _n] (assoc existing :handlers []))]]]
         (testing part-kind
           (counted handler change 1)
           (if (#{"changing the template of each handler" "changing the recipient of each handler"} part-kind)
             (is (<= (counted handler change 6) (+ (counted handler change 2) per-part-update-growth)))
             (is (= (counted handler change 1) (counted handler change 3))))))))))

(deftest create-notifications-writes-all-or-none-test
  (do-with-notification-rows!
   (fn [rows _card-id _channel-id]
     (let [[first-row second-row] (rows 2)
           bad-row (update-in second-row [:handlers 0] assoc :template_id Integer/MAX_VALUE)
           before  (t2/count :model/Notification)]
       (is (thrown? Exception (notification.tu/create-notifications! [first-row bad-row])))
       (is (= before (t2/count :model/Notification)))))))

(defn- update-call-count
  "The number of statements it takes to ask whether rasta may write each of `notifications`, which must be allowed."
  [notifications]
  (mt/with-test-user :rasta
    (t2/with-call-count [call-count]
      (is (every? mi/can-write? (t2/hydrate notifications :can_write)))
      (call-count))))

(deftest can-write-each-test
  (mt/with-non-admin-groups-no-root-collection-perms
    (notification.tu/with-notification-cleanup!
      (mt/with-model-cleanup [:model/Collection :model/Card]
        (let [mp            (mt/metadata-provider)
              coll-ids      (t2/insert-returning-pks! :model/Collection
                                                      (repeatedly 41 #(t2.with-temp/with-temp-defaults :model/Collection)))
              _             (doseq [coll-id (butlast coll-ids)]
                              (perms/grant-collection-read-permissions! (perms/all-users-group) coll-id))
              card-ids      (t2/insert-returning-pks! :model/Card
                                                      (for [coll-id coll-ids]
                                                        (merge (t2.with-temp/with-temp-defaults :model/Card)
                                                               {:collection_id coll-id
                                                                :dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))})))
              notifications (notification.tu/create-notifications!
                             (for [card-id card-ids]
                               {:payload_type :notification/card
                                :creator_id   (mt/user->id :rasta)
                                :active       true
                                :payload      {:card_id card-id :send_condition :has_result}}))
              notifications (vec (t2/hydrate (t2/select :model/Notification :id [:in (map :id notifications)]
                                                        {:order-by [[:id :asc]]})
                                             :payload))
              readable      (vec (butlast notifications))]
          (testing "in a batch, only the Notification of a Card rasta cannot read is refused"
            (mt/with-test-user :rasta
              (is (= [true true true false]
                     (map mi/can-write? (t2/hydrate (conj (subvec readable 0 3) (last notifications)) :can_write))))))
          (testing "the question takes as many statements for 40 Notifications of Cards in 40 Collections as for 10"
            (update-call-count (subvec readable 0 2))
            (is (= (update-call-count (subvec readable 0 10))
                   (update-call-count readable)))))))))

(deftest notifications-are-not-created-in-worktree-test
  (when config/ee-available?
    (worktree.tu/with-worktree [worktree-id]
      (mdb/with-worktree-scope worktree-id
        (doseq [notification [(assoc default-system-event-notification :subscriptions [default-user-invited-subscription])
                              {:payload_type :notification/testing :subscriptions [] :handlers []}]]
          (testing (:payload_type notification)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"Notifications can only be created in the default worktree"
                                  (notification.tu/create-notifications! [notification])))))))))

(deftest notification-dashboard-round-trip-test
  (testing "NotificationDashboard and NotificationDashboardCard store a dashboard subscription and cascade from it"
    (mt/with-temp [:model/Dashboard          {dashboard-id :id} {}
                   :model/Card               {card-id :id}      {}
                   :model/DashboardCard      {dashcard-id :id}  {:dashboard_id dashboard-id :card_id card-id}
                   :model/NotificationDashboard {nd-id :id}     {:dashboard_id dashboard-id
                                                                 :parameters   [{:id "p1" :type :category :value ["a"]}]
                                                                 :legacy_pulse_id 42}
                   :model/NotificationDashboardCard {ndc-id :id} {:notification_dashboard_id nd-id
                                                                  :card_id                   card-id
                                                                  :dashboard_card_id         dashcard-id
                                                                  :position                  0}]
      (testing "columns round trip, with the defaults of the table"
        (is (=? {:id              nd-id
                 :dashboard_id    dashboard-id
                 :parameters      [{:id "p1" :type :category :value ["a"]}]
                 :skip_if_empty   false
                 :disable_links   false
                 :legacy_pulse_id 42
                 :created_at      some?
                 :updated_at      some?}
                (t2/select-one :model/NotificationDashboard :id nd-id)))
        (is (=? {:id                        ndc-id
                 :notification_dashboard_id nd-id
                 :card_id                   card-id
                 :dashboard_card_id         dashcard-id
                 :position                  0
                 :include_csv               false
                 :include_xls               false
                 :format_rows               true
                 :pivot_results             false
                 :created_at                some?
                 :updated_at                some?}
                (t2/select-one :model/NotificationDashboardCard :id ndc-id))))
      (testing "worktree_id is written by the sandbox and never read"
        (is (not (contains? (t2/select-one :model/NotificationDashboard :id nd-id) :worktree_id)))
        (is (= mdb/default-worktree-id
               (:worktree_id (t2/query-one {:select [:worktree_id] :from [:notification_dashboard] :where [:= :id nd-id]})))))
      (testing "a parameter without a :type reads back without one, so it can't override the dashboard's type at send"
        (mt/with-temp [:model/NotificationDashboard {id :id} {:dashboard_id dashboard-id
                                                              :parameters   [{:id "p1" :value "a"}]}]
          (is (= [{:id "p1" :value "a"}] (:parameters (t2/select-one :model/NotificationDashboard :id id))))))
      (testing "parameters default to an empty vector"
        (mt/with-temp [:model/NotificationDashboard {id :id} {:dashboard_id dashboard-id}]
          (is (= [] (:parameters (t2/select-one :model/NotificationDashboard :id id))))))
      (testing "deleting the notification_dashboard deletes its cards"
        (mt/with-temp [:model/NotificationDashboard {id :id} {:dashboard_id dashboard-id}
                       :model/NotificationDashboardCard {cid :id} {:notification_dashboard_id id :card_id card-id :position 0}]
          (t2/delete! :model/NotificationDashboard :id id)
          (is (nil? (t2/select-one :model/NotificationDashboardCard :id cid)))))
      (testing "deleting the dashboard deletes its notification_dashboard and their cards"
        (t2/delete! :model/Dashboard :id dashboard-id)
        (is (nil? (t2/select-one :model/NotificationDashboard :id nd-id)))
        (is (nil? (t2/select-one :model/NotificationDashboardCard :id ndc-id)))))))

;; ------------------------------------------------------------------------------------------------;;
;;                                    Dashboard notifications                                      ;;
;; ------------------------------------------------------------------------------------------------;;

(defn- do-with-dashboard-cards!
  "Calls `f` with a Dashboard id and the ids of `n` Cards, each on its own DashboardCard, as [card-id dashcard-id]."
  [n f]
  (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
    (let [pairs (doall (for [_ (range n)]
                         (let [{card-id :id} (t2/insert-returning-instance! :model/Card (t2.with-temp/with-temp-defaults :model/Card))
                               {dc-id :id}   (t2/insert-returning-instance! :model/DashboardCard
                                                                            {:dashboard_id dashboard-id
                                                                             :card_id      card-id
                                                                             :row 0 :col 0 :size_x 4 :size_y 4})]
                           [card-id dc-id])))]
      (try
        (f dashboard-id pairs)
        (finally
          (t2/delete! :model/Dashboard :id dashboard-id)
          (t2/delete! :model/Card :id [:in (map first pairs)]))))))

(defn- dashboard-notification
  [dashboard-id payload]
  {:payload_type  :notification/dashboard
   :creator_id    (mt/user->id :crowberto)
   :payload       (merge {:dashboard_id dashboard-id} payload)
   :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 8 * * ? *"}]
   :handlers      []})

(defn- stored-dashcards [notification-dashboard-id]
  (t2/select :model/NotificationDashboardCard
             :notification_dashboard_id notification-dashboard-id
             {:order-by [[:position :asc]]}))

(deftest create-dashboard-notification-test
  (do-with-dashboard-cards!
   2
   (fn [dashboard-id [[card-1 dc-1] [card-2 dc-2]]]
     (notification.tu/with-notification-cleanup!
       (let [[notification] (notification.tu/create-notifications!
                             [(dashboard-notification
                               dashboard-id
                               {:parameters                        [{:id "p1" :type :category :value ["a"]}]
                                :skip_if_empty                     true
                                ;; the order given is the order stored, whatever the order of the ids
                                :dashboard_subscription_dashcards [{:card_id card-2 :dashboard_card_id dc-2 :include_csv true}
                                                                   {:card_id card-1 :dashboard_card_id dc-1}]})])
             nd-id (:payload_id notification)]
         (testing "the notification points at its notification_dashboard row"
           (is (=? {:payload_type :notification/dashboard :payload_id pos-int?} notification))
           (is (=? {:id               nd-id
                    :dashboard_id     dashboard-id
                    :skip_if_empty    true
                    :disable_links    false
                    :parameters       [{:id "p1" :type :category :value ["a"]}]
                    :legacy_pulse_id  nil}
                   (t2/select-one :model/NotificationDashboard :id nd-id))))
         (testing "the cards are stored in the order given, with positions 0..n-1 and the defaults"
           (is (=? [{:card_id card-2 :dashboard_card_id dc-2 :position 0 :include_csv true  :include_xls false
                     :format_rows true :pivot_results false}
                    {:card_id card-1 :dashboard_card_id dc-1 :position 1 :include_csv false :include_xls false
                     :format_rows true :pivot_results false}]
                   (stored-dashcards nd-id))))
         (testing "the notification hydrates to the payload the send path reads"
           (let [hydrated (models.notification/hydrate-notification notification)]
             (is (= #{:id :dashboard_id :parameters :skip_if_empty :disable_links :dashboard_subscription_dashcards}
                    (set (keys (:payload hydrated)))))
             (is (= [{:card_id card-2 :dashboard_card_id dc-2 :include_csv true  :include_xls false :format_rows true :pivot_results false}
                     {:card_id card-1 :dashboard_card_id dc-1 :include_csv false :include_xls false :format_rows true :pivot_results false}]
                    (:dashboard_subscription_dashcards (:payload hydrated))))
             (is (mr/validate ::models.notification/FullyHydratedNotification hydrated))
             (is (mr/validate ::notification.payload/Notification hydrated))))
         (testing "a card is required"
           (is (thrown? Exception
                        (notification.tu/create-notifications!
                         [(dashboard-notification dashboard-id {:dashboard_subscription_dashcards [{:dashboard_card_id dc-1}]})]))))
         (testing "a payload with no cards is stored with none"
           (let [[empty-notification] (notification.tu/create-notifications! [(dashboard-notification dashboard-id {})])]
             (is (= [] (stored-dashcards (:payload_id empty-notification))))
             (is (= [] (:dashboard_subscription_dashcards (:payload (models.notification/hydrate-notification empty-notification))))))))))))

(deftest dashboard-notification-card-defaults-test
  (do-with-dashboard-cards!
   1
   (fn [dashboard-id [[card-id _]]]
     (mt/with-temp [:model/NotificationDashboard {nd-id :id} {:dashboard_id dashboard-id}]
       (testing "absent options take format_rows true and the others false"
         (let [{id :id} (notification.tu/without-proof (t2/insert-returning-instance! :model/NotificationDashboardCard
                                                                                      {:notification_dashboard_id nd-id :card_id card-id :position 0}))]
           (is (=? {:include_csv false :include_xls false :format_rows true :pivot_results false}
                   (t2/select-one :model/NotificationDashboardCard :id id)))))
       (testing "nil options are false, as for a PulseCard"
         (let [{id :id} (notification.tu/without-proof (t2/insert-returning-instance! :model/NotificationDashboardCard
                                                                                      {:notification_dashboard_id nd-id :card_id card-id :position 1
                                                                                       :include_csv nil :include_xls nil :format_rows nil :pivot_results nil}))]
           (is (=? {:include_csv false :include_xls false :format_rows false :pivot_results false}
                   (t2/select-one :model/NotificationDashboardCard :id id)))))
       (testing "set options are kept"
         (let [{id :id} (notification.tu/without-proof (t2/insert-returning-instance! :model/NotificationDashboardCard
                                                                                      {:notification_dashboard_id nd-id :card_id card-id :position 2
                                                                                       :include_csv true :include_xls true :format_rows false :pivot_results true}))]
           (is (=? {:include_csv true :include_xls true :format_rows false :pivot_results true}
                   (t2/select-one :model/NotificationDashboardCard :id id)))))))))

(deftest dashboard-notification-hydration-order-test
  (do-with-dashboard-cards!
   3
   (fn [dashboard-id [[card-1 dc-1] [card-2 dc-2] [card-3 dc-3]]]
     (notification.tu/with-notification-cleanup!
       (let [[first-notification second-notification]
             (notification.tu/create-notifications!
              [(dashboard-notification dashboard-id {})
               (dashboard-notification dashboard-id {:dashboard_subscription_dashcards
                                                     [{:card_id card-2 :dashboard_card_id dc-2}
                                                      {:card_id card-3 :dashboard_card_id dc-3}]})])
             nd-id (:payload_id first-notification)]
         ;; inserted in the order of the ids, which is not the order of the positions
         (doseq [[card-id dc-id position] [[card-1 dc-1 2] [card-2 dc-2 0] [card-3 dc-3 1]]]
           (notification.tu/without-proof (t2/insert! :model/NotificationDashboardCard {:notification_dashboard_id nd-id
                                                                                        :card_id                   card-id
                                                                                        :dashboard_card_id         dc-id
                                                                                        :position                  position})))
         (let [hydrated (models.notification/hydrate-notification [first-notification second-notification])]
           (testing "each payload has only its own cards, in position order"
             (is (= [[card-2 card-3 card-1] [card-2 card-3]]
                    (mapv #(mapv :card_id (get-in % [:payload :dashboard_subscription_dashcards])) hydrated))))))))))

(deftest update-dashboard-notification-test
  (do-with-dashboard-cards!
   3
   (fn [dashboard-id [[card-1 dc-1] [card-2 dc-2] [card-3 dc-3]]]
     (notification.tu/with-notification-cleanup!
       (let [dashcard      (fn [card-id dc-id & [opts]] (merge {:card_id card-id :dashboard_card_id dc-id} opts))
             [created]     (notification.tu/create-notifications!
                            [(dashboard-notification dashboard-id {:dashboard_subscription_dashcards
                                                                   [(dashcard card-1 dc-1) (dashcard card-2 dc-2)]})])
             notification-id (:id created)
             nd-id         (:payload_id created)
             existing      #(models.notification/hydrate-notification (t2/select-one :model/Notification :id notification-id))
             update!       (fn [f] (let [stored (existing)] (notification.tu/update-notification! stored (f stored))))
             card-row-ids  #(mapv :id (stored-dashcards nd-id))
             original-ids  (card-row-ids)]
         (testing "a change of the notification_dashboard columns, with the same cards, leaves the cards alone"
           (update! #(update % :payload assoc :skip_if_empty true :disable_links true))
           (is (=? {:skip_if_empty true :disable_links true} (t2/select-one :model/NotificationDashboard :id nd-id)))
           (is (= original-ids (card-row-ids))))
         (testing "the same cards in the same order are not rewritten"
           (update! identity)
           (is (= original-ids (card-row-ids))))
         (testing "omitting the cards leaves them alone"
           (update! #(update % :payload dissoc :dashboard_subscription_dashcards))
           (is (= original-ids (card-row-ids))))
         (testing "the payload keeps its row, and the notification its payload_id"
           (is (= nd-id (t2/select-one-fn :payload_id :model/Notification :id notification-id)))
           (is (= 1 (t2/count :model/NotificationDashboard :id nd-id))))
         (testing "reordered cards are replaced, with positions from the new order"
           (update! #(update-in % [:payload :dashboard_subscription_dashcards] (comp vec reverse)))
           (is (=? [{:card_id card-2 :position 0} {:card_id card-1 :position 1}] (stored-dashcards nd-id)))
           (is (empty? (filter (set original-ids) (card-row-ids)))))
         (testing "a changed option replaces the cards"
           (let [before (card-row-ids)]
             (update! #(assoc-in % [:payload :dashboard_subscription_dashcards 0 :include_xls] true))
             (is (=? [{:card_id card-2 :include_xls true :position 0} {:card_id card-1 :include_xls false :position 1}]
                     (stored-dashcards nd-id)))
             (is (empty? (filter (set before) (card-row-ids))))))
         (testing "added and removed cards"
           (update! #(update-in % [:payload :dashboard_subscription_dashcards] conj (dashcard card-3 dc-3)))
           (is (= [card-2 card-1 card-3] (mapv :card_id (stored-dashcards nd-id))))
           (update! #(assoc-in % [:payload :dashboard_subscription_dashcards] []))
           (is (= [] (stored-dashcards nd-id))))
         (testing "a card is required"
           (is (thrown? Exception
                        (update! #(assoc-in % [:payload :dashboard_subscription_dashcards] [{:dashboard_card_id dc-1}])))))
         (testing "the hydrated notification still validates"
           (is (mr/validate ::models.notification/FullyHydratedNotification (existing)))))))))

(deftest update-dashboard-notification-change-log-test
  ;; An OSS build writes no change log, even with the feature on, as in `metabase.change-log.events-test`.
  (when config/ee-available?
    (do-with-dashboard-cards!
     2
     (fn [dashboard-id [[card-1 dc-1] [card-2 dc-2]]]
       (mt/with-premium-features #{:change-log}
         (notification.tu/with-notification-cleanup!
           (let [[created] (notification.tu/create-notifications!
                            [(dashboard-notification dashboard-id {:dashboard_subscription_dashcards
                                                                   [{:card_id card-1 :dashboard_card_id dc-1}
                                                                    {:card_id card-2 :dashboard_card_id dc-2}]})])
                 nd-id     (:payload_id created)
                 entries   (fn [table-name ids action]
                             (t2/count :model/ChangeLog :table_name table-name :action action :row_id [:in ids]))
                 old-ids   (mapv :id (stored-dashcards nd-id))]
             (testing "creating logs the rows"
               (is (= 1 (entries "notification_dashboard" [nd-id] "insert")))
               (is (= 2 (entries "notification_dashboard_card" old-ids "insert"))))
             (let [existing (models.notification/hydrate-notification created)]
               (notification.tu/update-notification!
                existing
                (update-in existing [:payload :dashboard_subscription_dashcards] (comp vec reverse))))
             (testing "replacing the cards logs the deleted and the inserted rows"
               (is (= 2 (entries "notification_dashboard_card" old-ids "delete")))
               (is (= 2 (entries "notification_dashboard_card" (mapv :id (stored-dashcards nd-id)) "insert"))))
             (let [card-ids (mapv :id (stored-dashcards nd-id))]
               (models.notification/delete-notifications! [(:id created)])
               (testing "deleting logs the payload row and the cards the database deletes with it"
                 (is (= 1 (entries "notification_dashboard" [nd-id] "delete")))
                 (is (= 2 (entries "notification_dashboard_card" card-ids "delete"))))))))))))

(deftest delete-dashboard-notification-test
  (notification.tu/with-dashboard-notification
    [notification {}]
    (let [nd-id (-> notification :payload :id)]
      (is (t2/exists? :model/NotificationDashboard :id nd-id))
      (is (pos? (t2/count :model/NotificationDashboardCard :notification_dashboard_id nd-id)))
      (models.notification/delete-notifications! [(:id notification)])
      (testing "the notification, its payload row and its cards are gone"
        (is (not (t2/exists? :model/Notification :id (:id notification))))
        (is (not (t2/exists? :model/NotificationDashboard :id nd-id)))
        (is (zero? (t2/count :model/NotificationDashboardCard :notification_dashboard_id nd-id)))))))

(deftest delete-card-notification-keeps-dashboard-payload-with-same-id-test
  (testing "payload ids of different types can be equal: deleting a card notification leaves that dashboard payload"
    (notification.tu/with-card-notification
      [card-notification {}]
      (do-with-dashboard-cards!
       0
       (fn [dashboard-id _]
         (let [payload-id (-> card-notification :payload :id)]
           (when-not (t2/exists? :model/NotificationDashboard :id payload-id)
             (notification.tu/without-proof (t2/insert! :model/NotificationDashboard {:id payload-id :dashboard_id dashboard-id}))
             (models.notification/delete-notifications! [(:id card-notification)])
             (is (not (t2/exists? :model/NotificationCard :id payload-id)))
             (is (t2/exists? :model/NotificationDashboard :id payload-id)))))))))

(deftest dashboard-notification-with-archived-card-test
  (testing "a dashboard notification with an archived card still hydrates, and sends"
    (notification.tu/with-dashboard-notification
      [notification {:card          {:archived true}
                     :handlers      [{:channel_type :channel/email
                                      :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}]
      (let [hydrated (models.notification/hydrate-notification (t2/select-one :model/Notification :id (:id notification)))]
        (is (= 1 (count (get-in hydrated [:payload :dashboard_subscription_dashcards]))))
        (let [messages (notification.tu/with-captured-channel-send!
                         (notification/send-notification! hydrated :notification/sync? true))]
          (is (= 1 (count (:channel/email messages)))))))))

(deftest dashboard-notification-statement-counts-do-not-grow-with-rows-test
  (do-with-dashboard-cards!
   6
   (fn [dashboard-id pairs]
     (notification.tu/with-notification-cleanup!
       (let [dashcards (fn [n] (mapv (fn [[card-id dc-id]] {:card_id card-id :dashboard_card_id dc-id}) (take n pairs)))
             rows      (fn [n] (vec (repeatedly n #(dashboard-notification dashboard-id {:dashboard_subscription_dashcards (dashcards 2)}))))]
         (testing "creating dashboard notifications"
           (let [counted (fn [n] (events.tu/statement-count! #(notification.tu/create-notifications! (rows n))))]
             (counted 2)
             (is (= (counted 2) (counted 6)))))
         (testing "creating a dashboard notification with more cards"
           (let [counted (fn [n] (events.tu/statement-count!
                                  #(notification.tu/create-notifications!
                                    [(dashboard-notification dashboard-id {:dashboard_subscription_dashcards (dashcards n)})])))]
             (counted 2)
             (is (= (counted 2) (counted 6)))))
         (testing "replacing the cards of a dashboard notification"
           (let [counted (fn [n]
                           (let [[created] (notification.tu/create-notifications!
                                            [(dashboard-notification dashboard-id {:dashboard_subscription_dashcards (dashcards n)})])
                                 existing  (models.notification/hydrate-notification created)]
                             (events.tu/statement-count!
                              #(notification.tu/update-notification!
                                existing
                                (update-in existing [:payload :dashboard_subscription_dashcards] (comp vec reverse))))))]
             (counted 2)
             (is (= (counted 2) (counted 6)))))
         (testing "deleting dashboard notifications"
           (let [counted (fn [n]
                           (let [ids (mapv :id (notification.tu/create-notifications! (rows n)))]
                             (events.tu/statement-count! #(models.notification/delete-notifications! ids))))]
             (counted 2)
             (is (= (counted 2) (counted 6))))))))))

(deftest notification-handler-details-test
  (mt/with-model-cleanup [:model/Notification]
    (let [create!  (fn [handler]
                     (first (notification.tu/create-notifications!
                             [{:payload_type :notification/testing
                               :active       true
                               :subscriptions []
                               :handlers     [(merge {:channel_type :channel/email :recipients []} handler)]}])))
          stored   (fn [noti] (t2/select-one :model/NotificationHandler :notification_id (:id noti)))]
      (testing "a handler created without details has none"
        (is (nil? (:details (stored (create! {}))))))
      (testing "a handler created with details stores them, and a notification hydrates them"
        (let [details {:subject "Weekly KPIs" :attachment_only true :include_pdf true}
              noti    (create! {:details details})]
          (is (= details (:details (stored noti))))
          (is (= [details] (map :details (:handlers (models.notification/hydrate-notification noti)))))))
      (testing "each key can be set on its own"
        (doseq [details [{:subject "S"} {:attachment_only true} {:include_pdf true}]]
          (is (= details (:details (stored (create! {:details details})))))))
      (testing "update-notification! replaces details as a whole"
        (let [noti     (create! {:details {:subject "Weekly KPIs" :attachment_only true}})
              update!  (fn [details]
                         (let [existing (models.notification/hydrate-notification noti)]
                           (notification.tu/update-notification!
                            existing
                            (update existing :handlers (fn [[handler]] [(-> handler (dissoc :channel) (assoc :details details))])))
                           (:details (stored noti))))]
          (is (= {:include_pdf true} (update! {:include_pdf true})))
          (is (= {:subject "Daily KPIs"} (update! {:subject "Daily KPIs"})))
          (is (nil? (update! nil)))))
      (testing "a subject must be one non-blank line of at most 255 characters"
        (doseq [subject ["" "   " "a\nb" "a\rb" (apply str (repeat 256 "x"))]]
          (is (thrown? Exception (create! {:details {:subject subject}}))
              (pr-str subject)))
        (is (= {:subject (apply str (repeat 255 "x"))}
               (:details (stored (create! {:details {:subject (apply str (repeat 255 "x"))}}))))))
      (testing "an unknown key or a non-boolean flag in details is rejected"
        (is (thrown? Exception (create! {:details {:foo "bar"}})))
        (is (thrown? Exception (create! {:details {:include_pdf "yes"}}))))
      (testing "details are stored on a handler of any channel, and are not rejected"
        (mt/with-temp [:model/Channel {chn-id :id} {:type :channel/slack :details {:channel "#general"}}]
          (is (= {:subject "S" :include_pdf true}
                 (:details (stored (create! {:channel_type :channel/slack :channel_id chn-id
                                             :details {:subject "S" :include_pdf true}}))))))))))

;;; ------------------------------------- permissions of dashboard notifications -------------------------------------

(defmacro ^:private with-dashboard-notification-in-private-collection
  "Binds `binding` to a dashboard notification of rasta, on a Dashboard and a Card in crowberto's personal Collection,
  which rasta cannot read."
  [[binding] & body]
  `(let [coll-id# (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :crowberto))]
     (notification.tu/with-dashboard-notification
       [~binding {:dashboard    {:collection_id coll-id#}
                  :card         {:collection_id coll-id#}
                  :notification {:creator_id (mt/user->id :rasta)}}]
       ~@body)))

(defn- can-read-payload? [notification]
  ((notification.permissions/payload-readable-fn [notification]) notification))

(defn- hydrated [notification]
  (models.notification/hydrate-notification (t2/select-one :model/Notification :id (:id notification))))

(deftest dashboard-notification-payload-readable-test
  (with-dashboard-notification-in-private-collection [notification]
    (let [notification (hydrated notification)]
      (testing "a user who cannot read the dashboard cannot read the payload"
        (mt/with-test-user :rasta
          (is (false? (can-read-payload? notification)))))
      (testing "a superuser can"
        (mt/with-test-user :crowberto
          (is (true? (can-read-payload? notification)))))
      (testing "a user who can read the dashboard can"
        (mt/with-test-user :rasta
          (mt/with-temp [:model/Dashboard {dashboard-id :id} {}]
            (is (true? (can-read-payload?
                        (assoc-in notification [:payload :dashboard_id] dashboard-id))))))))))

(deftest dashboard-notification-without-payload-row-test
  (notification.tu/with-dashboard-notification [notification {}]
    (let [notification (-> (hydrated notification) (assoc :payload nil))]
      (testing "a missing notification_dashboard row is unreadable for a non-superuser and does not throw"
        (mt/with-test-user :rasta
          (is (false? (can-read-payload? notification)))))
      (testing "a superuser reads it"
        (mt/with-test-user :crowberto
          (is (true? (can-read-payload? notification))))))))

(deftest dashboard-notification-can-create-test
  (notification.tu/with-dashboard-notification [notification {}]
    (let [new-notification (-> (hydrated notification) (select-keys [:payload_type :payload :subscriptions]))]
      (testing "a user who can read the dashboard and its cards can create"
        (mt/with-test-user :rasta
          (is (true? (may-create? new-notification)))))
      (testing "a user who cannot read a Card of the dashcards cannot, though they read the dashboard"
        (mt/with-temp [:model/Card {private-card-id :id} {:collection_id (t2/select-one-pk :model/Collection
                                                                                           :personal_owner_id (mt/user->id :crowberto))}]
          (mt/with-test-user :rasta
            (is (false? (may-create?
                         (update-in new-notification [:payload :dashboard_subscription_dashcards]
                                    conj {:card_id private-card-id}))))))))))

(deftest dashboard-notification-can-create-subscription-permission-test
  (when config/ee-available?
    (notification.tu/with-dashboard-notification [notification {}]
      (let [new-notification (-> (hydrated notification) (select-keys [:payload_type :payload :subscriptions]))]
        (mt/with-premium-features #{:advanced-permissions}
          (mt/with-test-user :rasta
            (testing "with :subscription a user who can read the dashboard can create"
              (is (true? (may-create? new-notification)))))
          (try
            (perms/revoke-application-permissions! (perms/all-users-group) :subscription)
            (mt/with-test-user :rasta
              (testing "advanced permissions without :subscription refuse them"
                (is (false? (may-create? new-notification)))))
            (finally
              (perms/grant-application-permissions! (perms/all-users-group) :subscription))))))))

(deftest dashboard-notification-can-update-test
  (notification.tu/with-dashboard-notification [notification {:notification {:creator_id (mt/user->id :rasta)}}]
    (mt/with-test-user :rasta
      (let [existing (hydrated notification)]
        (testing "the creator updates a notification with no new dashcards"
          (is (true? (may-update? existing {:payload (:payload existing) :active false}))))
        (testing "a new dashcard on a Card they cannot read is refused, a kept one is not checked"
          (mt/with-temp [:model/Card {private-card-id :id} {:collection_id (t2/select-one-pk :model/Collection
                                                                                             :personal_owner_id (mt/user->id :crowberto))}]
            (is (false? (may-update? existing
                                     {:payload (update (:payload existing) :dashboard_subscription_dashcards
                                                       conj {:card_id private-card-id})})))))
        (testing "a dashboard the creator cannot read is refused"
          (mt/with-temp [:model/Collection {coll-id :id} {}
                         :model/Dashboard  {dash-id :id}  {:collection_id coll-id}]
            (mt/with-non-admin-groups-no-collection-perms coll-id
              (is (false? (may-update? existing {:payload (assoc (:payload existing) :dashboard_id dash-id)}))))))))))

(deftest dashboard-notification-payload-readable-statement-count-test
  (let [make!   (fn [n] (mapv (fn [_] (t2/insert-returning-instance! :model/Dashboard (t2.with-temp/with-temp-defaults :model/Dashboard))) (range n)))
        counted (fn [dashboards]
                  (let [notifications (mapv (fn [{:keys [id]}] {:payload_type :notification/dashboard
                                                                :payload      {:dashboard_id id}})
                                            dashboards)]
                    (events.tu/statement-count!
                     (fn []
                       (mt/with-test-user :rasta
                         (let [readable? (notification.permissions/payload-readable-fn notifications)]
                           (doseq [n notifications] (readable? n))))))))
        two     (make! 2)
        six     (make! 6)]
    (try
      (counted two)
      (is (= (counted two) (counted six)))
      (finally
        (t2/delete! :model/Dashboard :id [:in (map :id (concat two six))])))))
