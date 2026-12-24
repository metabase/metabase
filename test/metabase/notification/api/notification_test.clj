(ns metabase.notification.api.notification-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.api.notification-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.channel.core :as channel]
   [metabase.channel.email.messages :as messages]
   [metabase.collections.models.collection :as collection]
   [metabase.collections.test-utils :refer [personal-collection-id]]
   [metabase.config.core :as config]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.models.interface :as mi]
   [metabase.notification.api :as notification.api]
   [metabase.notification.core :as notification]
   [metabase.notification.dashboard-test-util :as dashboard.tu]
   [metabase.notification.models :as models.notification]
   [metabase.notification.payload.execute :as notification.execute]
   [metabase.notification.send :as notification.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(deftest get-notification-card-test
  (mt/with-temp [:model/Channel {chn-id :id} notification.tu/default-can-connect-channel
                 :model/ChannelTemplate {tmpl-id :id} notification.tu/channel-template-email-with-handlebars-body]
    (notification.tu/with-card-notification
      [notification {:card              {:dataset_query (mt/mbql-query users)}
                     :notification_card {:creator_id (mt/user->id :crowberto)}
                     :subscriptions     [{:type          :notification-subscription/cron
                                          :cron_schedule "0 0 0 * * ?"
                                          :ui_display_type :cron/builder}
                                         {:type          :notification-subscription/cron
                                          :cron_schedule "1 1 1 * * ?"
                                          :ui_display_type :cron/raw}]
                     :handlers          [{:channel_type notification.tu/test-channel-type
                                          :channel_id   chn-id
                                          :active       false}
                                         {:channel_type :channel/email
                                          :recipients   [{:type    :notification-recipient/user
                                                          :user_id (mt/user->id :crowberto)}]
                                          :template_id  tmpl-id}]}]
      (let [notification-id (:id notification)]
        (testing "hydrate creator, payload, subscriptions, handlers"
          (is (=? {:id            notification-id
                   :creator_id    (mt/user->id :crowberto)
                   :creator       {:email "crowberto@metabase.com"}
                   :payload_type  "notification/card"
                   :payload       {:card_id (-> notification :payload :card_id)
                                   :card    {:id (-> notification :payload :card_id)}}
                   :subscriptions [{:notification_id notification-id
                                    :type            "notification-subscription/cron"
                                    :cron_schedule   "0 0 0 * * ?"
                                    :ui_display_type "cron/builder"}
                                   {:notification_id notification-id
                                    :type            "notification-subscription/cron"
                                    :cron_schedule   "1 1 1 * * ?"
                                    :ui_display_type "cron/raw"}]
                   :handlers      [{:template_id     nil
                                    :channel_type    "channel/metabase-test"
                                    :channel         {:id chn-id}
                                    :channel_id      chn-id
                                    :notification_id notification-id
                                    :active          false}
                                   {:template_id  tmpl-id
                                    :channel_type "channel/email"
                                    :channel      nil
                                    :template     {:id tmpl-id}
                                    :recipients   [{:type    "notification-recipient/user"
                                                    :details nil
                                                    :user_id (mt/user->id :crowberto)
                                                    :user    {:email "crowberto@metabase.com"}}]
                                    :channel_id nil
                                    :notification_id notification-id
                                    :active true}]}
                  (mt/user-http-request :crowberto :get 200 (format "notification/%d" notification-id)))))))))

(deftest get-notification-error-test
  (testing "require auth"
    (is (= "Unauthenticated" (mt/client :get 401 "notification/1"))))
  (testing "404 on unknown notification"
    (is (= "Not found."
           (mt/user-http-request :crowberto :get (format "notification/%d" Integer/MAX_VALUE))))))

(deftest create-simple-card-notification-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id} notification.tu/goal-card]
      (testing "card notification with 1 subscription and 2 handlers"
        (let [notification {:payload_type  "notification/card"
                            :active        true
                            :creator_id    (mt/user->id :crowberto)
                            :payload       {:card_id        card-id
                                            :send_condition "goal_above"
                                            :send_once      true}
                            :subscriptions [{:type          "notification-subscription/cron"
                                             :cron_schedule "0 0 0 * * ?"
                                             :ui_display_type "cron/raw"}]
                            :handlers      [{:channel_type "channel/email"
                                             :recipients   [{:type    "notification-recipient/user"
                                                             :user_id (mt/user->id :crowberto)}]}]}]
          (is (=? (assoc notification :id (mt/malli=? int?))
                  (mt/user-http-request :crowberto :post 200 "notification" notification)))))
      (testing "card notification with no subscriptions and handler is ok"
        (let [notification {:payload_type  "notification/card"
                            :active        true
                            :creator_id    (mt/user->id :crowberto)
                            :payload       {:card_id card-id
                                            :send_condition "has_result"}
                            :subscriptions [{:type          "notification-subscription/cron"
                                             :cron_schedule "0 0 0 * * ?"
                                             :ui_display_type "cron/raw"}]
                            :handlers      [{:channel_type "channel/email"
                                             :recipients   [{:type    "notification-recipient/user"
                                                             :user_id (mt/user->id :crowberto)}]}]}]
          (is (=? (assoc notification :id (mt/malli=? int?))
                  (mt/user-http-request :crowberto :post 200 "notification" notification))))))))

(defn do-with-send-messages-sync!
  [f]
  (mt/with-dynamic-fn-redefs [messages/send-email! (fn [& args]
                                                     (apply @#'messages/send-email-sync! args))]
    (f)))

(defmacro with-send-messages-sync!
  [& body]
  `(do-with-send-messages-sync! (fn [] ~@body)))

(deftest create-notification-send-you-were-added-email-test
  (mt/with-model-cleanup [:model/Notification]
    (notification.tu/with-channel-fixtures [:channel/email]
      (mt/with-temp [:model/Card {card-id :id} (assoc notification.tu/goal-card :name "My Card")]
        (doseq [[send_condition expected_text] [["has_result" "whenever this question has any results"]
                                                ["goal_above" "when this question meets its goal"]
                                                ["goal_below" "when this question goes below its goal"]]]
          (let [notification {:payload_type  "notification/card"
                              :active        true
                              :payload       {:card_id card-id
                                              :send_condition send_condition}
                              :creator_id    (mt/user->id :crowberto)
                              :handlers      [{:channel_type :channel/email
                                               :recipients   [{:type    :notification-recipient/user
                                                               :user_id (mt/user->id :rasta)}
                                                              {:type    :notification-recipient/user
                                                               :user_id (mt/user->id :crowberto)}
                                                              {:type    :notification-recipient/raw-value
                                                               :details {:value "ngoc@metabase.com"}}]}]}
                [added-email confirmation-email] (sort-by :subject
                                                          (notification.tu/with-mock-inbox-email!
                                                            (with-send-messages-sync!
                                                              (mt/user-http-request :crowberto :post 200 "notification" notification))))
                a-card-url (format "<a href=\".*/question/%d\">My Card</a>." card-id)]
            (testing (format "send email with %s condition" send_condition)
              (testing "recipients will get you were added to a card email"
                (is (=? {:bcc     #{"rasta@metabase.com" "ngoc@metabase.com"}
                         :subject "Crowberto Corv added you to an alert"
                         :body    [{a-card-url true
                                    expected_text true}]}
                        (mt/summarize-multipart-single-email added-email
                                                             (re-pattern a-card-url)
                                                             (re-pattern expected_text)))))
              (testing "creator will get confirmation email"
                (is (=? {:to      #{"crowberto@metabase.com"}
                         :subject "You set up an alert"
                         :body    [{a-card-url true
                                    expected_text true}]}
                        (mt/summarize-multipart-single-email confirmation-email
                                                             (re-pattern a-card-url)
                                                             (re-pattern expected_text))))))))))))

(deftest create-notification-audit-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [notification {:payload_type  "notification/card"
                            :active        true
                            :payload       {:card_id card-id}
                            :subscriptions [{:type          "notification-subscription/cron"
                                             :cron_schedule "0 0 0 * * ?"}]
                            :handlers      [{:channel_type "channel/email"
                                             :recipients   [{:type    "notification-recipient/user"
                                                             :user_id  (mt/user->id :rasta)}]}]}]
          (testing "creating a notification publishes an event/notification-create event"
            (let [created-notification (mt/user-http-request :crowberto :post 200 "notification" notification)]
              (is (=? {:topic :notification-create
                       :user_id (mt/user->id :crowberto)
                       :model "Notification"
                       :model_id (:id created-notification)
                       :details {:id            (:id created-notification)
                                 :active        true
                                 :creator_id    (mt/user->id :crowberto)
                                 :payload_id    (mt/malli=? int?)
                                 :payload_type  "notification/card"
                                 :subscriptions [{:notification_id (:id created-notification)
                                                  :type "notification-subscription/cron"
                                                  :event_name nil
                                                  :cron_schedule "0 0 0 * * ?"}]
                                 :handlers [{:id            (mt/malli=? int?)
                                             :channel_type  "channel/email"
                                             :channel_id    nil
                                             :template_id   nil
                                             :active        true
                                             :recipients [{:id (mt/malli=? int?)
                                                           :type "notification-recipient/user"
                                                           :user_id (mt/user->id :rasta)
                                                           :permissions_group_id nil
                                                           :details nil}]}]}}
                      (mt/latest-audit-log-entry))))))))))

(deftest slack-recipient-persists-channel-id-and-name-test
  (testing "A Slack recipient's details persist both the display name and the immutable channel_id"
    (notification.tu/with-channel-fixtures [:channel/slack]
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {}]
          (let [notification {:payload_type "notification/card"
                              :active       true
                              :creator_id   (mt/user->id :crowberto)
                              :payload      {:card_id card-id}
                              :handlers     [{:channel_type :channel/slack
                                              :recipients   [{:type    :notification-recipient/raw-value
                                                              :details {:value "#work" :channel_id "C001"}}]}]}
                created       (mt/user-http-request :crowberto :post 200 "notification" notification)
                slack-details (-> created :handlers first :recipients first :details)]
            (is (=? {:value "#work" :channel_id "C001"}
                    slack-details))))))))

(deftest create-notification-invalid-cron-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id}]
      (testing "an invalid cron schedule is a 400"
        (mt/user-http-request :crowberto :post 400 "notification"
                              {:payload       {:card_id card-id}
                               :payload_type  "notification/card"
                               :subscriptions [{:type          "notification-subscription/cron"
                                                :cron_schedule "not a cron"}]})))))

(deftest create-notification-error-test
  (testing "require auth"
    (is (= "Unauthenticated" (mt/client :post 401 "notification"))))
  (testing "card notification requires a card_id"
    (is (=? {:specific-errors {:payload {:card_id ["missing required key, received: nil"]}}}
            (mt/user-http-request :crowberto :post 400 "notification" {:payload      {}
                                                                       :payload_type "notification/card"}))))
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id}]
      (testing "creator id is not required"
        (is (some? (mt/user-http-request :crowberto :post 200 "notification" {:payload      {:card_id card-id}
                                                                              :payload_type "notification/card"}))))
      (testing "automatically override creator_id to current user"
        (is (= (mt/user->id :crowberto)
               (-> (mt/user-http-request :crowberto :post 200 "notification" {:creator_id   (mt/user->id :rasta)
                                                                              :payload      {:card_id card-id}
                                                                              :payload_type "notification/card"})
                   :creator_id))))
      (testing "a handler whose template has another channel type is a 400"
        (is (= "Channel type and template type mismatch"
               (mt/user-http-request :crowberto :post 400 "notification"
                                     {:payload      {:card_id card-id}
                                      :payload_type "notification/card"
                                      :handlers     [{:channel_type "channel/email"
                                                      :recipients   [{:type    "notification-recipient/user"
                                                                      :user_id (mt/user->id :crowberto)}]
                                                      :template     {:name "Slack" :channel_type "channel/slack"}}]})))))))

(deftest notification-with-custom-template-test
  (mt/with-model-cleanup [:model/Notification]
    (testing "can create a notification with a template"
      (let [template     (-> notification.tu/channel-template-email-with-handlebars-body
                             (update :channel_type u/qualified-name)
                             (update-in [:details :type] u/qualified-name))
            notification (mt/user-http-request :crowberto :post 200 "notification"
                                               {:payload_type  :notification/testing
                                                :creator_id    (mt/user->id :crowberto)
                                                :handlers      [(assoc @notification.tu/default-email-handler
                                                                       :template notification.tu/channel-template-email-with-handlebars-body)]})
            created-template (-> notification :handlers first :template)]
        (is (=? template created-template))
        (testing "and can update the template"
          (let [updated-notification (mt/user-http-request :crowberto :put 200 (format "notification/%d" (:id notification))
                                                           (update notification :handlers (fn [[handler]]
                                                                                            [(assoc-in handler [:template :name] "New Name")])))
                updated-template    (-> updated-notification :handlers first :template)]
            (is (=? (-> created-template
                        (assoc :name "New Name")
                        (dissoc :updated_at :created_at))
                    (dissoc updated-template :updated_at :created_at)))))
        (testing "can delete the template"
          (mt/user-http-request :crowberto :put 200 (format "notification/%d" (:id notification))
                                (update notification :handlers (fn [[handler]]
                                                                 [(dissoc handler :template)])))
          (is (false? (t2/exists? :model/ChannelTemplate :id (:id created-template)))))
        (testing "and re-create it again"
          (let [notification       (mt/user-http-request :crowberto :put 200 (format "notification/%d" (:id notification))
                                                         (update notification :handlers (fn [[handler]]
                                                                                          [(assoc handler
                                                                                                  :template template
                                                                                                  :template_id nil)])))
                recreated-template (-> notification :handlers first :template)]
            (is (=? template recreated-template))))))))

(deftest api-rejects-handlebars-resource-templates-test
  (let [;; the request schema only admits the handlebars-text template type, so the API rejects a
        ;; handlebars-resource one before the endpoint gets a chance to look at it
        rejected          {:errors {:handlers {:template {:details {:type "enum of :email/handlebars-text, email/handlebars-text"}}}}}
        resource-template {:name         "test"
                           :channel_type "channel/email"
                           :details      {:type    "email/handlebars-resource"
                                          :subject "test"
                                          :path    "password_reset"}}]
    (testing "POST /api/notification rejects handlebars-resource templates"
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {}]
          (is (=? rejected
                  (mt/user-http-request :crowberto :post 400 "notification"
                                        {:payload_type "notification/card"
                                         :payload      {:card_id card-id}
                                         :handlers     [{:channel_type "channel/email"
                                                         :template     resource-template
                                                         :recipients   [{:type    "notification-recipient/user"
                                                                         :user_id (mt/user->id :crowberto)}]}]}))))))
    (testing "POST /api/notification/send rejects handlebars-resource templates"
      (mt/with-temp [:model/Card {card-id :id} {}]
        (is (=? rejected
                (mt/user-http-request :crowberto :post 400 "notification/send"
                                      {:payload_type "notification/card"
                                       :payload      {:card_id        card-id
                                                      :send_condition "has_result"}
                                       :handlers     [{:channel_type "channel/email"
                                                       :template     resource-template
                                                       :recipients   [{:type    "notification-recipient/user"
                                                                       :user_id (mt/user->id :crowberto)}]}]})))))
    (testing "PUT /api/notification/:id rejects handlebars-resource templates"
      (notification.tu/with-card-notification
        [notification {:handlers [{:channel_type "channel/email"
                                   :recipients   [{:type    :notification-recipient/user
                                                   :user_id (mt/user->id :crowberto)}]}]}]
        (is (=? rejected
                (mt/user-http-request :crowberto :put 400 (format "notification/%d" (:id notification))
                                      (update notification :handlers
                                              (fn [[handler]]
                                                [(assoc handler :template resource-template)])))))))))

(deftest api-validates-template-shape-test
  (let [bad-template "not-a-template"]
    (testing "POST /api/notification rejects a non-map template"
      (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
        (mt/with-temp [:model/Card {card-id :id} {}]
          (mt/user-http-request :rasta :post 400 "notification"
                                {:payload_type "notification/card"
                                 :payload      {:card_id card-id}
                                 :handlers     [{:channel_type "channel/email"
                                                 :template     bad-template
                                                 :recipients   [{:type    "notification-recipient/user"
                                                                 :user_id (mt/user->id :rasta)}]}]}))))
    (testing "POST /api/notification/send rejects a non-map template"
      (mt/with-temp [:model/Card {card-id :id} {}]
        (mt/user-http-request :rasta :post 400 "notification/send"
                              {:payload_type "notification/card"
                               :payload      {:card_id        card-id
                                              :send_condition "has_result"}
                               :handlers     [{:channel_type "channel/email"
                                               :template     bad-template
                                               :recipients   [{:type    "notification-recipient/user"
                                                               :user_id (mt/user->id :rasta)}]}]})))
    (testing "PUT /api/notification/:id rejects a non-map template"
      (notification.tu/with-card-notification
        [notification {:handlers [{:channel_type "channel/email"
                                   :recipients   [{:type    :notification-recipient/user
                                                   :user_id (mt/user->id :crowberto)}]}]}]
        (mt/user-http-request :crowberto :put 400 (format "notification/%d" (:id notification))
                              (update notification :handlers
                                      (fn [[handler]]
                                        [(assoc handler :template bad-template)])))))))

(defn- update-cron-subscription
  [{:keys [subscriptions] :as notification} new-schedule ui-display-type]
  (assert (= 1 (count subscriptions)))
  (assoc notification :subscriptions [(assoc (first subscriptions)
                                             :cron_schedule new-schedule
                                             :ui_display_type ui-display-type)]))

(deftest update-notification-test
  (mt/with-temp [:model/ChannelTemplate {tmpl-id :id} notification.tu/channel-template-email-with-handlebars-body]
    (notification.tu/with-card-notification
      [notification {:card              (assoc notification.tu/goal-card :dataset_query (mt/mbql-query users))
                     :notification_card {:creator_id (mt/user->id :crowberto)}
                     :subscriptions     [{:type          :notification-subscription/cron
                                          :cron_schedule "0 0 0 * * ?"
                                          :ui_display_type :cron/raw}]
                     :handlers          [{:channel_type :channel/email
                                          :recipients   [{:type    :notification-recipient/user
                                                          :user_id (mt/user->id :crowberto)}
                                                         {:type    :notification-recipient/raw-value
                                                          :details {:value "ngoc@metabase.com"}}]
                                          :template_id  tmpl-id}]}]
      (let [notification        (atom notification)
            notification-id     (:id @notification)
            update-notification (fn [new-notification]
                                  (reset! notification
                                          (mt/user-http-request :crowberto :put 200
                                                                (format "notification/%d" notification-id)
                                                                new-notification)))]
        (testing "can update subscription schedule"
          (is (=? [{:type          "notification-subscription/cron"
                    :cron_schedule "1 1 1 * * ?"
                    :ui_display_type "cron/builder"}]
                  (:subscriptions (update-notification (update-cron-subscription @notification "1 1 1 * * ?" "cron/builder"))))))
        (testing "can update payload info"
          (is (= "has_result" (get-in @notification [:payload :send_condition])))
          (is (=? {:send_condition "goal_above"}
                  (:payload (update-notification (assoc-in @notification [:payload :send_condition] "goal_above"))))))
        (testing "can add add a new recipient and modify the existing one"
          (let [existing-email-handler  (->> @notification :handlers (m/find-first #(= "channel/email" (:channel_type %))))
                existing-user-recipient (m/find-first #(= "notification-recipient/user" (:type %))
                                                      (:recipients existing-email-handler))
                new-recipients          [(assoc existing-user-recipient :user_id (mt/user->id :rasta))
                                         {:type                    :notification-recipient/group
                                          :notification_handler_id (:id existing-email-handler)
                                          :permissions_group_id    (:id (perms/admin-group))}]
                new-handlers            [(assoc existing-email-handler :recipients new-recipients)]]
            (is (=? [{:type                "notification-recipient/group"
                      :permissions_group_id (:id (perms/admin-group))}
                     {:type    "notification-recipient/user"
                      :user_id (mt/user->id :rasta)}]
                    (->> (update-notification (assoc @notification :handlers new-handlers))
                         :handlers (m/find-first #(= "channel/email" (:channel_type %))) :recipients (#(sort-by :type %)))))
            (testing "can't remove all recipients"
              (is (= "An email or Slack handler needs at least one recipient."
                     (mt/user-http-request :crowberto :put 400 (format "notification/%d" notification-id)
                                           (assoc @notification :handlers [(assoc existing-email-handler :recipients [])])))))))
        (testing "can add new handler"
          (let [new-handler {:notification_id notification-id
                             :channel_type    :channel/slack
                             :recipients      [{:type    :notification-recipient/raw-value
                                                :details {:value "#general"}}]}
                new-handlers (conj (:handlers @notification) new-handler)]
            (notification.tu/with-channel-fixtures [:channel/slack]
              (is (=? {:channel_type "channel/slack"
                       :recipients   [{:type    "notification-recipient/raw-value"
                                       :details {:value "#general"}}]}
                      (->> (update-notification (assoc @notification :handlers new-handlers))
                           :handlers (m/find-first #(= "channel/slack" (:channel_type %)))))))))))))

(deftest update-notification-audit-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-premium-features #{:audit-app}
      (notification.tu/with-card-notification
        [notification {:notification {:creator_id (mt/user->id :rasta)}
                       :handlers     [{:channel_type "channel/email"
                                       :recipients   [{:type    :notification-recipient/user
                                                       :user_id (mt/user->id :lucky)}]}]}]
        (mt/user-http-request
         :crowberto :put 200
         (format "notification/%d" (:id notification))
         (assoc notification :active false
                :subscriptions [{:id            -1
                                 :notification_id (:id notification)
                                 :type          "notification-subscription/cron"
                                 :cron_schedule "0 0 0 * * ?"}]))
        (testing "updating a notification publishes an event/notification-update event"
          (is (= {:topic :notification-update
                  :user_id (mt/user->id :crowberto)
                  :model "Notification"
                  :model_id (:id notification)
                  :details {:previous {:subscriptions []
                                       :active true}
                            :new      {:subscriptions [{:notification_id (:id notification)
                                                        :type "notification-subscription/cron"
                                                        :event_name nil
                                                        :cron_schedule "0 0 0 * * ?"
                                                        :ui_display_type nil}]
                                       :active false}}}
                 (mt/latest-audit-log-entry))))))))

(deftest update-notification-error-test
  (testing "require auth"
    (is (= "Unauthenticated" (mt/client :put 401 "notification/1"))))
  (testing "404 on unknown notification"
    (is (= "Not found."
           (mt/user-http-request :crowberto :put (format "notification/%d" Integer/MAX_VALUE)
                                 {:creator_id   (mt/user->id :crowberto)
                                  :payload      {:card_id 1}
                                  :payload_type "notification/card"}))))
  (testing "400 on invalid payload"
    (is (=? {:specific-errors {:payload {:card_id ["missing required key, received: nil"]}}}
            (mt/user-http-request :crowberto :put 400 "notification/1" {:creator_id   (mt/user->id :crowberto)
                                                                        :payload      {}
                                                                        :payload_type "notification/card"})))))

(deftest update-notification-route-id-is-authoritative-test
  (testing "PUT /api/notification/:id - the URL names the row being updated; body ids are ignored"
    (notification.tu/with-card-notification
      [notification {}]
      (let [{notification-id    :id
             payload-id         :payload_id
             {card-id :card_id} :payload} notification
            put! (fn [expected-status body]
                   (mt/user-http-request :crowberto :put expected-status
                                         (format "notification/%d" notification-id) body))]
        (testing "a body that omits :id updates the row in place instead of deleting and recreating it"
          (is (=? {:id     notification-id
                   :active false}
                  (put! 200 {:payload_type "notification/card"
                             :active       false
                             :payload      {:card_id        card-id
                                            :send_condition "has_result"}})))
          (testing "\nthe notification and its payload keep their primary keys"
            (is (=? {:active     false
                     :payload_id payload-id}
                    (t2/select-one :model/Notification :id notification-id)))
            (is (true? (t2/exists? :model/NotificationCard :id payload-id)))))
        (testing "a body naming a different notification id is ignored - the URL row is updated in place"
          (is (=? {:id notification-id}
                  (put! 200 (assoc notification :id (inc notification-id)))))
          (is (=? {:active     true
                   :payload_id payload-id}
                  (t2/select-one :model/Notification :id notification-id))))
        (testing "a body payload naming a different payload row is ignored - the payload keeps its primary key"
          (is (=? {:id notification-id}
                  (put! 200 (assoc-in notification [:payload :id] (inc payload-id)))))
          (is (true? (t2/exists? :model/NotificationCard :id payload-id))))
        (testing "no orphan payload rows were created along the way"
          (is (= 1 (t2/count :model/NotificationCard :card_id card-id))))))))

(deftest put-creator-id-permissions-test
  (testing "PUT /api/notification/:id and creator_id"
    (notification.tu/with-card-notification
      [notification {:notification {:creator_id (mt/user->id :rasta)}}]
      (let [notification-id (:id notification)
            put!            (fn [user expected-status body]
                              (mt/user-http-request user :put expected-status
                                                    (format "notification/%d" notification-id)
                                                    (merge notification body)))]
        (testing "superuser can reassign owner"
          (put! :crowberto 200 {:creator_id (mt/user->id :lucky)})
          (is (= (mt/user->id :lucky)
                 (t2/select-one-fn :creator_id :model/Notification :id notification-id))))
        (testing "non-superuser cannot reassign owner — even the current owner (403 from mi/can-update?)"
          (put! :lucky 403 {:creator_id (mt/user->id :rasta)})
          (is (= (mt/user->id :lucky)
                 (t2/select-one-fn :creator_id :model/Notification :id notification-id))))
        (testing "echoing back the unchanged creator_id is fine for non-superusers"
          (put! :lucky 200 {:creator_id (mt/user->id :lucky)}))))))

(deftest send-notification-by-id-api-test
  (mt/with-temp [:model/Channel {http-channel-id :id} {:type    :channel/http
                                                       :details {:url         "https://metabase.com/testhttp"
                                                                 :auth-method "none"}}]
    (notification.tu/with-channel-fixtures [:channel/email :channel/slack]
      (notification.tu/with-card-notification
        [notification {:handlers [{:channel_type :channel/email
                                   :recipients   [{:type    :notification-recipient/user
                                                   :user_id (mt/user->id :crowberto)}]}
                                  {:channel_type :channel/slack
                                   :recipients   [{:type    :notification-recipient/raw-value
                                                   :details {:value "#general"}}]}
                                  {:channel_type :channel/http
                                   :channel_id   http-channel-id}]}]
        ;; this test only check that channel will send, the content are tested in [[metabase.notification.payload.impl.card-test]]
        (testing "send to all handlers"
          (is (=? {:channel/email [{:message    (mt/malli=? some?)
                                    :recipients ["crowberto@metabase.com"]}]
                   :channel/slack [{:blocks  (mt/malli=? some?)
                                    :channel "#general"}]
                   :channel/http [{:body (mt/malli=? some?)}]}
                  (notification.tu/with-captured-channel-send!
                    (mt/user-http-request :crowberto :post 200 (format "notification/%d/send" (:id notification)))))))
        (testing "select handlers"
          (let [handler-ids (->> (:handlers notification)
                                 (filter (comp #{:channel/slack :channel/http} :channel_type))
                                 (map :id))]
            (is (=? #{:channel/slack :channel/http}
                    (set (keys (notification.tu/with-captured-channel-send!
                                 (mt/user-http-request :crowberto :post 200 (format "notification/%d/send" (:id notification))
                                                       {:handler_ids handler-ids}))))))))))))

(deftest send-unsaved-notification-delivery-failure-test
  (testing "POST /api/notification/send answers 502 with the handlers that did not deliver (GDGT-3144)"
    (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query products {:aggregation [[:count]]})}]
      (notification.tu/with-channel-fixtures [:channel/email]
        (mt/with-dynamic-fn-redefs [notification.send/should-skip-retry? (constantly true)]
          (with-redefs [channel/send! (fn [& _] (throw (ex-info "SMTP is down" {})))]
            (let [response (mt/user-http-request :crowberto :post 502 "notification/send"
                                                 {:handlers      [{:channel_type :channel/email
                                                                   :recipients   [{:type    :notification-recipient/user
                                                                                   :user_id (mt/user->id :crowberto)}]}]
                                                  :payload_type  :notification/card
                                                  :payload       {:card_id        card-id
                                                                  :send_condition :has_result
                                                                  :send_once      false}
                                                  :subscriptions [{:type          :notification-subscription/cron
                                                                   :cron_schedule "0 0 0 * * ?"}]})]
              (is (=? {:message         "Failed to deliver to channel/email"
                       :error-code      "notification/delivery-failed"
                       :failed-handlers [{:channel_type "channel/email"
                                          :error_type   "clojure.lang.ExceptionInfo"}]} response))
              (is (not-any? :message (:failed-handlers response))))))))))

(deftest send-unsaved-notification-api-test
  (mt/with-temp [:model/Channel {http-channel-id :id} {:type    :channel/http
                                                       :details {:url         "https://metabase.com/testhttp"
                                                                 :auth-method "none"}}
                 :model/Card    {card-id :id}         {:dataset_query (mt/mbql-query products {:aggregation [[:count]]
                                                                                               :breakout    [$category]})}]
    (notification.tu/with-channel-fixtures [:channel/email :channel/slack]
      (testing "send to all handlers"
        (is (=? {:channel/email [{:message    (mt/malli=? some?)
                                  :recipients ["crowberto@metabase.com"]}]
                 :channel/slack [{:blocks  (mt/malli=? some?)
                                  :channel "#general"}]
                 :channel/http  [{:body (mt/malli=? some?)}]}
                (notification.tu/with-captured-channel-send!
                  (mt/user-http-request :crowberto :post 200 "notification/send"
                                        {:handlers [{:channel_type :channel/email
                                                     :recipients   [{:type    :notification-recipient/user
                                                                     :user_id (mt/user->id :crowberto)}]}
                                                    {:channel_type :channel/slack
                                                     :recipients   [{:type    :notification-recipient/raw-value
                                                                     :details {:value "#general"}}]}
                                                    {:channel_type :channel/http
                                                     :channel_id   http-channel-id}]
                                         :payload_type :notification/card
                                         :payload      {:card_id card-id
                                                        :send_condition :has_result
                                                        :send_once false}
                                         :subscriptions [{:type          :notification-subscription/cron
                                                          :cron_schedule "0 0 0 * * ?"}]}))))))
    (testing "links disabled/enabled based on x-metabase-client header"
      (let [notification-body {:handlers [{:channel_type :channel/email
                                           :recipients   [{:type    :notification-recipient/user
                                                           :user_id (mt/user->id :crowberto)}]}]
                               :payload_type :notification/card
                               :payload      {:card_id card-id
                                              :send_condition :has_result
                                              :send_once false}
                               :subscriptions [{:type          :notification-subscription/cron
                                                :cron_schedule "0 0 0 * * ?"}]}
            has-link? (fn [client-header]
                        (->> (notification.tu/with-captured-channel-send!
                               (if client-header
                                 (mt/user-http-request :crowberto :post 200 "notification/send"
                                                       {:request-options {:headers
                                                                          {"x-metabase-client" client-header}}}
                                                       notification-body)
                                 (mt/user-http-request :crowberto :post 200 "notification/send"
                                                       notification-body)))
                             :channel/email first :message first :content
                             (re-find #"href=")
                             (= "href=")))]
        (testing "x-metabase-client header is embedding-sdk-react (modular embedding SDK): result email has no links"
          (is (false? (has-link? "embedding-sdk-react"))))
        (testing "x-metabase-client header is embedding-simple (modular embedding): result email has no links"
          (is (false? (has-link? "embedding-simple"))))
        (testing "no x-metabase-client header: result email has links"
          (is (true? (has-link? nil))))))))

(deftest send-unsaved-dashboard-notification-emails-user-recipients-test
  (testing "POST /api/notification/send emails the user recipients of an unsaved dashboard notification, not only the raw-email ones (GDGT-3644)"
    (mt/with-temp [:model/Dashboard     {dashboard-id :id} {}
                   :model/Card          {card-id :id}      {:dataset_query (mt/mbql-query products {:aggregation [[:count]]})}
                   :model/DashboardCard {dashcard-id :id}  {:dashboard_id dashboard-id :card_id card-id}]
      (notification.tu/with-channel-fixtures [:channel/email]
        (let [messages (notification.tu/with-captured-channel-send!
                         (mt/user-http-request :crowberto :post 200 "notification/send"
                                               {:payload_type  :notification/dashboard
                                                :payload       {:dashboard_id dashboard-id
                                                                :dashboard_subscription_dashcards
                                                                [{:card_id card-id :dashboard_card_id dashcard-id}]}
                                                :handlers      [{:channel_type :channel/email
                                                                 :recipients   [{:type    :notification-recipient/user
                                                                                 :user_id (mt/user->id :rasta)}
                                                                                {:type    :notification-recipient/raw-value
                                                                                 :details {:value "outsider@example.com"}}]}]
                                                :subscriptions [{:type          :notification-subscription/cron
                                                                 :cron_schedule "0 0 8 * * ? *"}]}))]
          (is (= #{"rasta@metabase.com" "outsider@example.com"}
                 (into #{} (mapcat :recipients) (:channel/email messages)))))))))

(deftest send-unsaved-dashboard-notification-native-parameter-test
  (mt/when-ee-evailable
   (testing "POST /api/notification/send runs a native card with the request's parameter value, not the dashboard default (#18669)"
     (mt/with-premium-features #{:dashboard-subscription-filters}
       (notification.tu/with-channel-fixtures [:channel/email]
         (dashboard.tu/do-with-native-parameter-dashboard
          (fn [dashboard-id dashcards]
            (let [body (-> (notification.tu/with-captured-channel-send!
                             (mt/user-http-request :crowberto :post 200 "notification/send"
                                                   {:payload_type  :notification/dashboard
                                                    :payload       {:dashboard_id                     dashboard-id
                                                                    :dashboard_subscription_dashcards dashcards
                                                                    :parameters                       [{:id "__P__" :value "override-val"}]}
                                                    :handlers      [{:channel_type :channel/email
                                                                     :recipients   [{:type    :notification-recipient/user
                                                                                     :user_id (mt/user->id :rasta)}]}]
                                                    :subscriptions [{:type          :notification-subscription/cron
                                                                     :cron_schedule "0 0 8 * * ? *"}]}))
                           :channel/email first :message first :content)]
              (is (str/includes? body "row-override-val"))
              (is (not (str/includes? body "row-default-val")))))))))))

(deftest send-unsaved-notification-ignores-body-ids-test
  (testing "POST /api/notification/send leaves a saved notification named by the body's id/payload_id untouched"
    (notification.tu/with-card-notification
      [{existing-id :id}
       {:subscriptions [{:type          :notification-subscription/cron
                         :cron_schedule "0 0 0 * * ?"}]}]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query products {:aggregation [[:count]]})}]
        (let [existing-payload-id (t2/select-one-fn :payload_id :model/Notification :id existing-id)]
          (notification.tu/with-channel-fixtures [:channel/email]
            (notification.tu/with-captured-channel-send!
              (mt/user-http-request :rasta :post 200 "notification/send"
                                    {:id           existing-id
                                     :payload_id   (+ existing-payload-id 999999)
                                     :payload_type :notification/card
                                     :payload      {:card_id        card-id
                                                    :send_condition :has_result
                                                    :send_once      false}
                                     :handlers     [{:channel_type :channel/email
                                                     :recipients   [{:type    :notification-recipient/user
                                                                     :user_id (mt/user->id :rasta)}]}]}))
            (is (t2/exists? :model/Notification :id existing-id))
            (is (t2/exists? :model/NotificationCard :id existing-payload-id))
            (is (= 1 (t2/count :model/NotificationSubscription :notification_id existing-id)))))))))

(deftest send-unsaved-card-notification-omits-management-links-test
  (testing "POST /api/notification/send emails from unsaved alert have no manage or unsubscribe link"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :venues)))}]
        (notification.tu/with-channel-fixtures [:channel/email]
          (let [emails (:channel/email
                        (notification.tu/with-captured-channel-send!
                          (mt/user-http-request :crowberto :post 200 "notification/send"
                                                {:payload_type :notification/card
                                                 :payload      {:card_id        card-id
                                                                :send_condition :has_result
                                                                :send_once      false}
                                                 :handlers     [{:channel_type :channel/email
                                                                 :recipients   [{:type    :notification-recipient/user
                                                                                 :user_id (mt/user->id :crowberto)}
                                                                                {:type    :notification-recipient/raw-value
                                                                                 :details {:value "user@example.com"}}]}]})))]
            (is (= 2 (count emails)))
            (doseq [email emails
                    :let [content (-> email :message first :content)]]
              (testing (str/join ", " (:recipients email))
                (is (str/includes? content "Sent from"))
                (is (not (str/includes? content "Manage your subscriptions")))
                (is (not (str/includes? content "Unsubscribe")))))))))))

(deftest get-notification-permissions-test
  (mt/with-temp
    [:model/User {third-user-id :id} {:is_superuser false}]
    (notification.tu/with-card-notification
      [notification {:notification {:creator_id (mt/user->id :rasta)}
                     :handlers     [{:channel_type "channel/email"
                                     :recipients   [{:type    :notification-recipient/user
                                                     :user_id (mt/user->id :lucky)}]}]}]
      (let [get-notification (fn [user-or-id expected-status]
                               (mt/user-http-request user-or-id :get expected-status (format "notification/%d" (:id notification))))]
        (testing "admin can view"
          (get-notification :crowberto 200))
        (testing "creator can view"
          (get-notification :rasta 200))
        (testing "recipient can view"
          (get-notification :lucky 200))
        (testing "other than that no one can view"
          (get-notification third-user-id 403))))))

(deftest get-system-event-permissions-test
  (notification.tu/with-system-event-notification!
    [notification {:event :mb-test/permissions
                   :notification {:creator_id (mt/user->id :rasta)}}]
    (let [get-notification (fn [user-or-id expected-status]
                             (mt/user-http-request user-or-id :get expected-status (format "notification/%d" (:id notification))))]
      (testing "admin can view"
        (get-notification :crowberto 200))
      (testing "creator can view"
        (get-notification :rasta 200))
      (testing "other than that no one can view"
        (get-notification :lucky 403)))))

(defmacro ^:private with-disabled-subscriptions-permissions!
  [& body]
  `(try
     (perms/revoke-application-permissions! (perms/all-users-group) :subscription)
     ~@body
     (finally
       (perms/grant-application-permissions! (perms/all-users-group) :subscription))))

(deftest create-card-notification-permissions-test
  (mt/with-model-cleanup [:model/Notification]
    (binding [collection/*allow-deleting-personal-collections* true]
      (with-disabled-subscriptions-permissions!
        (mt/with-user-in-groups [group {:name "test notification perm"}
                                 user  [group]]
          (mt/with-temp
            [:model/Card {card-id :id} {:collection_id (personal-collection-id user)}]
            (let [create-notification! (fn [user-or-id expected-status]
                                         (mt/user-http-request user-or-id :post expected-status "notification"
                                                               {:payload_type "notification/card"
                                                                :creator_id   (mt/user->id :rasta)
                                                                :payload      {:card_id card-id}}))]
              (mt/with-premium-features #{}
                (testing "admin can create"
                  (create-notification! :crowberto 200))
                (testing "users who can view the card can create"
                  (create-notification! user 200))
                (testing "normal users can't create"
                  (create-notification! :rasta 403))
                (mt/when-ee-evailable
                 (mt/with-premium-features #{:advanced-permissions}
                   (testing "with advanced-permissions enabled"
                     (testing "cannot create if they don't have subscriptions permissions enabled"
                       (create-notification! user 403)
                       (create-notification! :rasta 403))
                     (testing "can create if they have subscriptions permissions enabled"
                       (perms/grant-application-permissions! group :subscription)
                       (create-notification! user 200)
                       (create-notification! :rasta 403)))))))))))))

(deftest card-notification-permissions-without-ee-code-test
  (testing "a token advertising :advanced-permissions doesn't lock non-admins out of alerts on a jar with no EE code"
    ;; Must stay outside `mt/when-ee-evailable`: the OSS CI jobs are the only place this regresses, and that
    ;; macro compiles its body out of them. The explicit `:subscription` grant keeps the expected status
    ;; identical on both matrices.
    (mt/with-model-cleanup [:model/Notification]
      (binding [collection/*allow-deleting-personal-collections* true]
        (mt/with-user-in-groups [group {:name "notification perm, no ee code"}
                                 user  [group]]
          (perms/grant-application-permissions! group :subscription)
          (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id user)}]
            (mt/with-premium-features #{:advanced-permissions}
              (let [notification (mt/user-http-request user :post 200 "notification"
                                                       {:payload_type "notification/card"
                                                        :payload      {:card_id card-id}})
                    ;; drop creator_id: echoing it back reads as a (superuser-only) owner reassignment
                    update!      (fn [changes]
                                   (mt/user-http-request user :put 200 (format "notification/%d" (:id notification))
                                                         (merge (dissoc notification :creator_id)
                                                                {:updated_at (t/offset-date-time)}
                                                                changes)))]
                (testing "the creator can update it"
                  (update! {}))
                (testing "and archive it"
                  (is (=? {:active false} (update! {:active false}))))))))))))

(deftest update-card-notification-permissions-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-user-in-groups [group {:name "test notification perm"}
                             user  [group]]
      (notification.tu/with-card-notification
        [notification {:card         {:collection_id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :rasta))}
                       :notification {:creator_id (mt/user->id :rasta)}}]
        (let [update!                     (fn [user-or-id expected-status]
                                            ;; This test exercises card-view + subscription permissions, not owner
                                            ;; reassignment. Drop creator_id from the body — otherwise the stale value
                                            ;; left over after change-notification-creator would read as a (forbidden,
                                            ;; non-superuser) reassignment and 400 before the permission checks run.
                                            (mt/user-http-request user-or-id :put expected-status (format "notification/%d" (:id notification))
                                                                  (-> notification
                                                                      (dissoc :creator_id)
                                                                      (assoc :updated_at (t/offset-date-time)))))
              change-notification-creator (fn [user-id]
                                            ;; :model/Notification prevents updating creator_id, so we need to use table
                                            ;; name
                                            (t2/update! (t2/table-name :model/Notification) :id (:id notification) {:creator_id user-id}))
              move-card-collection        (fn [user-id]
                                            (t2/update! :model/Card :id (-> notification :payload :card_id)
                                                        {:collection_id (personal-collection-id user-id)}))]
          (mt/with-premium-features #{}
            (testing "admin can update"
              (update! :crowberto 200))
            (testing "owner can update"
              (update! :rasta 200))
            (testing "owner can't no longer update if they can't view the card"
              (try
                ;; card is moved to crowberto's collection
                (move-card-collection (mt/user->id :crowberto))
                (update! :rasta 403)
                (finally
                  ;; move it back
                  (move-card-collection (mt/user->id :rasta)))))
            (testing "other than that noone can update"
              (update! :lucky 403))
            (mt/when-ee-evailable
             ;; change notification's creator to user for easy of testing
             (with-disabled-subscriptions-permissions!
               (try
                 (change-notification-creator (:id user))
                 (move-card-collection (:id user))
                 (mt/with-premium-features #{:advanced-permissions}
                   (testing "owners won't be able to update without subscription permissions"
                     (perms/revoke-application-permissions! (perms/all-users-group) :subscription)
                     (perms/revoke-application-permissions! group :subscription)
                     (update! (:id user) 403))
                   (testing "owners can update with subscription permissions"
                     (perms/grant-application-permissions! group :subscription)
                     (update! (:id user) 200)
                     (testing "but no longer able to update of they can't view the card"
                       (try
                         ;; card is moved to crowberto's collection
                         (move-card-collection (mt/user->id :crowberto))
                         (update! :rasta 403)
                         (finally
                           ;; move it back
                           (move-card-collection (mt/user->id :rasta)))))))
                 (finally
                   (change-notification-creator (mt/user->id :rasta))
                   (move-card-collection (mt/user->id :rasta))))))))))))

(deftest create-notification-template-permission-test
  (testing "POST /api/notification - attaching a ChannelTemplate requires the same permission as writing one directly"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
        (binding [collection/*allow-deleting-personal-collections* true]
          (mt/with-user-in-groups [_group {:name "template-perms create"}
                                   user   [_group]]
            (mt/with-temp
              [:model/Card            {card-id :id}            {:collection_id (personal-collection-id user)}
               :model/ChannelTemplate {system-template-id :id} notification.tu/channel-template-email-with-handlebars-body]
              (let [inline-template (-> notification.tu/channel-template-email-with-handlebars-body
                                        (update :channel_type u/qualified-name)
                                        (update-in [:details :type] u/qualified-name))
                    create!         (fn [user-or-id expected-status handler]
                                      (mt/user-http-request user-or-id :post expected-status "notification"
                                                            {:payload_type "notification/card"
                                                             :payload      {:card_id card-id}
                                                             :handlers     [(merge {:channel_type :channel/email
                                                                                    :recipients   [{:type    :notification-recipient/user
                                                                                                    :user_id (:id user)}]}
                                                                                   handler)]}))]
                (testing "a handler with no template is unaffected - a card-viewer can still create"
                  (create! user 200 {}))
                (testing "referencing an existing (system) template by id"
                  (testing "a non-admin who can view the card cannot"
                    (create! user 403 {:template_id system-template-id}))
                  (testing "nor can an admin: a handler names only its own template"
                    (create! :crowberto 400 {:template_id system-template-id})))
                (testing "attaching an inline template"
                  (testing "a non-admin who can view the card cannot"
                    (create! user 403 {:template inline-template}))
                  (testing "an admin can"
                    (create! :crowberto 200 {:template inline-template})))))))))))

(deftest update-notification-template-permission-test
  (testing "PUT /api/notification/:id - overwriting or deleting a bound ChannelTemplate requires template write permission"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/ChannelTemplate {system-template-id :id} notification.tu/channel-template-email-with-handlebars-body]
        (notification.tu/with-card-notification
          [notification {:card         {:collection_id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :rasta))}
                         :notification {:creator_id (mt/user->id :rasta)}
                         :handlers     [{:channel_type :channel/email
                                         :template_id  system-template-id
                                         :recipients   [{:type    :notification-recipient/user
                                                         :user_id (mt/user->id :rasta)}]}]}]
          (let [notification-id (:id notification)
                ;; the fully hydrated notification is the canonical PUT body
                body            (mt/user-http-request :crowberto :get 200 (format "notification/%d" notification-id))
                put!            (fn [user-or-id expected-status handlers-fn]
                                  (mt/user-http-request user-or-id :put expected-status (format "notification/%d" notification-id)
                                                        ;; drop creator_id so echoing it back doesn't read as a (forbidden) reassignment
                                                        (-> body (dissoc :creator_id) (update :handlers handlers-fn))))
                overwrite-with  (fn [name']
                                  (fn [[handler]]
                                    [(assoc handler :template {:id           system-template-id
                                                               :channel_type :channel/email
                                                               :name         name'
                                                               :details      {:type    :email/handlebars-text
                                                                              :subject "updated subject"
                                                                              :body    "<h1>updated body</h1>"}})]))
                original        (t2/select-one :model/ChannelTemplate :id system-template-id)]
            (testing "the owner (non-admin) cannot overwrite the referenced template - the row is untouched"
              (put! :rasta 403 (overwrite-with "renamed"))
              (is (=? (select-keys original [:name :details])
                      (select-keys (t2/select-one :model/ChannelTemplate :id system-template-id) [:name :details]))))
            (testing "the owner (non-admin) cannot delete the referenced template by omitting it"
              (put! :rasta 403 (fn [[handler]] [(dissoc handler :template :template_id)]))
              (is (true? (t2/exists? :model/ChannelTemplate :id system-template-id))))
            (testing "an admin can overwrite the template"
              (put! :crowberto 200 (overwrite-with "admin-renamed"))
              (is (= "admin-renamed" (t2/select-one-fn :name :model/ChannelTemplate :id system-template-id))))))))))

(deftest send-saved-notification-permissions-test
  (mt/with-temp [:model/User {third-user-id :id} {:is_superuser false}]
    (notification.tu/with-card-notification
      [notification {:notification {:creator_id (mt/user->id :rasta)}
                     :handlers     [{:channel_type "channel/email"
                                     :recipients   [{:type    :notification-recipient/user
                                                     :user_id (mt/user->id :lucky)}]}]}]
      (let [send-notification (fn [user-or-id expected-status]
                                (mt/user-http-request user-or-id :get expected-status (format "notification/%d" (:id notification))))]
        (testing "admin can send"
          (send-notification :crowberto 200))
        (testing "creator can send"
          (send-notification :rasta 200))
        (testing "recipient can send"
          (send-notification :lucky 200))
        (testing "other than that no one can send"
          (send-notification third-user-id 403))))))

(deftest send-unsaved-notification-permissions-test
  (mt/with-model-cleanup [:model/Notification]
    (binding [collection/*allow-deleting-personal-collections* true]
      (mt/with-user-in-groups [group {:name "test notification perm"}
                               user  [group]]
        (mt/with-temp
          [:model/Card {card-id :id} {:collection_id (personal-collection-id user)}]
          (let [create-notification! (fn [user-or-id expected-status]
                                       (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _args] {:status :sent})]
                                         (mt/user-http-request user-or-id :post expected-status "notification/send"
                                                               {:payload_type  "notification/card"
                                                                :creator_id    (mt/user->id :rasta)
                                                                :handlers      []
                                                                :subscriptions []
                                                                :payload       {:card_id card-id}})))]
            (mt/with-premium-features #{}
              (testing "admin can send"
                (create-notification! :crowberto 200))
              (testing "users who can view the card can send"
                (create-notification! (:id user) 200))
              (testing "normal users can't send"
                (create-notification! :rasta 403))
              (mt/when-ee-evailable
               (with-disabled-subscriptions-permissions!
                 (mt/with-premium-features #{:advanced-permissions}
                   (testing "when advanced subscription permissions is enabled and users can read the card"
                     (testing "can't send if don't have subscription permissions"
                       (perms/revoke-application-permissions! group :subscription)
                       (create-notification! (:id user) 403))
                     (testing "can send if advanced-permissions is enabled"
                       (perms/grant-application-permissions! group :subscription)
                       (create-notification! (:id user) 200)))))))))))))

(deftest send-notification-by-id-permissions-test
  (testing "POST /api/notification/:id/send requires write access to the notification"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/User {other-user-id :id} {:is_superuser false}]
        (notification.tu/with-card-notification
          [notification {:notification {:creator_id (mt/user->id :rasta)}
                         :handlers     [{:channel_type "channel/email"
                                         :recipients   [{:type    :notification-recipient/user
                                                         :user_id (mt/user->id :lucky)}]}]}]
          (let [send! (fn [user-or-id expected-status]
                        (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _args] {:status :sent})]
                          (mt/user-http-request user-or-id :post expected-status
                                                (format "notification/%d/send" (:id notification)))))]
            (testing "admin can send"
              (send! :crowberto 200))
            (testing "creator can send"
              (send! :rasta 200))
            (testing "a recipient can read the notification but cannot send it"
              (mt/user-http-request :lucky :get 200 (format "notification/%d" (:id notification)))
              (send! :lucky 403))
            (testing "unrelated users cannot send"
              (send! other-user-id 403))))))))

(deftest send-unsaved-notification-template-permissions-test
  (testing "POST /api/notification/send - attaching a ChannelTemplate requires the same permission as writing one"
    (mt/with-premium-features #{}
      (binding [collection/*allow-deleting-personal-collections* true]
        (mt/with-user-in-groups [_group {:name "template-perms send"}
                                 user   [_group]]
          (mt/with-temp
            [:model/Card            {card-id :id}            {:collection_id (personal-collection-id user)}
             :model/ChannelTemplate {system-template-id :id} notification.tu/channel-template-email-with-handlebars-body]
            (let [inline-template (-> notification.tu/channel-template-email-with-handlebars-body
                                      (update :channel_type u/qualified-name)
                                      (update-in [:details :type] u/qualified-name))
                  send!           (fn [user-or-id expected-status handler]
                                    (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _args] {:status :sent})]
                                      (mt/user-http-request user-or-id :post expected-status "notification/send"
                                                            {:payload_type  "notification/card"
                                                             :payload       {:card_id card-id}
                                                             :subscriptions []
                                                             :handlers      [(merge {:channel_type :channel/email
                                                                                     :recipients   [{:type    :notification-recipient/user
                                                                                                     :user_id (:id user)}]}
                                                                                    handler)]})))]
              (testing "a handler with no template is unaffected"
                (send! user 200 {}))
              (testing "a non-admin who can view the card cannot send with a template id or an inline template"
                (send! user 403 {:template_id system-template-id})
                (send! user 403 {:template inline-template}))
              (testing "an admin can"
                (send! :crowberto 200 {:template_id system-template-id})
                (send! :crowberto 200 {:template inline-template})))))))))

(deftest send-unsaved-notification-inline-channel-permissions-test
  (testing "POST /api/notification/send with an inline channel requires channel write permission"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {}]
          (let [inline-http-handler {:channel_type :channel/http
                                     :channel      {:type    :channel/http
                                                    :name    "adhoc-webhook"
                                                    :details {:url         "https://example.com/webhook"
                                                              :auth-method "none"}}}
                send! (fn [user-or-id expected-status]
                        (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _args] {:status :sent})]
                          (mt/user-http-request user-or-id :post expected-status "notification/send"
                                                {:payload_type  :notification/card
                                                 :handlers      [inline-http-handler]
                                                 :subscriptions []
                                                 :payload       {:card_id card-id}})))]
            (testing "an admin can supply an inline channel"
              (send! :crowberto 200))
            (testing "a non-admin user cannot"
              (send! :rasta 403))))))))

(deftest send-unsaved-notification-existing-channel-permissions-test
  (testing "POST /api/notification/send naming an existing channel by channel_id requires channel write permission"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Card    {card-id :id} {}
                     :model/Channel {chn-id :id}  {:type    :channel/http
                                                   :details {:url         "https://example.com/webhook"
                                                             :auth-method "none"}}]
        (let [send! (fn [user-or-id channel-id expected-status]
                      (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _args] {:status :sent})]
                        (mt/user-http-request user-or-id :post expected-status "notification/send"
                                              {:payload_type  :notification/card
                                               :handlers      [{:channel_type :channel/http
                                                                :channel_id   channel-id}]
                                               :subscriptions []
                                               :payload       {:card_id card-id}})))]
          (testing "an admin can send to an existing channel"
            (send! :crowberto chn-id 200))
          (testing "a non-admin user cannot"
            (send! :rasta chn-id 403))
          (testing "a non-admin user gets the same 403 for a channel id that doesn't exist"
            (send! :rasta Integer/MAX_VALUE 403)))))))

(deftest list-notifications-basic-test
  (testing "GET /api/notification"
    (mt/with-model-cleanup [:model/Notification]
      (notification.tu/with-card-notification [{rasta-noti-1 :id} {:notification {:creator_id (mt/user->id :rasta)}
                                                                   :handlers     [{:channel_type "channel/email"
                                                                                   :recipients   [{:type    :notification-recipient/user
                                                                                                   :user_id (mt/user->id :lucky)}]}]}]
        (notification.tu/with-card-notification [{crowberto-noti-1 :id} {:notification {:creator_id (mt/user->id :crowberto)
                                                                                        :active true}}]
          (notification.tu/with-card-notification [{rasta-noti-2 :id} {:notification {:creator_id (mt/user->id :rasta)
                                                                                      :active false}}]
            (letfn [(get-notification-ids [user & params]
                      (->> (apply mt/user-http-request user :get 200 "notification" params)
                           (map :id)
                           (filter #{rasta-noti-1 crowberto-noti-1 rasta-noti-2})
                           set))]
              (testing "returns all active notifications by default"
                (is (= #{rasta-noti-1 crowberto-noti-1}
                       (get-notification-ids :crowberto))))
              (testing "include inactive notifications"
                (is (= #{rasta-noti-1 crowberto-noti-1 rasta-noti-2}
                       (get-notification-ids :crowberto :include_inactive true)))))))))))

(deftest list-notifications-creator-filter-test
  (testing "GET /api/notification with creator_id filter"
    (mt/with-model-cleanup [:model/Notification]
      (notification.tu/with-card-notification [{rasta-noti :id} {:notification {:creator_id (mt/user->id :rasta)}
                                                                 :handlers     [{:channel_type "channel/email"
                                                                                 :recipients   [{:type    :notification-recipient/user
                                                                                                 :user_id (mt/user->id :lucky)}]}]}]
        (letfn [(get-notification-ids [user & params]
                  (->> (apply mt/user-http-request user :get 200 "notification" params)
                       (map :id)
                       (filter #{rasta-noti})
                       set))]
          (testing "admin can view"
            (is (= #{rasta-noti}
                   (get-notification-ids :crowberto :creator_id (mt/user->id :rasta)))))
          (testing "creators can view notifications they created"
            (is (= #{rasta-noti}
                   (get-notification-ids :rasta :creator_id (mt/user->id :rasta)))))
          (testing "recipients can view"
            (is (= #{rasta-noti}
                   (get-notification-ids :lucky :creator_id (mt/user->id :rasta)))))
          (testing "other than that no one can view"
            (mt/with-temp [:model/User {third-user-id :id} {:is_superuser false}]
              (is (= #{}
                     (get-notification-ids third-user-id :creator_id (mt/user->id :rasta))))))
          (testing "non-existent creator id returns empty set"
            (is (= #{}
                   (get-notification-ids :crowberto :creator_id Integer/MAX_VALUE)))))))))

(deftest list-notifications-recipient-filter-test
  (testing "GET /api/notification with recipient_id filter"
    (mt/with-model-cleanup [:model/Notification]
      (notification.tu/with-card-notification [{rasta-noti :id} {:notification {:creator_id (mt/user->id :rasta)}
                                                                 :handlers     [{:channel_type "channel/email"
                                                                                 :recipients   [{:type    :notification-recipient/user
                                                                                                 :user_id (mt/user->id :lucky)}]}]}]
        (letfn [(get-notification-ids [user & params]
                  (->> (apply mt/user-http-request user :get 200 "notification" params)
                       (map :id)
                       (filter #{rasta-noti})
                       set))]
          (testing "admin can view"
            (is (= #{rasta-noti}
                   (get-notification-ids :crowberto :recipient_id (mt/user->id :lucky)))))
          (testing "recipients can view notifications they receive"
            (is (= #{rasta-noti}
                   (get-notification-ids :lucky :recipient_id (mt/user->id :lucky)))))
          (testing "creators can view"
            (is (= #{rasta-noti}
                   (get-notification-ids :rasta :recipient_id (mt/user->id :lucky)))))
          (testing "other than that no one can view"
            (mt/with-temp [:model/User {third-user-id :id} {:is_superuser false}]
              (is (= #{}
                     (get-notification-ids third-user-id :recipient_id (mt/user->id :lucky))))))
          (testing "non-existent recipient id returns empty set"
            (is (= #{}
                   (get-notification-ids :crowberto :recipient_id Integer/MAX_VALUE)))))))))

(deftest list-notifications-creator-or-recipient-id-filter-test
  (testing "GET /api/notification with :creator_or_recipient_id filter"
    (mt/with-model-cleanup [:model/Notification]
      (notification.tu/with-card-notification [{rasta-noti :id} {:notification {:creator_id (mt/user->id :rasta)}
                                                                 :handlers     [{:channel_type "channel/email"
                                                                                 :recipients   [{:type    :notification-recipient/user
                                                                                                 :user_id (mt/user->id :lucky)}
                                                                                                {:type    :notification-recipient/user
                                                                                                 :user_id (mt/user->id :rasta)}]}]}]
        (notification.tu/with-card-notification [{lucky-noti :id} {:notification {:creator_id (mt/user->id :lucky)}
                                                                   :handlers     [{:channel_type "channel/email"
                                                                                   :recipients   [{:type    :notification-recipient/user
                                                                                                   :user_id (mt/user->id :rasta)}]}]}]
          (letfn [(get-notification-ids [user & params]
                    (->> (apply mt/user-http-request user :get 200 "notification" params)
                         (map :id)
                         (filter #{rasta-noti lucky-noti})
                         sort))]
            (testing "return notifications where user is either creator or recipient"
              (is (= (sort [rasta-noti lucky-noti])
                     (get-notification-ids :crowberto :creator_or_recipient_id (mt/user->id :rasta)))))))))))

(deftest list-notifications-card-filter-test
  (testing "GET /api/notification with card_id filter"
    (mt/with-model-cleanup [:model/Notification]
      (notification.tu/with-card-notification [{rasta-noti :id} {:notification {:creator_id (mt/user->id :rasta)}
                                                                 :handlers     [{:channel_type "channel/email"
                                                                                 :recipients   [{:type    :notification-recipient/user
                                                                                                 :user_id (mt/user->id :lucky)}]}]}]
        (let [card-id (-> (t2/select-one :model/Notification :id rasta-noti)
                          models.notification/hydrate-notification
                          :payload
                          :card_id)]
          (letfn [(get-notification-ids [user & params]
                    (->> (apply mt/user-http-request user :get 200 "notification" params)
                         (map :id)
                         (filter #{rasta-noti})
                         set))]
            (testing "admin can view"
              (is (= #{rasta-noti}
                     (get-notification-ids :crowberto :card_id card-id))))
            (testing "creators can view notifications with their cards"
              (is (= #{rasta-noti}
                     (get-notification-ids :rasta :card_id card-id))))
            (testing "recipients can view"
              (is (= #{rasta-noti}
                     (get-notification-ids :lucky :card_id card-id))))
            (testing "other than that no one can view"
              (mt/with-temp [:model/User {third-user-id :id} {:is_superuser false}]
                (is (= #{}
                       (get-notification-ids third-user-id :card_id card-id)))))
            (testing "non-existent card id returns empty set"
              (is (= #{}
                     (get-notification-ids :crowberto :card_id Integer/MAX_VALUE))))))))))

(deftest list-notifications-combined-filters-test
  (testing "GET /api/notification with multiple filters"
    (mt/with-model-cleanup [:model/Notification]
      (notification.tu/with-card-notification [{rasta-noti :id} {:notification {:creator_id (mt/user->id :rasta)}
                                                                 :handlers     [{:channel_type "channel/email"
                                                                                 :recipients   [{:type    :notification-recipient/user
                                                                                                 :user_id (mt/user->id :lucky)}]}]}]
        (let [card-id (-> (t2/select-one :model/Notification :id rasta-noti)
                          models.notification/hydrate-notification
                          :payload
                          :card_id)]
          (letfn [(get-notification-ids [user & params]
                    (->> (apply mt/user-http-request user :get 200 "notification" params)
                         (map :id)
                         (filter #{rasta-noti})
                         set))]
            (testing "can filter by creator_id and recipient_id"
              (is (= #{rasta-noti}
                     (get-notification-ids :crowberto
                                           :creator_id (mt/user->id :rasta)
                                           :recipient_id (mt/user->id :lucky)))))
            (testing "can filter by creator_id and card_id"
              (is (= #{rasta-noti}
                     (get-notification-ids :crowberto
                                           :creator_id (mt/user->id :rasta)
                                           :card_id card-id))))
            (testing "can filter by recipient_id and card_id"
              (is (= #{rasta-noti}
                     (get-notification-ids :crowberto
                                           :recipient_id (mt/user->id :lucky)
                                           :card_id card-id))))
            (testing "can filter by all three"
              (is (= #{rasta-noti}
                     (get-notification-ids :crowberto
                                           :creator_id (mt/user->id :rasta)
                                           :recipient_id (mt/user->id :lucky)
                                           :card_id card-id))))
            (testing "returns empty set when any filter doesn't match"
              (is (= #{}
                     (get-notification-ids :crowberto
                                           :creator_id (mt/user->id :rasta)
                                           :recipient_id Integer/MAX_VALUE
                                           :card_id card-id))))))))))

(deftest unsubscribe-notification-test
  (mt/with-model-cleanup [:model/Notification]
    (let [unsbuscribe     (fn [user status thunk]
                            (notification.tu/with-card-notification
                              [{noti-id :id} {:notification {:creator_id (mt/user->id :crowberto)}
                                              :handlers     [{:channel_type "channel/email"
                                                              :recipients   [{:type    :notification-recipient/user
                                                                              :user_id (mt/user->id :crowberto)}
                                                                             {:type    :notification-recipient/user
                                                                              :user_id (mt/user->id :lucky)}]}]}]
                              (mt/user-http-request user :post status (format "notification/%d/unsubscribe" noti-id))
                              (thunk (models.notification/hydrate-notification (t2/select-one :model/Notification :id noti-id)))))
          email-recipients (fn [notification]
                             (->> notification :handlers (m/find-first #(= :channel/email (:channel_type %))) :recipients))]
      (testing "creator can unsubscribe themselves"
        (unsbuscribe
         :crowberto 204
         (fn [noti]
           (is (=?
                [{:type    :notification-recipient/user
                  :user_id (mt/user->id :lucky)}]
                (email-recipients noti))))))
      (testing "recipient can unsubscribe themselves"
        (unsbuscribe
         :lucky 204
         (fn [noti]
           (is (=?
                [{:type    :notification-recipient/user
                  :user_id (mt/user->id :crowberto)}]
                (email-recipients noti))))))
      (testing "other than that no one can unsubscribe"
        (unsbuscribe
         :rasta 403
         (fn [noti]
           (is (=?
                [{:type    :notification-recipient/user
                  :user_id (mt/user->id :crowberto)}
                 {:type    :notification-recipient/user
                  :user_id (mt/user->id :lucky)}]
                (email-recipients noti)))))))))

(deftest unsubscribe-notification-only-current-notification-test
  (testing "test that unsubscribe will only unsubscribe from the specified notification"
    (notification.tu/with-channel-fixtures [:channel/email]
      (mt/with-model-cleanup [:model/Notification]
        (let [email-recipients (fn [noti-id]
                                 (->> (t2/select-one :model/Notification :id noti-id)
                                      models.notification/hydrate-notification
                                      :handlers
                                      (m/find-first #(= :channel/email (:channel_type %)))
                                      :recipients))]
          (notification.tu/with-card-notification [{noti-1 :id} {:notification {:creator_id (mt/user->id :rasta)}
                                                                 :handlers     [{:channel_type "channel/email"
                                                                                 :recipients   [{:type    :notification-recipient/user
                                                                                                 :user_id (mt/user->id :lucky)}]}]}]
            (notification.tu/with-card-notification [{noti-2 :id} {:notification {:creator_id (mt/user->id :rasta)}
                                                                   :handlers     [{:channel_type "channel/email"
                                                                                   :recipients   [{:type    :notification-recipient/user
                                                                                                   :user_id (mt/user->id :lucky)}]}]}]
              ;; Unsubscribe from first notification
              (mt/user-http-request :lucky :post 204 (format "notification/%d/unsubscribe" noti-1))
              ;; Check first notification has no recipients
              ;; First notification should have no recipients
              (is (empty? (email-recipients noti-1)))
              ;; Second notification should still have lucky as recipient
              (is (=? [{:type    :notification-recipient/user
                        :user_id (mt/user->id :lucky)}]
                      (email-recipients noti-2))))))))))

(deftest unsubscribe-receive-email-test
  (testing "test that unsubscribe will not receive email"
    (mt/with-model-cleanup [:model/Notification]
      (notification.tu/with-channel-fixtures [:channel/email]
        (notification.tu/with-card-notification [{noti-1 :id
                                                  :as notification} {:notification {:creator_id (mt/user->id :rasta)}
                                                                     :card         {:name "My Card"}
                                                                     :handlers     [{:channel_type "channel/email"
                                                                                     :recipients   [{:type    :notification-recipient/user
                                                                                                     :user_id (mt/user->id :lucky)}]}]}]
          (let [[email] (notification.tu/with-mock-inbox-email!
                          (with-send-messages-sync!
                            (mt/user-http-request :lucky :post 204 (format "notification/%d/unsubscribe" noti-1))))
                a-href (format "<a href=\"https://testmb.com/question/%d\">My Card</a>."
                               (-> notification :payload :card_id))]
            (testing "sends unsubscribe confirmation email"
              (is (=? {:bcc     #{"lucky@metabase.com"}
                       :subject "You unsubscribed from an alert"
                       :body    [{"You’re no longer receiving alerts about" true
                                  a-href                                    true}]}
                      (mt/summarize-multipart-single-email email
                                                           #"You’re no longer receiving alerts about"
                                                           (re-pattern a-href)))))))))))

(deftest unsubscribe-notification-audit-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-premium-features #{:audit-app}
      (notification.tu/with-card-notification
        [notification {:notification {:creator_id (mt/user->id :rasta)}
                       :handlers     [{:channel_type "channel/email"
                                       :recipients   [{:type    :notification-recipient/user
                                                       :user_id (mt/user->id :lucky)}]}]}]
        (mt/user-http-request :lucky :post 204 (format "notification/%d/unsubscribe" (:id notification)))
        (testing "unsubscribing from a notification publishes an event/notification-unsubscribe event"
          (is (= {:topic    :notification-unsubscribe
                  :user_id  (mt/user->id :lucky)
                  :model    "Notification"
                  :model_id (:id notification)
                  :details  {}}
                 (mt/latest-audit-log-entry))))))))

(deftest notify-notification-updates-email-test
  (testing "notify-notification-updates! sends appropriate emails based on notification changes"
    (mt/with-model-cleanup [:model/Notification]
      (notification.tu/with-channel-fixtures [:channel/email]
        (let [base-notification {:notification {:creator_id (mt/user->id :crowberto)}
                                 :card         (assoc notification.tu/goal-card :name "Test Card")
                                 :handlers     [{:channel_type "channel/email"
                                                 :recipients   [{:type    :notification-recipient/user
                                                                 :user_id  (mt/user->id :rasta)}
                                                                {:type    :notification-recipient/raw-value
                                                                 :details {:value "test@metabase.com"}}]}]}
              make-card-url-tag (fn [notification]
                                  (format "<a href=\".*/question/%d\">Test Card</a>."
                                          (-> notification :payload :card_id)))
              update-notification! (fn [noti-id notification updates]
                                     (notification.tu/with-mock-inbox-email!
                                       (with-send-messages-sync!
                                         (mt/user-http-request :crowberto :put 200
                                                               (format "notification/%d" noti-id)
                                                               (merge notification updates)))))
              check-email (fn [& {:keys [email expected-bcc expected-subject card-url-tag]}]
                            (is (=? {:bcc     expected-bcc
                                     :subject expected-subject
                                     :body    [{card-url-tag true}]}
                                    (mt/summarize-multipart-single-email email (re-pattern card-url-tag)))))]
          (testing "when notification is archived (active -> inactive)"
            (notification.tu/with-card-notification
              [{noti-id :id :as notification} base-notification]
              (let [[email] (update-notification! noti-id notification {:active false})
                    card-url-tag (make-card-url-tag notification)]
                (check-email :email email
                             :expected-bcc #{"rasta@metabase.com" "test@metabase.com"}
                             :expected-subject "You’ve been unsubscribed from an alert"
                             :card-url-tag card-url-tag))))
          (testing "when notification is archived (active -> inactive) with disable_links value:"
            (let [has-link? (fn [disable_links]
                              (notification.tu/with-card-notification
                                [{noti-id :id :as notification} (assoc-in base-notification [:notification-card :disable_links] disable_links)]
                                (->> (update-notification! noti-id notification {:active false})
                                     first :body first :content
                                     (re-find #"href=")
                                     (= "href="))))]
              (testing "false will keep links in the alert unsubscribe email"
                (is (true? (has-link? false))))
              (testing "nil will keep links in the alert unsubscribe email"
                (is (true? (has-link? nil))))
              (testing "true will remove all links in the alert unsubscribe email"
                (is (false? (has-link? true))))))
          (testing "when notification is unarchived (inactive -> active)"
            (notification.tu/with-card-notification
              [{noti-id :id :as notification} (assoc-in base-notification [:notification :active] false)]
              (let [[email] (update-notification! noti-id notification {:active true})
                    card-url-tag (make-card-url-tag notification)]
                (check-email :email email
                             :expected-bcc #{"rasta@metabase.com" "test@metabase.com"}
                             :expected-subject "Crowberto Corv added you to an alert"
                             :card-url-tag card-url-tag))))
          (testing "when recipients are modified"
            (notification.tu/with-card-notification
              [{noti-id :id :as notification} base-notification]
              (let [handler-id (->> notification :handlers (m/find-first #(= :channel/email (:channel_type %))) :id)
                    updated-recipients [{:notification_handler_id handler-id
                                         :type                    :notification-recipient/user
                                         :user_id                 (mt/user->id :lucky)}
                                        {:notification_handler_id handler-id
                                         :type                    :notification-recipient/raw-value
                                         :details                 {:value "new@metabase.com"}}]
                    [removed-email added-email] (update-notification! noti-id notification
                                                                      (assoc-in notification [:handlers 0 :recipients] updated-recipients))
                    card-url-tag (make-card-url-tag notification)]
                (testing "sends unsubscribe email to removed recipients"
                  (check-email :email removed-email
                               :expected-bcc #{"rasta@metabase.com" "test@metabase.com"}
                               :expected-subject "You’ve been unsubscribed from an alert"
                               :card-url-tag card-url-tag))
                (testing "sends subscription email to new recipients"
                  (check-email :email added-email
                               :expected-bcc #{"lucky@metabase.com" "new@metabase.com"}
                               :expected-subject "Crowberto Corv added you to an alert"
                               :card-url-tag card-url-tag)))))
          (testing "no emails sent when recipients haven't changed"
            (notification.tu/with-card-notification
              [{noti-id :id :as notification} base-notification]
              (let [emails (update-notification! noti-id notification
                                                 (assoc-in notification [:payload :send_condition] "goal_above"))]
                (is (empty? emails))))))))))

(deftest archive-notification-reads-deactivated-recipients-once-test
  (mt/with-model-cleanup [:model/Notification]
    (notification.tu/with-channel-fixtures [:channel/email]
      (mt/with-temp [:model/User u1 {:is_active false}
                     :model/User u2 {:is_active false}
                     :model/User u3 {:is_active false}
                     :model/User u4 {:is_active false}
                     :model/User u5 {:is_active false}
                     :model/User u6 {:is_active false}]
        (let [users    [u1 u2 u3 u4 u5 u6]
              archive! (fn [n]
                         (notification.tu/with-card-notification
                           [{noti-id :id :as notification}
                            {:notification {:creator_id (mt/user->id :crowberto)}
                             :card         {:name "Test Card"}
                             :handlers     [{:channel_type "channel/email"
                                             :recipients   (into [{:type    :notification-recipient/raw-value
                                                                   :details {:value "user@example.com"}}
                                                                  {:type    :notification-recipient/user
                                                                   :user_id (mt/user->id :rasta)}]
                                                                 (map (fn [user]
                                                                        {:type    :notification-recipient/user
                                                                         :user_id (:id user)}))
                                                                 (take n users))}]}]
                           (let [calls  (atom nil)
                                 emails (notification.tu/with-mock-inbox-email!
                                          (with-send-messages-sync!
                                            (t2/with-call-count [call-count]
                                              (mt/user-http-request :crowberto :put 200 (format "notification/%d" noti-id)
                                                                    (assoc notification :active false))
                                              (reset! calls (call-count)))))]
                             {:calls @calls
                              :bcc   (set (mapcat :bcc emails))})))]
          (archive! 2)
          (let [two (archive! 2)
                six (archive! 6)]
            (is (= (:calls two) (:calls six)))
            (testing "every deactivated recipient is notified"
              (is (= (into #{"user@example.com" "rasta@metabase.com"} (map :email) users)
                     (:bcc six))))))))))

(deftest validate-email-domains-test
  (mt/when-ee-evailable
   (mt/with-premium-features #{:email-allow-list}
     (mt/with-model-cleanup [:model/Notification]
       (mt/with-temporary-setting-values [subscription-allowed-domains "example.com"]
         (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query orders {:limit 1})}]
           (let [notification {:payload_type  "notification/card"
                               :creator_id    (mt/user->id :crowberto)
                               :payload       {:card_id card-id
                                               :send_condition "has_result"}}
                 failed-handlers [{:channel_type "channel/email"
                                   :recipients   [{:type    "notification-recipient/raw-value"
                                                   :details {:value "ngoc@metabase.com"}}
                                                  {:type    "notification-recipient/raw-value"
                                                   :details {:value "ngoc@metaba.be"}}]}]
                 success-handlers [{:channel_type "channel/email"
                                    :recipients   [{:type    "notification-recipient/raw-value"
                                                    :details {:value "ngoc@example.com"}}]}]]
             (testing "on creation"
               (testing "fail if recipients does not match allowed domains"
                 (is (= "The following email addresses are not allowed: ngoc@metabase.com, ngoc@metaba.be"
                        (mt/user-http-request :crowberto :post 403 "notification" (assoc notification :handlers failed-handlers)))))
               (testing "success if recipients matches allowed domains"
                 (mt/user-http-request :crowberto :post 200 "notification" (assoc notification :handlers success-handlers))))
             (testing "on update"
               (notification.tu/with-card-notification [notification {}]
                 (testing "fail if recipients does not match allowed domains"
                   (is (= "The following email addresses are not allowed: ngoc@metabase.com, ngoc@metaba.be"
                          (mt/user-http-request :crowberto :put 403 (format "notification/%d" (:id notification))
                                                (assoc notification :handlers failed-handlers)))))
                 (testing "success if recipients matches allowed domains"
                   (mt/user-http-request :crowberto :put 200 (format "notification/%d" (:id notification))
                                         (assoc notification :handlers success-handlers)))))
             (testing "on send test"
               (testing "fail if recipients does not match allowed domains"
                 (is (= "The following email addresses are not allowed: ngoc@metabase.com, ngoc@metaba.be"
                        (mt/user-http-request :crowberto :post 403 "notification/send"
                                              (assoc notification :handlers failed-handlers)))))
               (testing "success if recipients matches allowed domains"
                 (mt/user-http-request :crowberto :post 200 "notification/send"
                                       (assoc notification :handlers success-handlers)))))))))))

(deftest send-unsaved-notification-echoed-creator-test
  (testing "POST /api/notification/send accepts a saved notification sent back as fetched, creator included"
    (notification.tu/with-card-notification
      [{notification-id :id}
       {:handlers      [{:channel_type :channel/email
                         :recipients   [{:type    :notification-recipient/user
                                         :user_id (mt/user->id :crowberto)}]}]
        :subscriptions [{:type          :notification-subscription/cron
                         :cron_schedule "0 0 0 * * ?"}]}]
      (notification.tu/with-channel-fixtures [:channel/email]
        (let [echoed (mt/user-http-request :crowberto :get 200 (format "notification/%d" notification-id))]
          (is (some? (get-in echoed [:creator :date_joined])))
          (is (=? {:channel/email [{:recipients ["crowberto@metabase.com"]}]}
                  (notification.tu/with-captured-channel-send!
                    (mt/user-http-request :crowberto :post 200 "notification/send" echoed)))))))))

(deftest send-unsaved-notification-echoed-card-timestamps-test
  (testing "POST /api/notification/send accepts a saved notification sent back as fetched, card timestamps included"
    (notification.tu/with-card-notification
      [{notification-id :id}
       {:card          {:cache_invalidated_at   (t/offset-date-time)
                        :initially_published_at (t/offset-date-time)}
        :handlers      [{:channel_type :channel/email
                         :recipients   [{:type    :notification-recipient/user
                                         :user_id (mt/user->id :crowberto)}]}]
        :subscriptions [{:type          :notification-subscription/cron
                         :cron_schedule "0 0 0 * * ?"}]}]
      (notification.tu/with-channel-fixtures [:channel/email]
        (let [echoed (mt/user-http-request :crowberto :get 200 (format "notification/%d" notification-id))]
          (is (=? {:cache_invalidated_at   some?
                   :initially_published_at some?}
                  (get-in echoed [:payload :card])))
          (is (=? {:channel/email [{:recipients ["crowberto@metabase.com"]}]}
                  (notification.tu/with-captured-channel-send!
                    (mt/user-http-request :crowberto :post 200 "notification/send" echoed)))))))))

(deftest send-unsaved-notification-response-test
  (let [make-req (fn [card-id] {:handlers [{:channel_type :channel/email
                                            :recipients   [{:type    :notification-recipient/user
                                                            :user_id (mt/user->id :crowberto)}]}]
                                :subscriptions [{:type :notification-subscription/cron
                                                 :cron_schedule "0 0 0 * * ?"}]
                                :payload_type  :notification/card
                                :payload       {:card_id card-id
                                                :send_condition "has_result"}})]
    (testing "POST /api/notification/send reports on the success status"
      (testing "sent status"
        (mt/with-model-cleanup [:model/Notification]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query products {:aggregation [[:count]]})}]
            (notification.tu/with-channel-fixtures [:channel/email]
              (notification.tu/with-captured-channel-send!
                (is (=? {:status "sent"}
                        (mt/user-http-request :crowberto :post 200 "notification/send"
                                              (make-req card-id)))))))))
      (testing "skipped status"
        (mt/with-model-cleanup [:model/Notification]
          (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query products {:limit 0})}]
            (notification.tu/with-channel-fixtures [:channel/email]
              (notification.tu/with-captured-channel-send!
                (is (=? {:status "skipped" :skip_reason "No results"}
                        (mt/user-http-request :crowberto :post 200 "notification/send"
                                              (make-req card-id))))))))))))

(deftest send-unsaved-notification-external-unsubscribe-link-test
  (let [email "external@example.com"
        mp (mt/metadata-provider)]
    (notification.tu/with-card-notification
      [saved-alert {:handlers [{:channel_type :channel/email
                                :recipients   [{:type    :notification-recipient/raw-value
                                                :details {:value email}}]}]}]
      (mt/with-temp [:model/Card {card-id :id} {:dataset_query (lib/query mp (lib.metadata/table mp (mt/id :products)))}]
        (let [handler-id (-> saved-alert :handlers first :id)]
          (notification.tu/with-channel-fixtures [:channel/email]
            (testing "A draft cannot sign an unsubscribe link for another user's alert"
              (let [messages (notification.tu/with-captured-channel-send!
                               (mt/user-http-request :rasta :post 200 "notification/send"
                                                     {:payload_type :notification/card
                                                      :payload      {:card_id card-id :send_condition :has_result}
                                                      :handlers     [{:id           handler-id
                                                                      :channel_type :channel/email
                                                                      :recipients   [{:type    :notification-recipient/raw-value
                                                                                      :details {:value email}
                                                                                      :notification_handler_id handler-id}]}]}))
                    [message] (:channel/email messages)]
                (is (= [email] (:recipients message)))
                (is (not (str/includes? (-> message :message first :content) "Unsubscribe")))))
            (testing "Sending the saved alert still includes its unsubscribe link"
              (let [messages (notification.tu/with-captured-channel-send!
                               (mt/user-http-request :crowberto :post 200
                                                     (format "notification/%d/send" (:id saved-alert))))
                    [message] (:channel/email messages)]
                (is (= [email] (:recipients message)))
                (is (str/includes? (-> message :message first :content)
                                   (str "notification-handler-id=" handler-id)))))))))))

(deftest handler-details-round-trip-test
  (mt/with-temp [:model/Card {card-id :id} {:dataset_query (mt/mbql-query users)}]
    (mt/with-model-cleanup [:model/Notification]
      (let [handler       {:channel_type "channel/email"
                           :recipients   [{:type "notification-recipient/user" :user_id (mt/user->id :crowberto)}]}
            create!       (fn [handler & [status]]
                            (mt/user-http-request :crowberto :post (or status 200) "notification"
                                                  {:payload_type  "notification/card"
                                                   :active        true
                                                   :creator_id    (mt/user->id :crowberto)
                                                   :payload       {:card_id card-id :send_condition "has_result"}
                                                   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 0 * * ?" :ui_display_type "cron/raw"}]
                                                   :handlers      [handler]}))
            details       {:subject "Weekly KPIs" :attachment_only true :include_pdf true}
            created       (create! (assoc handler :details details))
            put!          (fn [details & [status]]
                            (mt/user-http-request :crowberto :put (or status 200) (format "notification/%d" (:id created))
                                                  (update created :handlers (fn [[h]] [(assoc h :details details)]))))]
        (testing "POST stores the details and returns them"
          (is (=? {:handlers [{:details details}]} created)))
        (testing "GET hydrates them"
          (is (=? {:handlers [{:details details}]}
                  (mt/user-http-request :crowberto :get 200 (format "notification/%d" (:id created))))))
        (testing "PUT replaces details as a whole"
          (is (= {:include_pdf true}
                 (-> (put! {:include_pdf true}) :handlers first :details))))
        (testing "PUT with null details clears them"
          (is (nil? (-> (put! nil) :handlers first :details))))
        (testing "a handler without details has none"
          (is (nil? (-> (create! handler) :handlers first :details))))
        (testing "invalid details are a 400"
          (doseq [details [{:subject ""} {:subject "a\nb"} {:subject (apply str (repeat 256 "x"))}
                           {:include_pdf "yes"}]]
            (create! (assoc handler :details details) 400)))
        (testing "an unknown key is dropped, as for other closed request maps"
          (is (= {} (-> (create! (assoc handler :details {:foo "bar"})) :handlers first :details))))))))

;;; ------------------------------------------- dashboard notifications --------------------------------------------

(defn- do-with-dashboard!
  "Calls `f` with the id of a Dashboard in `collection-id` and two dashcards as `{:card_id :dashboard_card_id}`, each
  with a Card of its own."
  [collection-id f]
  (mt/with-temp [:model/Dashboard     {dashboard-id :id} {:collection_id collection-id}
                 :model/Card          {card-1 :id}       {:collection_id collection-id
                                                          :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                 :model/Card          {card-2 :id}       {:collection_id collection-id
                                                          :dataset_query (mt/mbql-query venues {:aggregation [[:count]]})}
                 :model/DashboardCard {dc-1 :id}         {:dashboard_id dashboard-id :card_id card-1}
                 :model/DashboardCard {dc-2 :id}         {:dashboard_id dashboard-id :card_id card-2}]
    (f dashboard-id [{:card_id card-1 :dashboard_card_id dc-1}
                     {:card_id card-2 :dashboard_card_id dc-2}])))

(defn- dashboard-body
  "The request body of a dashboard notification, with an email handler for crowberto and a daily schedule."
  [dashboard-id dashcards]
  {:payload_type  "notification/dashboard"
   :payload       {:dashboard_id                     dashboard-id
                   :dashboard_subscription_dashcards dashcards}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 8 * * ?" :ui_display_type "cron/builder"}]
   :handlers      [{:channel_type "channel/email"
                    :recipients   [{:type "notification-recipient/user" :user_id (mt/user->id :crowberto)}]}]})

(defn- card-body
  "The request body of a card notification with the handlers and subscriptions of `dashboard-body`."
  [card-id]
  (assoc (dashboard-body nil nil)
         :payload_type "notification/card"
         :payload      {:card_id card-id}))

(defn- dashcard-cards [notification]
  (mapv #(select-keys % [:card_id :include_csv])
        (-> notification :payload :dashboard_subscription_dashcards)))

(deftest dashboard-notification-round-trip-test
  (mt/with-model-cleanup [:model/Notification]
    (do-with-dashboard!
     nil
     (fn [dashboard-id [dc-1 dc-2]]
       (let [details {:subject "Weekly KPIs" :attachment_only false :include_pdf true}
             created (mt/user-http-request :crowberto :post 200 "notification"
                                           (-> (dashboard-body dashboard-id [(assoc dc-1 :include_csv true) dc-2])
                                               (assoc-in [:handlers 0 :details] details)))
             url     (format "notification/%d" (:id created))
             put!    (fn [f] (mt/user-http-request :crowberto :put 200 url (f created)))
             stored  (fn [] (dashcard-cards (mt/user-http-request :crowberto :get 200 url)))]
         (testing "POST returns the hydrated dashboard payload with the handler details"
           (is (=? {:payload_type  "notification/dashboard"
                    :payload       {:dashboard_id dashboard-id}
                    :subscriptions [{:cron_schedule "0 0 8 * * ?"}]
                    :handlers      [{:details details}]}
                   created))
           (is (= [{:card_id (:card_id dc-1) :include_csv true}
                   {:card_id (:card_id dc-2) :include_csv false}]
                  (dashcard-cards created))))
         (testing "GET returns the same"
           (is (=? {:payload_type "notification/dashboard"
                    :payload      {:dashboard_id dashboard-id}
                    :handlers     [{:details details}]}
                   (mt/user-http-request :crowberto :get 200 url)))
           (is (= (dashcard-cards created) (stored))))
         (testing "PUT with the dashcards reordered replaces them"
           (let [reversed (-> created :payload :dashboard_subscription_dashcards reverse vec)]
             (is (= [(:card_id dc-2) (:card_id dc-1)]
                    (mapv :card_id (-> (put! #(assoc-in % [:payload :dashboard_subscription_dashcards] reversed))
                                       :payload :dashboard_subscription_dashcards))))
             (is (= [(:card_id dc-2) (:card_id dc-1)] (mapv :card_id (stored))))))
         (testing "PUT with fewer dashcards replaces them"
           (put! #(update-in % [:payload :dashboard_subscription_dashcards] (comp vec (partial take 1))))
           (is (= 1 (count (stored)))))
         (testing "PUT without the dashcards key keeps the stored ones"
           (put! #(update % :payload dissoc :dashboard_subscription_dashcards))
           (is (= 1 (count (stored)))))
         (testing "PUT replaces the handler details whole"
           (put! #(update % :handlers (fn [[h]] [(assoc h :details {:subject "Daily"})])))
           (is (= {:subject "Daily"}
                  (-> (mt/user-http-request :crowberto :get 200 url) :handlers first :details)))))))))

(deftest list-notifications-dashboard-filter-test
  (testing "GET /api/notification with dashboard_id"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (do-with-dashboard!
         nil
         (fn [dashboard-a dashcards-a]
           (do-with-dashboard!
            nil
            (fn [dashboard-b dashcards-b]
              (let [create!     #(:id (mt/user-http-request :crowberto :post 200 "notification" %))
                    noti-a      (create! (dashboard-body dashboard-a dashcards-a))
                    noti-b      (create! (dashboard-body dashboard-b dashcards-b))
                    card-noti   (create! (card-body card-id))
                    ours        #{noti-a noti-b card-noti}
                    ids         (fn [& params]
                                  (into #{} (comp (map :id) (filter ours))
                                        (apply mt/user-http-request :crowberto :get 200 "notification" params)))]
                (testing "only the notifications of that dashboard"
                  (is (= #{noti-a} (ids :dashboard_id dashboard-a)))
                  (is (= #{noti-b} (ids :dashboard_id dashboard-b))))
                (testing "without the filter all of them"
                  (is (= ours (ids))))
                (testing "combined with payload_type"
                  (is (= #{noti-a} (ids :dashboard_id dashboard-a :payload_type "notification/dashboard")))
                  (is (= #{} (ids :dashboard_id dashboard-a :payload_type "notification/card"))))
                (testing "combined with card_id"
                  (is (= #{card-noti} (ids :card_id card-id)))
                  (is (= #{} (ids :dashboard_id dashboard-a :card_id card-id))))
                (testing "a dashboard without notifications"
                  (is (= #{} (ids :dashboard_id Integer/MAX_VALUE)))))))))))))

(defn- insert-dashboard-notifications!
  "Insert `n` dashboard notifications created by `creator-id`, each sending the Card `card-id` of the dashcard
  `dashcard-id` of the Dashboard `dashboard-id`, with an email handler to `recipient-id` when given, and return their
  ids."
  [n creator-id dashboard-id card-id dashcard-id & [recipient-id]]
  (mapv :id (notification.tu/create-notifications!
             (vec (repeat n {:payload_type  :notification/dashboard
                             :active        true
                             :creator_id    creator-id
                             :payload       {:dashboard_id                     dashboard-id
                                             :dashboard_subscription_dashcards [{:card_id           card-id
                                                                                 :dashboard_card_id dashcard-id}]}
                             :subscriptions [notification.tu/default-cron-subscription]
                             :handlers      (if recipient-id [(notification.tu/email-handler [recipient-id])] [])})))))

(deftest list-dashboard-notifications-statement-count-test
  (testing "GET /api/notification as a non-admin runs as many statements for 10 dashboard notifications as for 40, and
            lists only those the user created"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Collection    {collection-id :id} {}
                       :model/Dashboard     {dashboard-id :id}  {:collection_id collection-id}
                       :model/Card          {card-id :id}       {:collection_id collection-id}
                       :model/DashboardCard {dashcard-id :id}   {:dashboard_id dashboard-id :card_id card-id}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) collection-id)
          (let [insert!  #(insert-dashboard-notifications! %1 (mt/user->id %2) dashboard-id card-id dashcard-id)
                others   (insert! 3 :crowberto)
                list-ids #(set (map :id (mt/user-http-request :rasta :get 200 "notification")))
                count-of (fn [n]
                           (let [own (insert! n :rasta)]
                             (list-ids)
                             {:own   own
                              :count (events.tu/real-statement-count! list-ids)}))
                small    (count-of 10)
                large    (count-of 40)]
            (is (= (:count small) (:count large)))
            (let [listed (list-ids)]
              (is (every? listed (concat (:own small) (:own large))))
              (is (not-any? listed others)))))))))

(deftest list-dashboard-notifications-as-recipient-statement-count-test
  (testing "GET /api/notification?creator_or_recipient_id runs as many statements for 10 dashboard notifications as for
            40, and strips the dashcards and recipients of those on a Dashboard the user cannot read"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Collection    {readable-id :id}           {}
                       :model/Collection    {hidden-id :id}             {}
                       :model/Dashboard     {readable-dashboard-id :id} {:collection_id readable-id}
                       :model/Dashboard     {hidden-dashboard-id :id}   {:collection_id hidden-id}
                       :model/Card          {card-id :id}               {:collection_id readable-id}
                       :model/DashboardCard {readable-dashcard-id :id}  {:dashboard_id readable-dashboard-id :card_id card-id}
                       :model/DashboardCard {hidden-dashcard-id :id}    {:dashboard_id hidden-dashboard-id :card_id card-id}]
          (perms/grant-collection-read-permissions! (perms/all-users-group) readable-id)
          (let [rasta-id (mt/user->id :rasta)
                insert!  (fn [n dashboard-id dashcard-id]
                           (insert-dashboard-notifications! n (mt/user->id :crowberto) dashboard-id card-id dashcard-id
                                                            rasta-id))
                list!    #(mt/user-http-request :rasta :get 200 "notification" :creator_or_recipient_id rasta-id)
                count-of (fn [n]
                           (let [readable (insert! n readable-dashboard-id readable-dashcard-id)
                                 hidden   (insert! n hidden-dashboard-id hidden-dashcard-id)]
                             (list!)
                             {:readable readable
                              :hidden   hidden
                              :count    (events.tu/real-statement-count! list!)}))
                small    (count-of 10)
                large    (count-of 40)
                by-id    (m/index-by :id (list!))]
            (is (= (:count small) (:count large)))
            (doseq [id (concat (:readable small) (:readable large))]
              (is (seq (get-in by-id [id :payload :dashboard_subscription_dashcards])))
              (is (seq (-> (by-id id) :handlers first :recipients))))
            (doseq [id (concat (:hidden small) (:hidden large))]
              (is (contains? by-id id))
              (is (not (contains? (get-in by-id [id :payload]) :dashboard_subscription_dashcards)))
              (is (= [false] (map #(contains? % :recipients) (:handlers (by-id id))))))))))))

(deftest unsubscribe-without-dashboard-access-test
  (testing "A recipient who cannot read the Dashboard can still list and unsubscribe from its notification (#22473)"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection {collection-id :id} {}]
        (notification.tu/with-dashboard-notification
          [notification {:dashboard {:collection_id collection-id}
                         :card      {:collection_id collection-id}
                         :handlers  [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
          (let [id         (:id notification)
                rasta-id   (mt/user->id :rasta)
                handler-id (-> notification :handlers first :id)]
            (mt/user-http-request :rasta :get 403 (str "dashboard/" (-> notification :payload :dashboard_id)))
            (is (some #(= id (:id %))
                      (mt/user-http-request :rasta :get 200 "notification" :creator_or_recipient_id rasta-id)))
            (mt/user-http-request :rasta :post 204 (format "notification/%d/unsubscribe" id))
            (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id :user_id rasta-id)))))))))

(defn- group-handler [group-id]
  {:channel_type "channel/email"
   :recipients   [{:type "notification-recipient/group" :permissions_group_id group-id}]})

(deftest dashboard-notification-group-recipient-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/PermissionsGroup {group-id :id} {}
                   :model/Card {card-id :id} {}]
      (do-with-dashboard!
       nil
       (fn [dashboard-id dashcards]
         (let [dashboard   (dashboard-body dashboard-id dashcards)
               with-group  #(assoc % :handlers [(group-handler group-id)])
               send!       (fn [status body]
                             (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _] {:status :sent})]
                               (mt/user-http-request :crowberto :post status "notification/send" body)))]
           (testing "POST rejects a group recipient on a dashboard notification with a 400"
             (mt/user-http-request :crowberto :post 400 "notification" (with-group dashboard)))
           (testing "PUT rejects a group recipient on a dashboard notification with a 400"
             (let [created (mt/user-http-request :crowberto :post 200 "notification" dashboard)]
               (mt/user-http-request :crowberto :put 400 (format "notification/%d" (:id created))
                                     (assoc created :handlers [(group-handler group-id)]))))
           (testing "POST /send rejects it too"
             (send! 400 (with-group dashboard)))
           (testing "while a card notification takes group recipients"
             (let [card (card-body card-id)
                   created (mt/user-http-request :crowberto :post 200 "notification" (with-group card))]
               (mt/user-http-request :crowberto :put 200 (format "notification/%d" (:id created))
                                     (assoc created :handlers [(group-handler group-id)]))
               (send! 200 (with-group card))))))))))

(deftest dashboard-notification-schedule-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id} {}]
      (do-with-dashboard!
       nil
       (fn [dashboard-id dashcards]
         (let [cron      (fn [s] {:type "notification-subscription/cron" :cron_schedule s :ui_display_type "cron/raw"})
               create!   (fn [body status subscriptions]
                           (mt/user-http-request :crowberto :post status "notification" (assoc body :subscriptions subscriptions)))
               dashboard (dashboard-body dashboard-id dashcards)
               card      (card-body card-id)]
           (testing "the schedules a dashboard subscription can have are accepted"
             (doseq [s ["0 0 * * * ?" "0 0 8 * * ?" "0 0 8 ? * 2" "0 0 8 1 * ?" "0 0 8 15 * ?" "0 0 8 L * ?"
                        "0 0 8 ? * 2#1" "0 0 8 ? * 2L"]]
               (testing s
                 (create! dashboard 200 [(cron s)]))))
           (testing "any other is a 400 for a dashboard, and fine for a card"
             (doseq [s ["0 0 8,9 * * ?" "0 */5 * * * ?" "0 0 8 ? * 2-6" "5 0 8 * * ?" "0 15 * * * ?"]]
               (testing s
                 (create! dashboard 400 [(cron s)])
                 (create! card 200 [(cron s)]))))
           (testing "exactly one cron subscription"
             (create! dashboard 400 [(cron "0 0 8 * * ?") (cron "0 0 9 * * ?")])
             (create! dashboard 400 [])
             (create! card 200 [(cron "0 0 8 * * ?") (cron "0 0 9 * * ?")]))
           (testing "PUT applies the same rule"
             (let [created (create! dashboard 200 [(cron "0 0 8 * * ?")])
                   put!    (fn [status s]
                             (mt/user-http-request :crowberto :put status (format "notification/%d" (:id created))
                                                   (assoc created :subscriptions [(cron s)])))]
               (put! 400 "0 0 8,9 * * ?")
               (put! 400 "0 15 * * * ?")
               (is (= "0 0 9 * * ?" (-> (put! 200 "0 0 9 * * ?") :subscriptions first :cron_schedule)))))
           (testing "POST /send applies the same rule"
             (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _] {:status :sent})]
               (mt/user-http-request :crowberto :post 400 "notification/send"
                                     (assoc dashboard :subscriptions [(cron "0 0 8,9 * * ?")]))
               (mt/user-http-request :crowberto :post 200 "notification/send"
                                     (assoc dashboard :subscriptions [(cron "0 0 8 * * ?")]))))))))))

(deftest dashboard-notification-dashboard-id-is-fixed-test
  (mt/with-model-cleanup [:model/Notification]
    (do-with-dashboard!
     nil
     (fn [dashboard-a dashcards-a]
       (mt/with-temp [:model/Dashboard {dashboard-b :id} {}]
         (let [created (mt/user-http-request :crowberto :post 200 "notification" (dashboard-body dashboard-a dashcards-a))
               url     (format "notification/%d" (:id created))]
           (testing "PUT that moves the notification to another dashboard is a 400"
             (mt/user-http-request :crowberto :put 400 url (assoc-in created [:payload :dashboard_id] dashboard-b))
             (is (= dashboard-a (-> (mt/user-http-request :crowberto :get 200 url) :payload :dashboard_id))))
           (testing "PUT with the same dashboard is fine"
             (mt/user-http-request :crowberto :put 200 url created))))))))

(deftest update-notification-payload-type-is-fixed-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id} {}
                   :model/PermissionsGroup {group-id :id} {}]
      (do-with-dashboard!
       nil
       (fn [dashboard-id dashcards]
         (let [dashboard (mt/user-http-request :crowberto :post 200 "notification" (dashboard-body dashboard-id dashcards))
               card      (mt/user-http-request :crowberto :post 200 "notification" (card-body card-id))
               url       #(format "notification/%d" (:id %))]
           (testing "a dashboard notification cannot be sent as a card one, to skip the dashboard rules"
             (mt/user-http-request :crowberto :put 400 (url dashboard)
                                   (-> dashboard
                                       (assoc :payload_type "notification/card" :payload {:card_id card-id})
                                       (assoc :handlers [(group-handler group-id)]))))
           (testing "a card notification cannot be sent as a dashboard one"
             (mt/user-http-request :crowberto :put 400 (url card)
                                   (assoc (dashboard-body dashboard-id dashcards) :payload_type "notification/dashboard")))
           (testing "the notifications are as they were"
             (is (= :notification/dashboard (keyword (:payload_type (mt/user-http-request :crowberto :get 200 (url dashboard))))))
             (is (= :notification/card (keyword (:payload_type (mt/user-http-request :crowberto :get 200 (url card)))))))
           (testing "an update that keeps the type is fine"
             (mt/user-http-request :crowberto :put 200 (url dashboard) dashboard)
             (mt/user-http-request :crowberto :put 200 (url card) card))))))))

(deftest update-notification-write-check-before-payload-type-check-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [theirs (mt/user-http-request :crowberto :post 200 "notification" (card-body card-id))
            mine   (mt/user-http-request :rasta :post 200 "notification" (card-body card-id))
            url    #(format "notification/%d" (:id %))
            retype #(assoc % :payload_type "notification/system-event")]
        (testing "a user who can't write the notification gets a 403, whether or not the payload type changes"
          (mt/user-http-request :rasta :put 403 (url theirs) (retype theirs))
          (mt/user-http-request :rasta :put 403 (url theirs) theirs)
          (is (= :notification/card
                 (keyword (:payload_type (mt/user-http-request :crowberto :get 200 (url theirs)))))))
        (testing "the creator still gets the 400 for a changed payload type, and can update otherwise"
          (mt/user-http-request :rasta :put 400 (url mine) (retype mine))
          (mt/user-http-request :rasta :put 200 (url mine) mine))))))

(deftest send-dashboard-notification-api-test
  (notification.tu/with-channel-fixtures [:channel/email :channel/slack]
    (let [handlers [{:channel_type "channel/email"
                     :recipients   [{:type "notification-recipient/user" :user_id (mt/user->id :crowberto)}]}
                    {:channel_type "channel/slack"
                     :recipients   [{:type "notification-recipient/raw-value" :details {:value "#general"}}]}]
          expected {:channel/email [{:subject    "Dashboard notification test dashboard"
                                     :recipients ["crowberto@metabase.com"]}]
                    :channel/slack [{:channel "#general"
                                     :blocks  (mt/malli=? some?)}]}]
      (testing "POST /api/notification/:id/send sends a stored dashboard notification"
        (notification.tu/with-dashboard-notification
          [notification {:subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 8 * * ?"}]
                         :handlers      [{:channel_type :channel/email
                                          :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}
                                         {:channel_type :channel/slack
                                          :recipients   [{:type :notification-recipient/raw-value :details {:value "#general"}}]}]}]
          (is (=? expected
                  (notification.tu/with-captured-channel-send!
                    (mt/user-http-request :crowberto :post 200 (format "notification/%d/send" (:id notification))))))))
      ;; an unsaved notification is hydrated at send time like a stored one, so user recipients work too (see
      ;; send-unsaved-dashboard-notification-emails-user-recipients-test); this case sends to a raw email
      (testing "POST /api/notification/send sends an unsaved dashboard notification"
        (do-with-dashboard!
         nil
         (fn [dashboard-id dashcards]
           (let [handlers (assoc-in handlers [0 :recipients]
                                    [{:type "notification-recipient/raw-value" :details {:value "someone@example.com"}}])
                 captured (notification.tu/with-captured-channel-send!
                            (mt/user-http-request :crowberto :post 200 "notification/send"
                                                  (assoc (dashboard-body dashboard-id dashcards) :handlers handlers)))]
             (is (=? {:channel/email [{:recipients ["someone@example.com"]}]
                      :channel/slack [{:channel "#general" :blocks (mt/malli=? [:sequential {:min 3} :map])}]}
                     captured)))))))))

(deftest send-archived-dashboard-notification-api-test
  (testing "POST /api/notification/:id/send skips a stored dashboard notification whose dashboard is archived"
    (notification.tu/with-notification-testing-setup!
      (notification.tu/with-dashboard-notification
        [notification {:handlers [{:channel_type :channel/email
                                   :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}]
        (let [dashboard-id      (-> notification :payload :dashboard_id)
              executions        (atom 0)
              execute-dashboard (mt/original-fn #'notification.execute/execute-dashboard)
              send!             (fn []
                                  (let [result (volatile! nil)
                                        sent   (notification.tu/with-captured-channel-send!
                                                 (vreset! result (mt/user-http-request :crowberto :post 200
                                                                                       (format "notification/%d/send" (:id notification)))))]
                                    {:result @result :sent sent}))]
          (mt/with-dynamic-fn-redefs [notification.execute/execute-dashboard
                                      (fn [& args] (swap! executions inc) (apply execute-dashboard args))]
            (t2/update! :model/Dashboard :id dashboard-id {:archived true})
            (let [{:keys [result sent]} (send!)]
              (is (zero? @executions))
              (is (empty? sent))
              (is (= {:status "skipped" :skip_reason "Archived"} result)))
            (testing "control: once restored, it runs and sends"
              (t2/update! :model/Dashboard :id dashboard-id {:archived false})
              (reset! executions 0)
              (let [{:keys [result sent]} (send!)]
                (is (= 1 @executions))
                (is (=? {:channel/email [{:recipients ["crowberto@metabase.com"]}]} sent))
                (is (= {:status "sent"} result))))))))))

(deftest send-unsaved-archived-dashboard-notification-api-test
  (testing "POST /api/notification/send skips an unsaved dashboard notification whose dashboard is archived"
    (notification.tu/with-notification-testing-setup!
      (do-with-dashboard!
       nil
       (fn [dashboard-id dashcards]
         (let [executions        (atom 0)
               execute-dashboard (mt/original-fn #'notification.execute/execute-dashboard)
               send!             (fn []
                                   (let [result (volatile! nil)
                                         sent   (notification.tu/with-captured-channel-send!
                                                  (vreset! result (mt/user-http-request :crowberto :post 200 "notification/send"
                                                                                        (dashboard-body dashboard-id dashcards))))]
                                     {:result @result :sent sent}))]
           (mt/with-dynamic-fn-redefs [notification.execute/execute-dashboard
                                       (fn [& args] (swap! executions inc) (apply execute-dashboard args))]
             (t2/update! :model/Dashboard :id dashboard-id {:archived true})
             (let [{:keys [result sent]} (send!)]
               (is (zero? @executions))
               (is (empty? sent))
               (is (= {:status "skipped" :skip_reason "Archived"} result)))
             (testing "control: once restored, it runs and sends"
               (t2/update! :model/Dashboard :id dashboard-id {:archived false})
               (reset! executions 0)
               (let [{:keys [result sent]} (send!)]
                 (is (= 1 @executions))
                 (is (=? {:channel/email [{:recipients ["crowberto@metabase.com"]}]} sent))
                 (is (= {:status "sent"} result)))))))))))

(deftest send-unsaved-dashboard-notification-external-unsubscribe-link-test
  (let [email "external@example.com"]
    (notification.tu/with-dashboard-notification
      [saved {:handlers [{:channel_type :channel/email
                          :recipients   [{:type    :notification-recipient/raw-value
                                          :details {:value email}}]}]}]
      (let [handler-id (-> saved :handlers first :id)]
        (notification.tu/with-channel-fixtures [:channel/email]
          (testing "A draft cannot sign an unsubscribe link for another user's subscription"
            (let [messages  (notification.tu/with-captured-channel-send!
                              (mt/user-http-request :rasta :post 200 "notification/send"
                                                    {:payload_type  :notification/dashboard
                                                     :payload       {:dashboard_id (-> saved :payload :dashboard_id)}
                                                     :subscriptions [{:type          :notification-subscription/cron
                                                                      :cron_schedule "0 0 8 * * ?"}]
                                                     :handlers      [{:id           handler-id
                                                                      :channel_type :channel/email
                                                                      :recipients   [{:type    :notification-recipient/raw-value
                                                                                      :details {:value email}
                                                                                      :notification_handler_id handler-id}]}]}))
                  [message] (:channel/email messages)
                  content   (-> message :message first :content)]
              (is (= [email] (:recipients message)))
              (is (not (str/includes? content "Unsubscribe")))
              (is (not (str/includes? content "notification-handler-id")))))
          (testing "Sending the saved subscription still includes its unsubscribe link"
            (let [messages  (notification.tu/with-captured-channel-send!
                              (mt/user-http-request :crowberto :post 200
                                                    (format "notification/%d/send" (:id saved))))
                  [message] (:channel/email messages)]
              (is (= [email] (:recipients message)))
              ;; the email template escapes the link's `=` as `&#x3D;`
              (is (str/includes? (-> message :message first :content)
                                 (str "notification-handler-id&#x3D;" handler-id))))))))))

(deftest dashboard-notification-permissions-test
  (mt/with-model-cleanup [:model/Notification]
    (let [rasta-coll-id    (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :rasta))
          crowberto-coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :crowberto))]
      (mt/with-premium-features #{}
        (do-with-dashboard!
         rasta-coll-id
         (fn [dashboard-id [dc-1 dc-2 :as dashcards]]
           (let [create!   (fn [user status dashcards]
                             (mt/user-http-request user :post status "notification" (dashboard-body dashboard-id dashcards)))
                 move-card (fn [{:keys [card_id]} coll-id] (t2/update! :model/Card :id card_id {:collection_id coll-id}))]
             (testing "create"
               (testing "an admin can"
                 (create! :crowberto 200 dashcards))
               (testing "a user who reads the dashboard and its cards can"
                 (create! :rasta 200 dashcards))
               (testing "a user who cannot read the dashboard cannot"
                 (create! :lucky 403 dashcards))
               (testing "a user who reads the dashboard but not a Card of its dashcards cannot"
                 (try
                   (move-card dc-2 crowberto-coll-id)
                   (create! :rasta 403 dashcards)
                   (create! :rasta 200 [dc-1])
                   (finally (move-card dc-2 rasta-coll-id)))))
             (testing "update"
               (let [created  (create! :rasta 200 dashcards)
                     update!  (fn [user status dashcards]
                                (mt/user-http-request user :put status (format "notification/%d" (:id created))
                                                      (-> created
                                                          (dissoc :creator_id)
                                                          (assoc-in [:payload :dashboard_subscription_dashcards] dashcards))))]
                 (testing "the creator and an admin can"
                   (update! :rasta 200 dashcards)
                   (update! :crowberto 200 dashcards))
                 (testing "another user cannot"
                   (update! :lucky 403 dashcards))
                 (testing "the creator cannot once they cannot read the dashboard"
                   (try
                     (t2/update! :model/Dashboard :id dashboard-id {:collection_id crowberto-coll-id})
                     (update! :rasta 403 dashcards)
                     (finally (t2/update! :model/Dashboard :id dashboard-id {:collection_id rasta-coll-id}))))
                 (testing "only the dashcards that change are checked for card access"
                   (try
                     (move-card dc-2 crowberto-coll-id)
                     (testing "keeping a dashcard on a Card they can no longer read is fine"
                       (update! :rasta 200 dashcards))
                     (testing "dropping it is fine"
                       (update! :rasta 200 [dc-1]))
                     (testing "adding it back is not"
                       (update! :rasta 403 dashcards))
                     (finally (move-card dc-2 rasta-coll-id))))))))))))
  (mt/when-ee-evailable
   (testing "download permission on an attached dashcard"
     (mt/with-premium-features #{:advanced-permissions}
       (mt/with-user-in-groups [group {:name "dashboard notification download"}
                                user  [group]]
         (mt/with-temp [:model/Database {db-id :id} {:engine :h2}
                        :model/Table {table-id :id} {:db_id db-id}
                        :model/Collection {coll-id :id} {}
                        :model/Dashboard {dashboard-id :id} {:collection_id coll-id}
                        :model/Card {card-id :id} {:collection_id coll-id
                                                   :dataset_query {:database db-id :type :query :query {:source-table table-id}}}
                        :model/DashboardCard {dc-id :id} {:dashboard_id dashboard-id :card_id card-id}]
           (perms/grant-permissions! group (perms/collection-read-path coll-id))
           (perms/set-database-permission! group db-id :perms/view-data :unrestricted)
           (perms/set-table-permission! group table-id :perms/create-queries :query-builder)
           (perms/set-table-permission! group table-id :perms/download-results :no)
           (perms/set-table-permission! (perms/all-users-group) table-id :perms/download-results :no)
           (let [dashcard {:card_id card-id :dashboard_card_id dc-id}
                 create!  (fn [status dashcard]
                            (mt/user-http-request user :post status "notification" (dashboard-body dashboard-id [dashcard])))]
             (testing "a CSV or XLSX attachment is refused"
               (create! 403 (assoc dashcard :include_csv true))
               (create! 403 (assoc dashcard :include_xls true)))
             (testing "no attachment is fine"
               (let [created (create! 200 dashcard)
                     url     (format "notification/%d" (:id created))]
                 (testing "and so is an update that adds none"
                   (mt/user-http-request user :put 200 url (dissoc created :creator_id)))
                 (testing "but an update that adds one is refused"
                   (mt/user-http-request user :put 403 url
                                         (-> created (dissoc :creator_id)
                                             (update-in [:payload :dashboard_subscription_dashcards] (fn [[dc]] [(assoc dc :include_csv true)])))))))
             (testing "with download permission it is allowed"
               (perms/set-table-permission! group table-id :perms/download-results :one-million-rows)
               (perms/set-table-permission! (perms/all-users-group) table-id :perms/download-results :one-million-rows)
               (create! 200 (assoc dashcard :include_csv true))))))))))

(deftest get-dashboard-notification-strips-unreadable-payload-test
  (let [coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :crowberto))]
    (notification.tu/with-dashboard-notification
      [notification {:dashboard    {:collection_id coll-id}
                     :card         {:collection_id coll-id}
                     :notification {:creator_id (mt/user->id :crowberto)}
                     :handlers     [{:channel_type :channel/email
                                     :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}]
      (let [url (format "notification/%d" (:id notification))]
        (testing "a recipient without read access to the dashboard gets no dashcards and no recipients"
          (let [got (mt/user-http-request :rasta :get 200 url)]
            (is (not (contains? (:payload got) :dashboard_subscription_dashcards)))
            (is (every? #(not (contains? % :recipients)) (:handlers got)))))
        (testing "an admin gets them"
          (let [got (mt/user-http-request :crowberto :get 200 url)]
            (is (seq (-> got :payload :dashboard_subscription_dashcards)))
            (is (seq (mapcat :recipients (:handlers got))))))))))

;;; ------------------------------------- dashboard notification audit and emails ---------------------------------------

(defn- audit-rows
  "The audit rows of the Notification `id`, oldest first, as `[topic model details]`."
  [id]
  (mapv (juxt :topic :model :details)
        (t2/select [:model/AuditLog :topic :model :details] :model "Notification" :model_id id {:order-by [[:id :asc]]})))

(deftest dashboard-notification-audit-test
  (when config/ee-available?
    (mt/with-premium-features #{:audit-app :dashboard-subscription-filters}
      (mt/with-model-cleanup [:model/Notification :model/AuditLog]
        (do-with-dashboard!
         nil
         (fn [dashboard-id dashcards]
           (t2/update! :model/Dashboard :id dashboard-id {:parameters [{:id "p1" :type :category :name "P1" :slug "p1"}]})
           (let [params  [{:id "p1" :type "category" :value "x"}]
                 created (mt/user-http-request :crowberto :post 200 "notification"
                                               (assoc-in (dashboard-body dashboard-id dashcards)
                                                         [:payload :parameters] params))
                 id      (:id created)
                 url     (format "notification/%d" id)
                 put!    (fn [f] (mt/user-http-request :crowberto :put 200 url
                                                       (f (-> created (update :subscriptions vec) (update :handlers vec)))))]
             (testing "POST records one subscription-create row of the Notification"
               (is (=? [[:subscription-create "Notification" {:id           id
                                                              :payload_type "notification/dashboard"
                                                              :dashboard_id dashboard-id
                                                              :parameters   [{:id "p1" :value "x"}]}]]
                       (audit-rows id))))
             (testing "PUT of the recipients and schedule records subscription-update with :previous and :new"
               (put! #(-> %
                          (assoc-in [:subscriptions 0 :cron_schedule] "0 0 9 * * ?")
                          (assoc-in [:handlers 0 :recipients]
                                    [{:type "notification-recipient/user" :user_id (mt/user->id :rasta)}])))
               (is (=? [[:subscription-create "Notification" map?]
                        [:subscription-update "Notification" {:previous map? :new map?}]]
                       (audit-rows id))))
             (testing "archiving is a subscription-update"
               (put! #(assoc % :active false))
               (is (=? [[:subscription-create "Notification" map?]
                        [:subscription-update "Notification" map?]
                        [:subscription-update "Notification" {:previous {:active true} :new {:active false}}]]
                       (audit-rows id))))
             (testing "self-unsubscribe still records one notification-unsubscribe row with the notification id"
               (mt/user-http-request :crowberto :post 204 (format "notification/%d/unsubscribe" id))
               (is (= [:notification-unsubscribe "Notification"]
                      (take 2 (last (audit-rows id)))))))))))))

(deftest card-notification-audit-test
  (when config/ee-available?
    (mt/with-premium-features #{:audit-app}
      (mt/with-model-cleanup [:model/Notification :model/AuditLog]
        (mt/with-temp [:model/Card {card-id :id} {}]
          (let [created (mt/user-http-request :crowberto :post 200 "notification" (card-body card-id))
                id      (:id created)]
            (mt/user-http-request :crowberto :put 200 (format "notification/%d" id) (assoc created :active false))
            (testing "card notifications keep the notification-* topics"
              (is (= [:notification-create :notification-update]
                     (map first (audit-rows id)))))))))))

(defn- max-audit-id []
  (or (:id (t2/query-one {:select [[[:max :id] :id]] :from [(t2/table-name :model/AuditLog)]})) 0))

(defn- audit-topics-since
  "The audit rows written after the row with id `before`, oldest first, as `[topic model model_id]`."
  [before]
  (mapv (juxt :topic :model :model_id)
        (t2/select [:model/AuditLog :topic :model :model_id] :id [:> before] {:order-by [[:id :asc]]})))

(deftest dashboard-writes-record-no-subscription-update-test
  (when config/ee-available?
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/Collection {collection-id :id} {}
                     :model/Card       {new-card-id :id}   {}]
        (notification.tu/with-dashboard-notification
          [notification {:handlers [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
          (let [dashboard-id (-> notification :payload :dashboard_id)
                url          (str "dashboard/" dashboard-id)
                before       (max-audit-id)]
            (mt/user-http-request :crowberto :put 200 url {:name "Renamed"})
            (mt/user-http-request :crowberto :put 200 url {:collection_id collection-id})
            (mt/user-http-request :crowberto :put 200 url
                                  {:dashcards (conj (t2/select-fn-vec #(select-keys % [:id :card_id :row :col :size_x :size_y])
                                                                      :model/DashboardCard :dashboard_id dashboard-id)
                                                    {:id -1 :card_id new-card-id :row 8 :col 0 :size_x 4 :size_y 4})})
            (testing "the new dashcard is synced into the notification"
              (is (= 2 (t2/count :model/NotificationDashboardCard
                                 :notification_dashboard_id (:payload_id notification)))))
            (testing "the dashboard is the only thing recorded as updated"
              (is (= [] (filter (comp #{:subscription-update :notification-update} first)
                                (audit-topics-since before)))))))))))

(deftest deactivating-a-recipient-records-only-user-deactivated-test
  (when config/ee-available?
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/User {user-id :id} {}]
        (notification.tu/with-dashboard-notification
          [_notification {:handlers [(notification.tu/email-handler [(mt/user->id :rasta) user-id])]}]
          (let [before (max-audit-id)]
            (mt/user-http-request :crowberto :delete 200 (str "user/" user-id))
            (testing "the recipient is kept"
              (is (t2/exists? :model/NotificationRecipient :user_id user-id)))
            (is (= [[:user-deactivated "User" user-id]] (audit-topics-since before)))))))))

(deftest deleting-dashboard-with-notification-audit-test
  (when config/ee-available?
    (mt/with-premium-features #{:audit-app}
      (notification.tu/with-dashboard-notification
        [notification {:handlers [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
        (let [dashboard-id (-> notification :payload :dashboard_id)
              before       (max-audit-id)]
          (mt/user-http-request :crowberto :delete 204 (str "dashboard/" dashboard-id))
          (testing "the notification is deleted with the dashboard"
            (is (not (t2/exists? :model/Notification :id (:id notification)))))
          (testing "only the deletion of the dashboard is recorded"
            (is (= [[:dashboard-delete "Dashboard" dashboard-id]] (audit-topics-since before)))))))))

(deftest dashboard-notification-sends-no-recipient-emails-test
  (notification.tu/with-channel-fixtures [:channel/email]
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (do-with-dashboard!
         nil
         (fn [dashboard-id dashcards]
           (doseq [[kind body unsubscribable?]
                   [[:dashboard (dashboard-body dashboard-id dashcards) false]
                    [:card (card-body card-id) true]]
                   :let [body (update-in body [:handlers 0 :recipients] conj
                                         {:type "notification-recipient/user" :user_id (mt/user->id :rasta)})]]
             (let [emails (atom [])
                   run!   (fn [thunk]
                            (swap! emails into (notification.tu/with-mock-inbox-email!
                                                 (with-send-messages-sync! (thunk)))))
                   created (atom nil)
                   url     #(format "notification/%d" (:id @created))]
               (run! #(reset! created (mt/user-http-request :crowberto :post 200 "notification" body)))
               (testing (str kind " create (the alert confirmation and the recipient email go to card alerts only)")
                 (is (= (if (= kind :card) 2 0) (count @emails))))
               (reset! emails [])
               (run! #(mt/user-http-request :crowberto :put 200 (url)
                                            (assoc-in (update @created :handlers vec) [:handlers 0 :recipients]
                                                      [{:type "notification-recipient/user" :user_id (mt/user->id :rasta)}
                                                       {:type "notification-recipient/user" :user_id (mt/user->id :lucky)}])))
               (testing (str kind " recipients added and removed")
                 (is (= (if (= kind :card) 2 0) (count @emails))))
               (reset! emails [])
               (run! #(mt/user-http-request :crowberto :put 200 (url) (assoc @created :active false)))
               (run! #(mt/user-http-request :crowberto :put 200 (url) (assoc @created :active true)))
               (testing (str kind " active flip")
                 (is (= (if (= kind :card) 2 0) (count @emails))))
               (reset! emails [])
               (run! #(mt/user-http-request :crowberto :post 204 (format "notification/%d/unsubscribe" (:id @created))))
               (testing (str kind " self-unsubscribe")
                 (is (= (if unsubscribable? 1 0) (count @emails))))))))))))

(deftest dashboard-subscription-dashcards-test
  (testing "a dashboard's dashcards become one subscription row per dashcard with a card, in the order given"
    (mt/with-temp [:model/Dashboard     {dash-id :id}  {}
                   :model/Card          {card-a :id}   {}
                   :model/Card          {card-b :id}   {}
                   :model/DashboardCard {second-a :id} {:dashboard_id dash-id :card_id card-a :row 2}
                   :model/DashboardCard _              {:dashboard_id dash-id :card_id nil :row 1
                                                        :visualization_settings {:virtual_card {:display "text"}
                                                                                 :text         "hello"}}
                   :model/DashboardCard {b :id}        {:dashboard_id dash-id :card_id card-b :row 3}
                   :model/DashboardCard {first-a :id}  {:dashboard_id dash-id :card_id card-a :row 0}]
      (let [dashcards (t2/select :model/DashboardCard :dashboard_id dash-id {:order-by [[:row :asc]]})]
        (is (= [{:card_id card-a :dashboard_card_id first-a  :include_csv false :include_xls false}
                {:card_id card-a :dashboard_card_id second-a :include_csv false :include_xls false}
                {:card_id card-b :dashboard_card_id b        :include_csv false :include_xls false}]
               (notification.api/dashboard-subscription-dashcards dashcards)))))))

;;; ---------------------------------------------- payload.dashboard -----------------------------------------------

(defn- rasta-recipient-handler []
  {:channel_type :channel/email
   :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]})

(deftest dashboard-notification-payload-dashboard-test
  (testing "GET /api/notification and GET /api/notification/:id add the dashboard's id, name and archived flag"
    (notification.tu/with-dashboard-notification
      [live {:dashboard {:name "Live dashboard"}
             :handlers  [(rasta-recipient-handler)]}]
      (notification.tu/with-dashboard-notification
        [archived {:dashboard {:name "Archived dashboard" :archived true}
                   :handlers  [(rasta-recipient-handler)]}]
        (notification.tu/with-card-notification
          [card-notification {:handlers [(rasta-recipient-handler)]}]
          (let [live-dashboard     {:id       (-> live :payload :dashboard_id)
                                    :name     "Live dashboard"
                                    :archived false}
                archived-dashboard {:id       (-> archived :payload :dashboard_id)
                                    :name     "Archived dashboard"
                                    :archived true}
                listed             (fn [user]
                                     (m/index-by :id (mt/user-http-request user :get 200 "notification"
                                                                           :recipient_id (mt/user->id :rasta))))
                fetched            (fn [user notification]
                                     (mt/user-http-request user :get 200 (format "notification/%d" (:id notification))))]
            (doseq [user [:crowberto :rasta]]
              (testing (str user)
                (let [by-id (listed user)]
                  (testing "list"
                    (is (= live-dashboard (-> (by-id (:id live)) :payload :dashboard)))
                    (is (= archived-dashboard (-> (by-id (:id archived)) :payload :dashboard))))
                  (testing "GET /:id"
                    (is (= live-dashboard (-> (fetched user live) :payload :dashboard)))
                    (is (= archived-dashboard (-> (fetched user archived) :payload :dashboard))))
                  (testing "a card notification has no payload.dashboard"
                    (is (contains? by-id (:id card-notification)))
                    (is (not (contains? (:payload (by-id (:id card-notification))) :dashboard)))
                    (is (not (contains? (:payload (fetched user card-notification)) :dashboard)))))))))))))

(deftest dashboard-notification-payload-dashboard-without-dashboard-access-test
  (testing "a recipient who cannot read the dashboard still sees its id, name and archived flag, and nothing else"
    (let [coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :crowberto))]
      (notification.tu/with-dashboard-notification
        [notification {:dashboard {:name "Private dashboard" :collection_id coll-id}
                       :card      {:collection_id coll-id}
                       :handlers  [(rasta-recipient-handler)]}]
        (let [dashboard-id (-> notification :payload :dashboard_id)
              expected     {:id dashboard-id :name "Private dashboard" :archived false}]
          (is (empty? (mt/with-current-user (mt/user->id :rasta)
                        (mi/readable [(t2/select-one :model/Dashboard :id dashboard-id)]))))
          (testing "GET /:id"
            (is (= expected (-> (mt/user-http-request :rasta :get 200 (format "notification/%d" (:id notification)))
                                :payload :dashboard))))
          (testing "list"
            (is (= expected (->> (mt/user-http-request :rasta :get 200 "notification"
                                                       :recipient_id (mt/user->id :rasta))
                                 (m/find-first #(= (:id notification) (:id %)))
                                 :payload :dashboard)))))))))

(deftest assoc-payload-dashboards-statement-count-test
  (testing "the Dashboards of any number of dashboard notifications are read in one statement"
    (notification.tu/with-dashboard-notification
      [a {:dashboard {:name "A"}}]
      (notification.tu/with-dashboard-notification
        [b {:dashboard {:name "B"}}]
        (notification.tu/with-dashboard-notification
          [c {:dashboard {:name "C"}}]
          (notification.tu/with-card-notification
            [card-notification {}]
            (let [notifications (models.notification/hydrate-notification
                                 (t2/select :model/Notification :id [:in (map :id [a b c card-notification])]))
                  calls         (fn [notifications]
                                  (t2/with-call-count [call-count]
                                    (models.notification/assoc-payload-dashboards notifications [:id :name])
                                    (call-count)))]
              (is (= 1 (calls notifications)))
              (is (= #{"A" "B" "C"}
                     (into #{} (keep (comp :name :dashboard :payload))
                           (models.notification/assoc-payload-dashboards notifications [:id :name]))))
              (testing "and none without dashboard notifications"
                (is (= 0 (calls (filter #(= :notification/card (:payload_type %)) notifications))))))))))))

(deftest dashboard-notification-shape-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Channel         {http-channel-id :id} {:type    :channel/http
                                                                 :details {:url "https://metabase.com/testhttp" :auth-method "none"}}
                   :model/ChannelTemplate {template-id :id}     notification.tu/channel-template-email-with-handlebars-body]
      (do-with-dashboard!
       nil
       (fn [dashboard-id dashcards]
         (let [dashboard   (dashboard-body dashboard-id dashcards)
               email       (first (:handlers dashboard))
               with-handler (fn [handler] (assoc dashboard :handlers [(merge email handler)]))
               bad-bodies  {"an http handler"       (assoc dashboard :handlers [{:channel_type "channel/http" :channel_id http-channel-id}])
                            "a template recipient"  (update-in dashboard [:handlers 0 :recipients] conj
                                                               {:type "notification-recipient/template" :details {:pattern "{{x}}"}})
                            "a template_id"         (with-handler {:template_id template-id})
                            "an inline template"    (with-handler {:template (-> notification.tu/channel-template-email-with-handlebars-body
                                                                                 (update :channel_type u/qualified-name)
                                                                                 (update-in [:details :type] u/qualified-name))})
                            "a system-event subscription"
                            (update dashboard :subscriptions conj {:type "notification-subscription/system-event" :event_name "event/user-invited"})}
               send!       (fn [status body]
                             (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _] {:status :sent})]
                               (mt/user-http-request :crowberto :post status "notification/send" body)))
               created     (mt/user-http-request :crowberto :post 200 "notification" dashboard)]
           (doseq [[desc body] bad-bodies]
             (testing desc
               (testing "POST"
                 (mt/user-http-request :crowberto :post 400 "notification" body))
               (testing "PUT"
                 (mt/user-http-request :crowberto :put 400 (format "notification/%d" (:id created))
                                       (merge created (select-keys body [:handlers :subscriptions]))))
               (testing "POST /send"
                 (send! 400 body))))
           (testing "the notification is as it was"
             (is (= 1 (count (:handlers (mt/user-http-request :crowberto :get 200 (format "notification/%d" (:id created))))))))
           (testing "a dashboard notification that keeps to the options is fine"
             (send! 200 dashboard))))))))

(deftest handler-channel-and-recipient-shape-test
  (notification.tu/with-channel-fixtures [:channel/slack]
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Channel {http-channel-id :id} {:type    :channel/http
                                                           :details {:url "https://metabase.com/testhttp" :auth-method "none"}}
                     :model/Card    {card-id :id}         {}]
        (do-with-dashboard!
         nil
         (fn [dashboard-id dashcards]
           (doseq [[kind base] {:card (card-body card-id) :dashboard (dashboard-body dashboard-id dashcards)}]
             (testing kind
               (let [email      (first (:handlers base))
                     slack      {:channel_type "channel/slack"
                                 :recipients   [{:type "notification-recipient/raw-value" :details {:value "#general"}}]}
                     with-email (fn [handler] (assoc base :handlers [(merge email handler)]))
                     with-slack (fn [handler] (assoc base :handlers [(merge slack handler)]))
                     recipient  (fn [r] (update-in base [:handlers 0 :recipients] conj r))
                     bad-bodies {"an email handler naming an http channel" (with-email {:channel_id http-channel-id})
                                 "a slack handler naming an http channel"  (with-slack {:channel_id http-channel-id})
                                 "an email handler with an inline http channel"
                                 (with-email {:channel {:type "channel/http" :name "x" :active true
                                                        :details {:url "https://metabase.com/x" :auth-method "none"}}})
                                 "a channel that does not exist"           (with-email {:channel_id Integer/MAX_VALUE})
                                 "a slack channel on an email handler"
                                 (recipient {:type "notification-recipient/raw-value" :details {:value "#general" :channel_id "C123"}})
                                 "a raw value that is not an email on an email handler"
                                 (recipient {:type "notification-recipient/raw-value" :details {:value "not-an-email"}})
                                 "a user on a slack handler"
                                 (with-slack {:recipients [{:type "notification-recipient/user" :user_id (mt/user->id :rasta)}]})
                                 "a blank raw value on a slack handler"
                                 (with-slack {:recipients [{:type "notification-recipient/raw-value" :details {:value " "}}]})}
                     created    (mt/user-http-request :crowberto :post 200 "notification" base)
                     url        (format "notification/%d" (:id created))]
                 (doseq [[desc body] bad-bodies]
                   (testing desc
                     (testing "POST"
                       (mt/user-http-request :crowberto :post 400 "notification" body))
                     (testing "PUT"
                       (mt/user-http-request :crowberto :put 400 url (merge created (select-keys body [:handlers]))))
                     (testing "POST /send sends nothing"
                       (is (empty? (notification.tu/with-captured-channel-send!
                                     (mt/user-http-request :crowberto :post 400 "notification/send" body)))))))
                 (testing "the notification is as it was"
                   (is (=? {:handlers [{:channel_type "channel/email" :channel_id nil}]}
                           (mt/user-http-request :crowberto :get 200 url))))
                 (testing "handlers that keep to their channel type are fine"
                   (mt/user-http-request :crowberto :put 200 url
                                         (assoc created :handlers [email slack]))))))))))))

(deftest update-keeps-stored-recipient-of-the-wrong-kind-test
  (testing "a PUT that echoes a stored recipient its handler would not take as new still saves"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [created (mt/user-http-request :crowberto :post 200 "notification" (card-body card-id))
              url     (format "notification/%d" (:id created))]
          (notification.tu/without-proof (t2/insert! :model/NotificationRecipient {:notification_handler_id (-> created :handlers first :id)
                                                                                   :type                    :notification-recipient/raw-value
                                                                                   :details                 {:value "not-an-email"}}))
          (let [stored (mt/user-http-request :crowberto :get 200 url)]
            (is (= #{"not-an-email"} (into #{} (keep (comp :value :details)) (-> stored :handlers first :recipients))))
            (mt/user-http-request :crowberto :put 200 url stored)
            (is (= 2 (count (-> (mt/user-http-request :crowberto :get 200 url) :handlers first :recipients))))))))))

(deftest notification-recipients-are-deduplicated-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id} {}]
      (do-with-dashboard!
       nil
       (fn [dashboard-id dashcards]
         (doseq [[kind base] {:card (card-body card-id) :dashboard (dashboard-body dashboard-id dashcards)}]
           (testing kind
             (let [raw        {:type "notification-recipient/raw-value" :details {:value "dup@metabase.com"}}
                   user       {:type "notification-recipient/user" :user_id (mt/user->id :rasta)}
                   recipients (fn [notification]
                                (frequencies (map #(or (-> % :details :value) (:user_id %))
                                                  (-> notification :handlers first :recipients))))
                   expected   {(mt/user->id :crowberto) 1 "dup@metabase.com" 1 (mt/user->id :rasta) 1}
                   created    (mt/user-http-request :crowberto :post 200 "notification"
                                                    (update-in base [:handlers 0 :recipients] into [raw user raw user raw]))
                   url        (format "notification/%d" (:id created))
                   get!       #(mt/user-http-request :crowberto :get 200 url)]
               (testing "POST stores each recipient once"
                 (is (= expected (recipients (get!)))))
               (testing "PUT that adds copies stores each recipient once"
                 (mt/user-http-request :crowberto :put 200 url
                                       (-> created (update :handlers vec) (update-in [:handlers 0 :recipients] into [raw raw user])))
                 (is (= expected (recipients (get!)))))
               (testing "PUT echoing a stored duplicate removes it"
                 (notification.tu/without-proof (t2/insert! :model/NotificationRecipient {:notification_handler_id (-> created :handlers first :id)
                                                                                          :type                    :notification-recipient/raw-value
                                                                                          :details                 {:value "dup@metabase.com"}}))
                 (is (= 2 (get (recipients (get!)) "dup@metabase.com")))
                 (mt/user-http-request :crowberto :put 200 url (get!))
                 (is (= expected (recipients (get!)))))))))))))

(deftest update-dashboard-notification-with-null-options-test
  (testing "PUT with a null skip_if_empty or parameters stores them as POST does"
    (mt/with-model-cleanup [:model/Notification]
      (do-with-dashboard!
       nil
       (fn [dashboard-id dashcards]
         (let [created (mt/user-http-request :crowberto :post 200 "notification"
                                             (-> (dashboard-body dashboard-id dashcards)
                                                 (assoc-in [:payload :skip_if_empty] true)))
               url     (format "notification/%d" (:id created))]
           (mt/user-http-request :crowberto :put 200 url (assoc-in created [:payload :skip_if_empty] nil))
           (is (false? (-> (mt/user-http-request :crowberto :get 200 url) :payload :skip_if_empty)))
           (mt/user-http-request :crowberto :put 200 url (assoc-in created [:payload :parameters] nil))
           (is (= [] (-> (mt/user-http-request :crowberto :get 200 url) :payload :parameters)))))))))

(deftest card-notification-system-event-subscription-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [body (update (card-body card-id) :subscriptions conj
                         {:type "notification-subscription/system-event" :event_name "event/user-invited"})]
        (testing "a card notification cannot have a system-event subscription"
          (mt/user-http-request :crowberto :post 400 "notification" body)
          (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _] {:status :sent})]
            (mt/user-http-request :crowberto :post 400 "notification/send" body))
          (let [created (mt/user-http-request :crowberto :post 200 "notification" (card-body card-id))]
            (mt/user-http-request :crowberto :put 400 (format "notification/%d" (:id created))
                                  (assoc created :subscriptions (:subscriptions body)))))))))

(deftest testing-and-system-event-notifications-are-superuser-only-test
  (mt/with-model-cleanup [:model/Notification]
    (let [bodies {"notification/testing"      {:payload_type "notification/testing" :payload {} :subscriptions [] :handlers []}
                  "notification/system-event" {:payload_type  "notification/system-event"
                                               :payload       {}
                                               :subscriptions [{:type "notification-subscription/system-event" :event_name "event/user-invited"}]
                                               :handlers      []}}]
      (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _] {:status :sent})]
        (doseq [[payload-type body] bodies]
          (testing payload-type
            (testing "a non-superuser is refused"
              (mt/user-http-request :rasta :post 403 "notification/send" body)
              (mt/user-http-request :rasta :post 403 "notification" body))
            (testing "a superuser sends"
              (mt/user-http-request :crowberto :post 200 "notification/send" body))))))))

(deftest update-notification-keeps-disable-links-test
  (mt/with-model-cleanup [:model/Notification]
    (mt/with-temp [:model/Card {card-id :id} {}]
      (do-with-dashboard!
       nil
       (fn [dashboard-id dashcards]
         (doseq [[kind body] {:card (card-body card-id) :dashboard (dashboard-body dashboard-id dashcards)}]
           (testing kind
             (let [created (mt/user-http-request :crowberto :post 200 "notification"
                                                 {:request-options {:headers {"x-metabase-client" "embedding-sdk-react"}}}
                                                 body)
                   url     (format "notification/%d" (:id created))
                   stored  #(-> (mt/user-http-request :crowberto :get 200 url) :payload :disable_links)]
               (is (true? (stored)))
               (testing "PUT does not change it, whether the body sets it, echoes the notification or leaves it out"
                 (mt/user-http-request :crowberto :put 200 url (assoc-in created [:payload :disable_links] false))
                 (is (true? (stored)))
                 (mt/user-http-request :crowberto :put 200 url (mt/user-http-request :crowberto :get 200 url))
                 (is (true? (stored)))
                 (mt/user-http-request :crowberto :put 200 url (update created :payload dissoc :disable_links))
                 (is (true? (stored))))))))))))
