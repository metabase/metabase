(ns metabase.notification.api.write-checks-test
  "Tests of the checks that a write of an alert makes, over the REST API, MCP `alert_write`, and Metabot
  `create_alert`."
  (:require
   [clj-http.fake :as http-fake]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
   [metabase.events.core :as events]
   [metabase.events.hierarchy :as events.hierarchy]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.alert :as tools.alert]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.create-alert :as tools.create-alert]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.models.interface :as mi]
   [metabase.notification.api.notification :as notification.api]
   [metabase.notification.core :as notification]
   [metabase.notification.models :as models.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.notification.write :as notification.write]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.recognitum :as u.rec]
   [methodical.core :as methodical]
   [ring.util.codec :as codec]
   [toucan2.core :as t2]))

(comment tools.alert/keep-me)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- personal-collection-id
  [user]
  (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id user)))

(def ^:private daily-cron "0 0 9 * * ? *")

(defn- email-handler
  [& recipients]
  {:channel_type "channel/email"
   :recipients   (vec recipients)})

(defn- user-recipient
  [user-id]
  {:type "notification-recipient/user" :user_id user-id})

(defn- raw-recipient
  [value]
  {:type "notification-recipient/raw-value" :details {:value value}})

(defn- slack-handler
  [channel-name]
  {:channel_type "channel/slack"
   :recipients   [(raw-recipient channel-name)]})

(defn- alert-body
  "A POST /api/notification body for an alert on `card-id`."
  [card-id {:keys [handlers cron send-condition]
            :or   {cron daily-cron send-condition "has_result"}}]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition send-condition :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule cron}]
   :handlers      handlers})

(defn- alert-count
  [card-id]
  (t2/count :model/NotificationCard :card_id card-id))

(defmacro ^:private with-no-delivery
  "Run `body` with sending replaced by a stub that counts calls into the atom bound to `sends`."
  [[sends] & body]
  `(let [~sends (atom 0)]
     (mt/with-dynamic-fn-redefs [notification/send-notification! (fn [& _#] (swap! ~sends inc) {:status :sent})]
       ~@body)))

(def ^:private fake-slack-channels
  {:channels [{:display-name "#data-team" :name "data-team" :id "C123"}]})

(defmacro ^:private with-slack
  [& body]
  `(mt/with-dynamic-fn-redefs [channel.settings/slack-configured?                  (constantly true)
                               channel.settings/slack-cached-channels-and-usernames (constantly fake-slack-channels)]
     ~@body))

(defn- put-body
  "The notification `id` as `user` reads it, with its handlers replaced by `(f handlers)`, ready to PUT back."
  [user id f]
  (-> (mt/user-http-request user :get 200 (format "notification/%d" id))
      (dissoc :creator_id :creator)
      (update :handlers f)))

;;; ------------------------------------------- template write on /send -------------------------------------------

(deftest send-unsaved-requires-template-write-permission-test
  (testing "POST /api/notification/send needs the right to write channel templates when the alert has a template"
    (mt/with-premium-features #{}
      (mt/with-temp [:model/Card            {card-id :id}  {:collection_id (personal-collection-id :rasta)}
                     :model/ChannelTemplate {tmpl-id :id}  notification.tu/channel-template-email-with-handlebars-body]
        (let [inline-template (-> notification.tu/channel-template-email-with-handlebars-body
                                  (update :channel_type u/qualified-name)
                                  (update-in [:details :type] u/qualified-name))
              send!           (fn [user status handler-extra]
                                (with-no-delivery [sends]
                                  (mt/user-http-request user :post status "notification/send"
                                                        (alert-body card-id {:handlers [(merge (email-handler (user-recipient (mt/user->id :rasta)))
                                                                                               handler-extra)]}))
                                  @sends))]
          (testing "control: the non-admin may send without a template"
            (is (= 1 (send! :rasta 200 {}))))
          (testing "control: an admin may send with an inline template"
            (is (= 1 (send! :crowberto 200 {:template inline-template}))))
          (testing "a non-admin is refused an inline template, and nothing is sent"
            (is (= 0 (send! :rasta 403 {:template inline-template}))))
          (testing "a non-admin is refused a stored template, and nothing is sent"
            (is (= 0 (send! :rasta 403 {:template_id tmpl-id})))))))))

;;; --------------------------------------------- webhooks on create/update ---------------------------------------------

(deftest create-and-update-require-channel-write-for-webhook-test
  (testing "A handler that names an admin-configured webhook (`channel_id`) needs Channel write, as /send requires"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card    {card-id :id} {:collection_id (personal-collection-id :rasta)}
                       :model/Channel {chn-id :id}  {:type    :channel/http
                                                     :details {:url "https://example.com/webhook" :auth-method "none"}}]
          (let [webhook {:channel_type "channel/http" :channel_id chn-id}]
            (testing "POST /api/notification"
              (testing "control: the non-admin may create an email alert"
                (mt/user-http-request :rasta :post 200 "notification"
                                      (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]})))
              (testing "control: an admin may attach the webhook"
                (mt/user-http-request :crowberto :post 200 "notification" (alert-body card-id {:handlers [webhook]})))
              (let [before (alert-count card-id)]
                (testing "a non-admin is refused the webhook"
                  (mt/user-http-request :rasta :post 403 "notification" (alert-body card-id {:handlers [webhook]})))
                (testing "and no alert is written"
                  (is (= before (alert-count card-id))))))
            (testing "PUT /api/notification/:id"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                                   (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]}))]
                (testing "the owner (non-admin) is refused the webhook"
                  (mt/user-http-request :rasta :put 403 (format "notification/%d" id)
                                        (put-body :rasta id #(conj (vec %) webhook))))
                (testing "and no webhook handler is written"
                  (is (not (t2/exists? :model/NotificationHandler :notification_id id :channel_id chn-id))))))))))))

;;; ------------------------------------------------- Slack channel ------------------------------------------------

(deftest slack-channel-missing-from-the-cache-is-accepted-test
  (testing "REST accepts a Slack channel that is not in Metabase's cache, such as a private one, which the alert form lets a person type"
    (mt/with-model-cleanup [:model/Notification]
      (with-slack
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [body   (alert-body card-id {:handlers [(slack-handler "#a-private-channel")]})
                {id :id} (mt/user-http-request :rasta :post 200 "notification" body)]
            (mt/user-http-request :rasta :put 200 (format "notification/%d" id)
                                  (put-body :rasta id (constantly [(slack-handler "#another-private-channel")])))
            (is (= ["#another-private-channel"]
                   (t2/select-fn-vec (comp :value :details) :model/NotificationRecipient
                                     :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler :notification_id id)])))
            (with-no-delivery [sends]
              (mt/user-http-request :rasta :post 200 "notification/send" body)
              (is (= 1 @sends)))))))))

(deftest slack-destination-needs-slack-configured-test
  (testing "An alert to a Slack channel is refused when Slack is no longer configured and Metabase still has its list of channels"
    (mt/with-model-cleanup [:model/Notification]
      (with-slack
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                               (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]}))
                body     (alert-body card-id {:handlers [(slack-handler "#data-team")]})
                requests {"POST /api/notification"      #(mt/user-http-request :rasta :post % "notification" body)
                          "PUT /api/notification/:id"   #(mt/user-http-request :rasta :put % (format "notification/%d" id)
                                                                               (put-body :rasta id (constantly (:handlers body))))
                          "POST /api/notification/send" #(mt/user-http-request :rasta :post % "notification/send" body)}]
            (with-no-delivery [sends]
              (mt/with-dynamic-fn-redefs [channel.settings/slack-configured? (constantly false)]
                (doseq [[path send-request] requests]
                  (testing path
                    (is (= "Slack is not configured." (send-request 400))))))
              (is (= 0 @sends))
              (is (= 1 (alert-count card-id)))
              (is (= #{:channel/email} (t2/select-fn-set :channel_type :model/NotificationHandler :notification_id id)))
              (testing "control: with Slack configured"
                (doseq [[path send-request] requests]
                  (testing path
                    (send-request 200)))))))))))

(deftest restricted-user-cannot-redirect-a-slack-handler-by-its-channel-id-test
  (testing "A send prefers a Slack recipient's channel_id to its name, so a new channel_id is a new Slack target"
    (mt/with-model-cleanup [:model/Notification]
      (with-slack
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [handler  (assoc-in (slack-handler "#data-team") [:recipients 0 :details :channel_id] "C123")
                {id :id} (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers [handler]}))
                put!     (fn [status f]
                           (mt/user-http-request :rasta :put status (format "notification/%d" id) (put-body :rasta id f)))]
            (mt/with-dynamic-fn-redefs [perms/sandboxed-or-impersonated-user? (constantly true)]
              (testing "control: an update that keeps the target"
                (put! 200 identity))
              (put! 403 (partial mapv (fn [handler] (update handler :recipients (partial mapv #(assoc-in % [:details :channel_id] "C999"))))))
              (is (= ["C123"]
                     (t2/select-fn-vec (comp :channel_id :details) :model/NotificationRecipient
                                       :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler :notification_id id)]))))))))))

(deftest update-without-recipients-keeps-them-test
  (testing "PUT /api/notification/:id keeps the recipients of a stored handler whose entry has no `recipients`"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                             (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta))
                                                                                            (raw-recipient "someone@example.com"))]}))
              stored   #(t2/select-fn-set (juxt :id :user_id (comp :value :details)) :model/NotificationRecipient
                                          :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler :notification_id id)])
              before   (stored)]
          (is (= 2 (count before)))
          (mt/user-http-request :rasta :put 200 (format "notification/%d" id)
                                (put-body :rasta id (partial mapv #(dissoc % :recipients))))
          (is (= before (stored))))))))

(deftest send-of-an-unsaved-send-once-alert-test
  (testing "POST /api/notification/send of an alert to send only once sends it, and answers that it did"
    (notification.tu/with-card-notification
      [{{card-id :card_id} :payload} {}]
      (let [sent (notification.tu/with-captured-channel-send!
                   (is (= {:status "sent"}
                          (mt/user-http-request :crowberto :post 200 "notification/send"
                                                (assoc-in (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :crowberto)))]})
                                                          [:payload :send_once] true)))))]
        (is (= 1 (count (:channel/email sent))))))))

(deftest update-by-a-user-who-may-not-edit-says-nothing-else-test
  (testing "PUT /api/notification/:id answers every update by a user who may not edit the alert alike"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                             (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]}))
              body     (put-body :rasta id identity)
              changes  {"the creator's own id" #(assoc % :creator_id (mt/user->id :rasta))
                        "another creator"      #(assoc % :creator_id (mt/user->id :lucky))
                        "a missing card"       #(assoc-in % [:payload :card_id] Integer/MAX_VALUE)
                        "a missing template"   (fn [body] (update body :handlers (partial mapv #(assoc % :template_id Integer/MAX_VALUE))))}]
          (doseq [[change f] changes]
            (testing change
              (is (= {:status 403 :body "You don't have permissions to do that."}
                     (select-keys (mt/user-http-request-full-response :lucky :put (format "notification/%d" id) (f body))
                                  [:status :body]))))))))))

;;; ----------------------------------------------------- cron -----------------------------------------------------

(deftest rest-validates-cron-schedule-test
  (testing "REST refuses a cron that does not parse with a 400, and refuses a cron that fires more than once a minute"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (let [handlers [(email-handler (user-recipient (mt/user->id :rasta)))]]
          (testing "POST /api/notification"
            (testing "control: a daily cron is accepted"
              (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers})))
            (let [before (alert-count card-id)]
              (testing "a malformed cron is a 400"
                (mt/user-http-request :rasta :post 400 "notification" (alert-body card-id {:handlers handlers :cron "not a cron"})))
              (testing "a cron that fires every second is a 400"
                (mt/user-http-request :rasta :post 400 "notification" (alert-body card-id {:handlers handlers :cron "* * * * * ? *"})))
              (testing "no alert is written"
                (is (= before (alert-count card-id))))))
          (testing "PUT /api/notification/:id"
            (let [{id :id} (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers}))
                  put!     (fn [status cron]
                             (mt/user-http-request :rasta :put status (format "notification/%d" id)
                                                   (-> (put-body :rasta id identity)
                                                       (update :subscriptions (fn [subs] (mapv #(assoc % :cron_schedule cron) subs))))))]
              (testing "a malformed cron is a 400"
                (put! 400 "not a cron"))
              (testing "a cron that fires every second is a 400"
                (put! 400 "* * * * * ? *"))
              (testing "the stored cron is unchanged"
                (is (= [daily-cron] (t2/select-fn-vec :cron_schedule :model/NotificationSubscription :notification_id id)))))))))))

(deftest alert-schedule-must-fire-test
  (testing "POST /api/notification refuses a cron that parses and never fires"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (let [create! (fn [status cron]
                        (mt/user-http-request :rasta :post status "notification"
                                              (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]
                                                                   :cron     cron})))]
          (testing "February 31"
            (is (= "The schedule never fires." (create! 400 "0 0 0 31 2 ? *")))
            (is (zero? (alert-count card-id))))
          (testing "control: February 29"
            (create! 200 "0 0 0 29 2 ? *")
            (is (= 1 (alert-count card-id)))))))))

;;; --------------------------------------------------- goal line --------------------------------------------------

(defn- metabot-create-alert
  "Run Metabot's `create_alert` as the current user from Slack conversation C123."
  [args]
  (tools.runtime/invoke (tools.core/entries [tools.create-alert/create-alert-tool])
                        {:profile-id  :slackbot
                         :metabot     nil
                         :user-scope  api-scope/unrestricted
                         :tool-names  #{"create_alert" "search"}
                         :memory-atom (atom {:context {:slack_channel_id "C123"}})}
                        "create_alert"
                        args))

(deftest goal-alert-needs-a-goal-line-test
  (testing "A goal_above/goal_below alert on a card with no goal line is refused, as MCP alert_write refuses it"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id}      {:collection_id (personal-collection-id :rasta)
                                                     :display       :table}
                     :model/Card {goal-card-id :id} {:collection_id          (personal-collection-id :rasta)
                                                     :display                :line
                                                     :visualization_settings {:graph.show_goal  true
                                                                              :graph.goal_value 10}}]
        (let [handlers [(email-handler (user-recipient (mt/user->id :rasta)))]]
          (testing "POST /api/notification"
            (testing "control: a goal alert on a card with a goal line is accepted"
              (mt/user-http-request :rasta :post 200 "notification"
                                    (alert-body goal-card-id {:handlers handlers :send-condition "goal_above"})))
            (testing "control: a has_result alert on the card with no goal line is accepted"
              (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers})))
            (let [before (alert-count card-id)]
              (mt/user-http-request :rasta :post 400 "notification"
                                    (alert-body card-id {:handlers handlers :send-condition "goal_above"}))
              (is (= before (alert-count card-id)))))
          (testing "PUT /api/notification/:id"
            (let [{id :id} (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers}))]
              (mt/user-http-request :rasta :put 400 (format "notification/%d" id)
                                    (assoc-in (put-body :rasta id identity) [:payload :send_condition] "goal_below"))
              (is (= :has_result (t2/select-one-fn :send_condition :model/NotificationCard
                                                   :id (t2/select-one-fn :payload_id :model/Notification :id id)))))
            (testing "a goal alert does not move to a card with no goal line"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                                   (alert-body goal-card-id {:handlers handlers :send-condition "goal_above"}))]
                (is (= "A goal alert needs a goal line on the question's chart."
                       (mt/user-http-request :rasta :put 400 (format "notification/%d" id)
                                             (assoc-in (put-body :rasta id identity) [:payload :card_id] card-id))))
                (is (= goal-card-id (t2/select-one-fn :card_id :model/NotificationCard
                                                      :id (t2/select-one-fn :payload_id :model/Notification :id id)))))))
          (testing "POST /api/notification/send"
            (with-no-delivery [sends]
              (mt/user-http-request :rasta :post 400 "notification/send"
                                    (alert-body card-id {:handlers handlers :send-condition "goal_above"}))
              (is (= 0 @sends))))
          (testing "Metabot create_alert"
            (with-slack
              (mt/with-current-user (mt/user->id :rasta)
                (let [before (alert-count card-id)
                      {:keys [error]} (metabot-create-alert {:card_id        card-id
                                                             :send_condition "goal_above"
                                                             :schedule       {:frequency "daily" :hour 9}})]
                  (is (some? error))
                  (is (= before (alert-count card-id))))))))))))

;;; --------------------------------------------------- recipients -------------------------------------------------

(deftest raw-email-recipient-must-be-an-email-address-test
  (testing "An email handler's raw-value recipient must be an email address, as MCP and the pulse API require"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (testing "POST /api/notification"
          (testing "control: an email address is accepted"
            (mt/user-http-request :rasta :post 200 "notification"
                                  (alert-body card-id {:handlers [(email-handler (raw-recipient "someone@example.com"))]})))
          (let [before (alert-count card-id)]
            (mt/user-http-request :rasta :post 400 "notification"
                                  (alert-body card-id {:handlers [(email-handler (raw-recipient "not-an-email"))]}))
            (is (= before (alert-count card-id)))))
        (testing "PUT /api/notification/:id"
          (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                               (alert-body card-id {:handlers [(email-handler (raw-recipient "someone@example.com"))]}))]
            (mt/user-http-request :rasta :put 400 (format "notification/%d" id)
                                  (put-body :rasta id (constantly [(email-handler (raw-recipient "not-an-email"))])))))
        (testing "POST /api/notification/send"
          (with-no-delivery [sends]
            (mt/user-http-request :rasta :post 400 "notification/send"
                                  (alert-body card-id {:handlers [(email-handler (raw-recipient "not-an-email"))]}))
            (is (= 0 @sends))))))))

(deftest handler-needs-at-least-one-recipient-test
  (testing "An email handler with no recipients is refused, as MCP alert_write refuses it"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
        (testing "POST /api/notification"
          (let [before (alert-count card-id)]
            (mt/user-http-request :rasta :post 400 "notification" (alert-body card-id {:handlers [(email-handler)]}))
            (is (= before (alert-count card-id)))))
        (testing "PUT /api/notification/:id"
          (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                               (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]}))]
            (mt/user-http-request :rasta :put 400 (format "notification/%d" id)
                                  (put-body :rasta id (constantly [(email-handler)])))))
        (testing "POST /api/notification/send"
          (with-no-delivery [sends]
            (mt/user-http-request :rasta :post 400 "notification/send" (alert-body card-id {:handlers [(email-handler)]}))
            (is (= 0 @sends))))))))

;;; ------------------------------------------- webhook handler channel type -------------------------------------------

(deftest handler-channel-type-must-match-channel-test
  (testing "A handler's channel_type must match the type of the channel its channel_id names"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card    {card-id :id} {}
                     :model/Channel {chn-id :id}  {:type    :channel/http
                                                   :details {:url "https://example.com/webhook" :auth-method "none"}}]
        (let [mismatched {:channel_type "channel/email"
                          :channel_id   chn-id
                          :recipients   [(user-recipient (mt/user->id :crowberto))]}]
          (testing "POST /api/notification"
            (testing "control: a matching type is accepted"
              (mt/user-http-request :crowberto :post 200 "notification"
                                    (alert-body card-id {:handlers [{:channel_type "channel/http" :channel_id chn-id}]})))
            (let [before (alert-count card-id)]
              (mt/user-http-request :crowberto :post 400 "notification" (alert-body card-id {:handlers [mismatched]}))
              (is (= before (alert-count card-id)))))
          (testing "PUT /api/notification/:id"
            (let [{id :id} (mt/user-http-request :crowberto :post 200 "notification"
                                                 (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :crowberto)))]}))]
              (mt/user-http-request :crowberto :put 400 (format "notification/%d" id)
                                    (put-body :crowberto id (constantly [mismatched])))
              (is (not (t2/exists? :model/NotificationHandler :notification_id id :channel_id chn-id)))))
          (testing "POST /api/notification/send"
            (let [send! (fn [status handler]
                          (with-no-delivery [sends]
                            (mt/user-http-request :crowberto :post status "notification/send"
                                                  (alert-body card-id {:handlers [handler]}))
                            @sends))]
              (testing "control: a webhook handler that names the webhook channel is sent"
                (is (= 1 (send! 200 {:channel_type "channel/http" :channel_id chn-id}))))
              (testing "a mismatched handler is refused, and nothing is sent"
                (is (= 0 (send! 400 mismatched)))))))))))

(deftest references-to-missing-rows-are-404s-test
  (testing "An alert that names a webhook that does not exist is a 404"
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [body (alert-body card-id {:handlers [{:channel_type "channel/http" :channel_id Integer/MAX_VALUE}]})]
        (testing "POST /api/notification"
          (mt/user-http-request :crowberto :post 404 "notification" body)
          (is (zero? (alert-count card-id))))
        (testing "POST /api/notification/send"
          (with-no-delivery [sends]
            (mt/user-http-request :crowberto :post 404 "notification/send" body)
            (is (= 0 @sends))))))))

;;; ---------------------------------------------- admin change-creator ----------------------------------------------

(def ^:private creator-changes
  "Each path by which an admin changes an alert's creator, as `[path (fn [id status creator-id])]`."
  [["POST /api/notification/admin/bulk change-creator"
    (fn [id status creator-id]
      (mt/user-http-request :crowberto :post status "notification/admin/bulk"
                            {:notification_ids [id]
                             :action           "change-creator"
                             :creator_id       creator-id}))]
   ["PUT /api/notification/:id"
    (fn [id status creator-id]
      (let [url (format "notification/%d" id)]
        (mt/user-http-request :crowberto :put status url
                              (-> (mt/user-http-request :crowberto :get 200 url)
                                  (dissoc :creator)
                                  (assoc :creator_id creator-id)))))]])

(deftest change-of-creator-checks-the-new-creator-test
  (testing "A change of an alert's creator refuses a creator who could not own the alert"
    (doseq [[path change-creator!] creator-changes]
      (testing path
        (mt/with-temp [:model/User {inactive-id :id} {:is_active false}
                       :model/User {admin-id :id}    {:is_superuser true}]
          (notification.tu/with-card-notification
            [notification {:card     {:collection_id (personal-collection-id :crowberto)}
                           :handlers [{:channel_type :channel/email
                                       :recipients   [{:type    :notification-recipient/user
                                                       :user_id (mt/user->id :crowberto)}]}]}]
            (let [id      (:id notification)
                  change! (partial change-creator! id)
                  creator #(t2/select-one-fn :creator_id :model/Notification :id id)]
              (testing "premise: rasta cannot read the card, which is in crowberto's personal collection"
                (is (false? (mt/with-current-user (mt/user->id :rasta)
                              (mi/can-read? (t2/hydrate (t2/select-one :model/Card :id (-> notification :payload :card_id)) :can_read))))))
              (testing "an inactive user is refused"
                (let [before (creator)]
                  (change! 400 inactive-id)
                  (is (= before (creator)))))
              (testing "a user who cannot read the card is refused"
                (let [before (creator)]
                  (change! 400 (mt/user->id :rasta))
                  (is (= before (creator)))))
              (testing "control: an active user who can read the card is accepted"
                (change! 200 admin-id)
                (is (= admin-id (creator)))))))))))

(deftest change-of-creator-refuses-an-inactive-admin-test
  (testing "An inactive admin is refused as an alert's new creator, although an admin reads every question"
    (doseq [[path change-creator!] creator-changes]
      (testing path
        (mt/with-temp [:model/User {inactive-id :id} {:is_active false :is_superuser true}
                       :model/User {active-id :id}   {:is_superuser true}]
          (notification.tu/with-card-notification
            [{id :id} {:handlers [{:channel_type :channel/email
                                   :recipients   [{:type    :notification-recipient/user
                                                   :user_id (mt/user->id :crowberto)}]}]}]
            (let [creator #(t2/select-one-fn :creator_id :model/Notification :id id)]
              (is (= "The new creator must be an active user." (change-creator! id 400 inactive-id)))
              (is (= (mt/user->id :crowberto) (creator)))
              (testing "control: an active admin is accepted"
                (change-creator! id 200 active-id)
                (is (= active-id (creator)))))))))))

(deftest bulk-change-of-creator-refuses-every-alert-test
  (testing "POST /api/notification/admin/bulk change-creator over two alerts the new creator cannot read, and one it can"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {readable :id} {}
                     :model/Card {hidden-1 :id} {:collection_id (personal-collection-id :crowberto)}
                     :model/Card {hidden-2 :id} {:collection_id (personal-collection-id :crowberto)}]
        (let [ids      (mapv #(:id (mt/user-http-request :crowberto :post 200 "notification"
                                                         (alert-body % {:handlers [(email-handler (user-recipient (mt/user->id :crowberto)))]})))
                             [readable hidden-1 hidden-2])
              creators #(t2/select-fn-set :creator_id :model/Notification :id [:in ids])]
          (testing "is a 400 with the message of the failed check, and changes no alert"
            (is (= "The new creator must be able to view the alert's question."
                   (mt/user-http-request :crowberto :post 400 "notification/admin/bulk"
                                         {:notification_ids ids :action "change-creator" :creator_id (mt/user->id :rasta)})))
            (is (= #{(mt/user->id :crowberto)} (creators))))
          (testing "control: the readable alert alone changes"
            (mt/user-http-request :crowberto :post 200 "notification/admin/bulk"
                                  {:notification_ids [(first ids)] :action "change-creator" :creator_id (mt/user->id :rasta)})
            (is (= #{(mt/user->id :rasta) (mt/user->id :crowberto)} (creators)))))))))

;;; ------------------------------------------------ group recipients ------------------------------------------------

(defn- group-recipient
  [group-id]
  {:type "notification-recipient/group" :permissions_group_id group-id})

(defn- stored-group-ids
  "The ids of the permissions groups that notification `id` stores as recipients."
  [id]
  (t2/select-fn-set :permissions_group_id :model/NotificationRecipient
                    :type                    :notification-recipient/group
                    :notification_handler_id [:in (t2/select-pks-set :model/NotificationHandler :notification_id id)]))

(defn- mcp-alert-write!
  "Call MCP `alert_write` as `user`. Returns `{:error? bool :text string}`."
  [user args]
  (let [{:keys [result error]} (mt/with-current-user (mt/user->id user)
                                 (registry/call-tool v2.tu/all-scopes nil "alert_write" args))]
    {:error? (boolean (or error (:isError result)))
     :text   (or (some-> error :message str) (-> result :content first :text))}))

(deftest only-an-admin-names-a-group-recipient-test
  (testing "Only an admin may add a permissions group as a recipient of an alert; a write that keeps a stored group passes"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [admins (:id (perms/admin-group))
                users  (:id (perms/all-users-group))
                mine   (user-recipient (mt/user->id :rasta))
                url    #(format "notification/%d" %)]
            (testing "POST /api/notification"
              (testing "control: an admin may name a group"
                (mt/user-http-request :crowberto :post 200 "notification"
                                      (alert-body card-id {:handlers [(email-handler (group-recipient admins))]})))
              (let [before (alert-count card-id)]
                (mt/user-http-request :rasta :post 403 "notification"
                                      (alert-body card-id {:handlers [(email-handler mine (group-recipient admins))]}))
                (is (= before (alert-count card-id)))))
            (testing "PUT /api/notification/:id"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                                   (alert-body card-id {:handlers [(email-handler mine)]}))]
                (mt/user-http-request :rasta :put 403 (url id)
                                      (put-body :rasta id (constantly [(email-handler mine (group-recipient admins))])))
                (is (empty? (stored-group-ids id)))))
            (testing "POST /api/notification/send"
              (let [send! (fn [user status]
                            (with-no-delivery [sends]
                              (mt/user-http-request user :post status "notification/send"
                                                    (alert-body card-id {:handlers [(email-handler mine (group-recipient admins))]}))
                              @sends))]
                (testing "control: an admin may send to a group"
                  (is (= 1 (send! :crowberto 200))))
                (is (= 0 (send! :rasta 403)))))
            (testing "the sealed write, which MCP alert_write create and Metabot create_alert also seal"
              (let [draft #(notification.api/create-draft
                            {:payload_type  :notification/card
                             :creator_id    (mt/user->id %)
                             :payload       {:card_id card-id :send_condition :has_result :send_once false}
                             :subscriptions [{:type :notification-subscription/cron :cron_schedule daily-cron}]
                             :handlers      [{:channel_type :channel/email
                                              :recipients   [{:type                 :notification-recipient/group
                                                              :permissions_group_id admins}]}]}
                            (mt/with-current-user (mt/user->id %) (models.notification/current-viewer)))]
                (testing "control: an admin's write seals"
                  (is (some? (mt/with-current-user (mt/user->id :crowberto)
                               (notification.write/seal! (draft :crowberto))))))
                (is (=? {:status-code 403}
                        (try (mt/with-current-user (mt/user->id :rasta)
                               (notification.write/seal! (draft :rasta)))
                             (catch clojure.lang.ExceptionInfo e (ex-data e)))))))
            (testing "a write that keeps a stored group"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification"
                                                   (alert-body card-id {:handlers [(email-handler mine)]}))]
                (mt/user-http-request :crowberto :put 200 (url id)
                                      (put-body :crowberto id (constantly [(email-handler mine (group-recipient admins))])))
                (testing "premise: the admin's update stored the group on the non-admin's alert"
                  (is (= #{admins} (stored-group-ids id))))
                (testing "PUT /api/notification/:id of the body the non-admin reads, with a new schedule, passes"
                  (mt/user-http-request :rasta :put 200 (url id)
                                        (-> (put-body :rasta id identity)
                                            (update :subscriptions (partial mapv #(assoc % :cron_schedule "0 0 10 * * ? *")))))
                  (is (= #{admins} (stored-group-ids id))))
                (testing "MCP alert_write update passes"
                  (let [{:keys [error? text]} (mcp-alert-write! :rasta {:method "update" :id id :condition {:send_once true}})]
                    (is (not error?) text))
                  (is (= #{admins} (stored-group-ids id))))
                (testing "a second group is refused"
                  (mt/user-http-request :rasta :put 403 (url id)
                                        (put-body :rasta id #(update-in (vec %) [0 :recipients] conj (group-recipient users))))
                  (is (= #{admins} (stored-group-ids id))))))))))))

(defn- member-emails
  "The emails of the members of every group recipient in `answer`, an alert as `/api/notification` answers it."
  [answer]
  (set (keep :email (mapcat (comp :members :permissions_group)
                            (filter #(= "notification-recipient/group" (:type %))
                                    (mapcat :recipients (:handlers answer)))))))

(defn- answer-group-ids
  [answer]
  (keep :permissions_group_id (mapcat :recipients (:handlers answer))))

(deftest non-admin-reads-group-recipients-without-members-test
  (testing "A reader who is not an admin sees a group recipient without its members; an admin sees the members"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [admins   (:id (perms/admin-group))
                member   "crowberto@metabase.com"
                url      #(format "notification/%d" %)
                created  (mt/user-http-request :crowberto :post 200 "notification"
                                               (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta))
                                                                                              (group-recipient admins))]}))
                id       (:id created)]
            (testing "premise: Crowberto is a member of the admin group"
              (is (t2/exists? :model/PermissionsGroupMembership :group_id admins :user_id (mt/user->id :crowberto))))
            (testing "POST /api/notification: an admin's answer shows the members"
              (is (contains? (member-emails created) member)))
            ;; Rasta becomes the creator, so that Rasta may update the alert and Crowberto's email is nowhere in the
            ;; answers but among the members.
            (mt/user-http-request :crowberto :put 200 (url id)
                                  (assoc (mt/user-http-request :crowberto :get 200 (url id)) :creator_id (mt/user->id :rasta)))
            (doseq [[path read] [["GET /api/notification/:id"
                                  #(mt/user-http-request % :get 200 (url id))]
                                 ["GET /api/notification"
                                  #(some (fn [n] (when (= id (:id n)) n)) (mt/user-http-request % :get 200 "notification"))]
                                 ["PUT /api/notification/:id"
                                  #(mt/user-http-request % :put 200 (url id)
                                                         (dissoc (mt/user-http-request % :get 200 (url id)) :creator :creator_id))]]]
              (testing path
                (testing "control: an admin sees the members"
                  (is (contains? (member-emails (read :crowberto)) member)))
                (let [answer (read :rasta)]
                  (testing "premise: the non-admin's answer holds the group recipient"
                    (is (= [admins] (answer-group-ids answer))))
                  (testing "the non-admin sees no member"
                    (is (= #{} (member-emails answer)))))))
            (testing "GET /api/alert/:id and GET /api/alert (deprecated) list users and addresses only"
              (doseq [user [:crowberto :rasta]]
                (is (not (str/includes? (pr-str (mt/user-http-request user :get 200 (format "alert/%d" id))) member)))
                (let [listed (some #(when (= id (:id %)) %) (mt/user-http-request user :get 200 "alert"))]
                  (is (some? listed) "premise: the list holds the alert")
                  (is (not (str/includes? (pr-str listed) member))))))
            (testing "MCP get_content names the group's id and no member"
              (let [{:keys [result error]} (mt/with-current-user (mt/user->id :rasta)
                                             (registry/call-tool v2.tu/all-scopes nil "get_content"
                                                                 {:items [{:type "alert" :id id}]}))
                    text                   (str (-> result :content first :text))]
                (is (nil? error))
                (is (str/includes? text (str "\"permissions_group_id\":" admins)))
                (is (not (str/includes? text member)))))))))))

;;; --------------------------------------------------- internal id --------------------------------------------------

(defn- stored-internal-id
  "Notification `id`'s internal id as stored. The model's after-select drops `:internal_id`, so this reads the table."
  [id]
  (:internal_id (t2/query-one {:select [:internal_id] :from [:notification] :where [:= :id id]})))

(deftest user-writes-name-no-internal-id-test
  (testing "A write through the API names no internal_id, the key by which seeding finds its system notifications"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {card-id :id} {:collection_id (personal-collection-id :rasta)}]
          (let [iid      "system-event/not-seeded-yet"
                handlers [(email-handler (user-recipient (mt/user->id :rasta)))]
                url      #(format "notification/%d" %)
                with-iid #(t2/exists? :model/Notification :internal_id iid)]
            (testing "POST /api/notification"
              (testing "control: an alert without an internal_id is created"
                (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers})))
              (doseq [user [:rasta :crowberto]]
                (testing user
                  (let [before (alert-count card-id)]
                    (mt/user-http-request user :post 400 "notification"
                                          (assoc (alert-body card-id {:handlers handlers}) :internal_id iid))
                    (is (= before (alert-count card-id)))
                    (is (not (with-iid)))))))
            (testing "POST /api/notification/send"
              (with-no-delivery [sends]
                (mt/user-http-request :rasta :post 400 "notification/send"
                                      (assoc (alert-body card-id {:handlers handlers}) :internal_id iid))
                (is (= 0 @sends))))
            (testing "PUT /api/notification/:id"
              (let [{id :id} (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id {:handlers handlers}))]
                (mt/user-http-request :rasta :put 400 (url id) (assoc (put-body :rasta id identity) :internal_id iid))
                (is (nil? (stored-internal-id id)))
                (testing "an update that names no internal_id keeps the stored one"
                  (u.rec/with-unproven-write [:model/Notification] "test setup: a stored internal_id, which no API write sets"
                    (t2/update! :model/Notification :id id {:internal_id iid}))
                  (mt/user-http-request :rasta :put 200 (url id)
                                        (update (put-body :rasta id identity)
                                                :subscriptions (partial mapv #(assoc % :cron_schedule "0 0 10 * * ? *"))))
                  (is (= iid (stored-internal-id id))))))))))))

;;; ------------------------------------------------ handler templates -----------------------------------------------

(defn- email-template
  "An inline email template whose subject is `subject`."
  [subject]
  {:name         "Custom template"
   :channel_type "channel/email"
   :details      {:type "email/handlebars-text" :subject subject :body "{{payload.card.name}}"}})

(defn- my-email-handler
  "An email handler that sends to Crowberto, with the keys of `extra`."
  [extra]
  (merge (email-handler (user-recipient (mt/user->id :crowberto))) extra))

(defn- create-with!
  "The id of an alert on `card-id` that Crowberto creates over the API, whose one handler has the keys of `extra`."
  [card-id extra]
  (:id (mt/user-http-request :crowberto :post 200 "notification"
                             (alert-body card-id {:handlers [(my-email-handler extra)]}))))

(defn- stored-templates
  "The `[template_id subject]` of each handler of notification `id`, in the order of the handlers."
  [id]
  (vec (for [template-id (t2/select-fn-vec :template_id :model/NotificationHandler :notification_id id {:order-by [[:id :asc]]})]
         [template-id (when template-id
                        (t2/select-one-fn (comp :subject :details) :model/ChannelTemplate :id template-id))])))

(def ^:private foreign-template-message
  "A destination can only name its own template. To use a copy of another one, send its content as the template.")

(deftest handler-names-only-its-own-template-test
  (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
    (mt/with-temp [:model/Card {card-id :id} {}]
      (let [other       (create-with! card-id {:template (email-template "other")})
            before      (stored-templates other)
            [[other-id]] before
            put!        (fn [status id f]
                          (mt/user-http-request :crowberto :put status (format "notification/%d" id)
                                                (put-body :crowberto id f)))
            unchanged?  (fn [id stored]
                          (is (= stored (stored-templates id)))
                          (testing "and the other alert keeps its template"
                            (is (= before (stored-templates other)))))]
        (testing "premise: the other alert's handler has a template of its own"
          (is (pos-int? other-id)))
        (testing "POST /api/notification naming another alert's template is refused"
          (let [alerts (alert-count card-id)]
            (is (= foreign-template-message
                   (mt/user-http-request :crowberto :post 400 "notification"
                                         (alert-body card-id {:handlers [(my-email-handler {:template_id other-id})]}))))
            (is (= alerts (alert-count card-id)))))
        (testing "PUT /api/notification/:id naming another alert's template is refused"
          (testing "for a handler without a template"
            (let [id (create-with! card-id {})]
              (is (= foreign-template-message (put! 400 id (partial mapv #(assoc % :template_id other-id)))))
              (unchanged? id [[nil nil]])))
          (testing "for a new handler, also when another handler of the same alert has that template"
            (is (= foreign-template-message
                   (put! 400 other #(conj (vec %) (my-email-handler {:template_id other-id})))))
            (unchanged? other before))
          (testing "for a handler with a template of its own, which it keeps"
            (let [id     (create-with! card-id {:template (email-template "own")})
                  stored (stored-templates id)]
              (is (= foreign-template-message
                     (put! 400 id (partial mapv #(-> % (dissoc :template) (assoc :template_id other-id))))))
              (unchanged? id stored))))
        (testing "a handler that names its own template passes"
          (let [id     (create-with! card-id {:template (email-template "own")})
                stored (stored-templates id)]
            (testing "PUT of the body GET answered"
              (put! 200 id identity)
              (unchanged? id stored))
            (testing "PUT of its id without its content, which deletes it"
              (put! 200 id (partial mapv #(dissoc % :template)))
              (unchanged? id [[nil nil]]))))
        (testing "a handler copied from the other alert, with the content of its template, gets a copy of the template"
          (let [copied (-> (mt/user-http-request :crowberto :get 200 (format "notification/%d" other))
                           :handlers first (select-keys [:channel_type :template_id :template :recipients]))
                copy?  (fn [id]
                         (let [[[template-id subject]] (stored-templates id)]
                           (is (= "other" subject))
                           (is (not= other-id template-id))
                           (is (= before (stored-templates other)))))]
            (testing "premise: the copied handler holds the id and the content"
              (is (= [other-id other-id] [(:template_id copied) (:id (:template copied))])))
            (testing "POST /api/notification"
              (copy? (create-with! card-id copied)))
            (testing "PUT /api/notification/:id"
              (let [id (create-with! card-id {:template (email-template "own")})]
                (put! 200 id (partial mapv #(merge % (select-keys copied [:template_id :template]))))
                (copy? id)))))))))

(deftest stored-shared-template-is-left-alone-test
  (testing "An alert whose handler already names another alert's template takes an update that does not change that"
    (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [other     (create-with! card-id {:template (email-template "other")})
              before    (stored-templates other)
              id        (create-with! card-id {})]
          (u.rec/with-unproven-write [:model/NotificationHandler] "a stored handler that no write makes any more"
            (t2/update! :model/NotificationHandler {:notification_id id} {:template_id (ffirst before)}))
          (mt/user-http-request :crowberto :put 200 (format "notification/%d" id)
                                (-> (put-body :crowberto id identity)
                                    (update :subscriptions (partial mapv #(assoc % :cron_schedule "0 0 10 * * ? *")))))
          (is (= "0 0 10 * * ? *" (t2/select-one-fn :cron_schedule :model/NotificationSubscription :notification_id id)))
          (is (= before (stored-templates id) (stored-templates other))))))))

(deftest unsaved-send-uses-a-stored-template-test
  (testing "POST /api/notification/send with the handler of a stored alert sends with that alert's template"
    (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
      (notification.tu/with-card-notification
        [{{card-id :card_id} :payload} {}]
        (let [stored  (create-with! card-id {:template (email-template "Custom subject")})
              handler (-> (mt/user-http-request :crowberto :get 200 (format "notification/%d" stored))
                          :handlers first (select-keys [:channel_type :template_id :template :recipients]))
              rows    #(mapv t2/count [:model/Notification :model/NotificationHandler :model/ChannelTemplate])
              send!   (fn [handler]
                        (let [before (rows)
                              sent   (notification.tu/with-captured-channel-send!
                                       (is (= {:status "sent"}
                                              (mt/user-http-request :crowberto :post 200 "notification/send"
                                                                    (alert-body card-id {:handlers [handler]})))))]
                          (testing "and stores nothing"
                            (is (= before (rows))))
                          (map :subject (:channel/email sent))))]
          (testing "control: without a template the email has the default subject"
            (is (not= ["Custom subject"] (send! (dissoc handler :template :template_id)))))
          (testing "the handler as GET answers it"
            (is (= ["Custom subject"] (send! handler))))
          (testing "the handler with the id of the template alone"
            (is (= ["Custom subject"] (send! (dissoc handler :template))))))))))

;;; ------------------------------------------------ answers by kind ------------------------------------------------

(deftest rest-answers-of-failed-checks-test
  (testing "POST /api/notification answers a failed check with its status code and message"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [handlers [(email-handler (user-recipient (mt/user->id :rasta)))]
              post     (fn [status body] (mt/user-http-request :rasta :post status "notification" body))]
          (testing "control: a write that passes every check"
            (is (pos-int? (:id (post 200 (alert-body card-id {:handlers handlers}))))))
          (testing "a 400 with the message of the failed check"
            (is (= "A notification can't set an internal id."
                   (post 400 (assoc (alert-body card-id {:handlers handlers}) :internal_id "probe")))))
          (testing "a 403 with the standard message"
            (is (= "You don't have permissions to do that."
                   (post 403 (alert-body card-id {:handlers [(email-handler (group-recipient (:id (perms/admin-group))))]})))))
          (testing "a 404 with the standard message"
            (is (= "Not found."
                   (post 404 (alert-body Integer/MAX_VALUE {:handlers handlers}))))))))))

;;; ------------------------------------------ the actor is the current user ------------------------------------------

(defn- seal-as!
  "The ex-data of the HTTP error of sealing `draft` with `user` bound as the current user (nil: no user), or `:sealed`."
  [user draft]
  (try (if user
         (mt/with-current-user (mt/user->id user) (notification.write/seal! draft))
         (notification.write/seal! draft))
       :sealed
       (catch clojure.lang.ExceptionInfo e
         (ex-data e))))

(deftest alert-writes-check-that-the-actor-is-the-current-user-test
  (testing "A draft built for Crowberto seals only with Crowberto bound as the current user"
    (mt/with-temp [:model/Card         {card-id :id} {}
                   :model/Notification {noti-id :id} {:payload_type :notification/card
                                                      :payload_id   1337
                                                      :creator_id   (mt/user->id :crowberto)}]
      (let [actor  (mt/with-current-user (mt/user->id :crowberto) (models.notification/current-viewer))
            body   {:payload_type  :notification/card
                    :creator_id    (mt/user->id :crowberto)
                    :payload       {:card_id card-id :send_condition :has_result :send_once false}
                    :subscriptions [{:type :notification-subscription/cron :cron_schedule daily-cron}]
                    :handlers      [{:channel_type :channel/email
                                     :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :crowberto)}]}]}
            drafts {"NotificationWrite" #(notification.api/create-draft body actor)
                    "CreatorChange"     #(notification.write/creator-change-draft actor {:id noti-id :payload {:card_id nil}}
                                                                                  (mt/user->id :rasta))}]
        (doseq [[type-name draft] drafts]
          (testing type-name
            (testing "control: with Crowberto bound"
              (is (= :sealed (seal-as! :crowberto (draft)))))
            (testing "with Rasta bound"
              (is (=? {:status-code 403
                       :failures    {:metabase.notification.delivery/actor-is-current-user {:current-user-id (mt/user->id :rasta)}}}
                      (seal-as! :rasta (draft)))))
            (testing "with no user bound"
              (is (=? {:status-code 403
                       :failures    {:metabase.notification.delivery/actor-is-current-user {:current-user-id nil}}}
                      (seal-as! nil (draft)))))))
        (testing "an actor whose admin flag differs from the bound user's"
          (let [actor (mt/with-current-user (mt/user->id :rasta) (models.notification/current-viewer))]
            (is (=? {:status-code 403
                     :failures    {:metabase.notification.delivery/actor-is-current-user {:current-user-id (mt/user->id :rasta)}}}
                    (seal-as! :rasta (notification.api/create-draft (assoc body :creator_id (mt/user->id :rasta))
                                                                    (assoc actor :is_superuser true)))))))))))

;;; ------------------------------------------- the form of a saved alert -------------------------------------------

(defn- answer
  "The `[status body]` of a request, for a request whose status is not the claim."
  [user method url body]
  ((juxt :status :body) (mt/user-http-request-full-response user method url body)))

(deftest send-now-of-an-alert-with-a-deactivated-recipient-test
  (testing "\"Send now\" of a saved alert sends to its active recipients after another recipient is deactivated"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/User {other-id :id other-email :email} {}]
          (notification.tu/with-card-notification
            [{{card-id :card_id} :payload} {}]
            (let [url        (->> (alert-body card-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta))
                                                                                 (user-recipient other-id))]})
                                  (mt/user-http-request :rasta :post 200 "notification")
                                  :id
                                  (format "notification/%d"))
                  fetch      #(mt/user-http-request :rasta :get 200 url)
                  emailed    (fn [send!]
                               (let [status (volatile! nil)
                                     sent   (notification.tu/with-captured-channel-send! (vreset! status (send!)))]
                                 [@status (into #{} (mapcat :recipients) (:channel/email sent))]))
                  ;; the form sends the alert as it was fetched
                  send-now   #(answer :rasta :post "notification/send" (fetch))
                  send-saved #(answer :rasta :post (str url "/send") {})]
              (testing "control: with both recipients active, both get the email"
                (is (= [[200 {:status "sent"}] #{"rasta@metabase.com" other-email}] (emailed send-now))))
              (mt/user-http-request :crowberto :delete 200 (format "user/%d" other-id))
              (testing "premise: the alert still names the deactivated user"
                (is (= #{(mt/user->id :rasta) other-id}
                       (into #{} (map :user_id) (:recipients (first (:handlers (fetch))))))))
              (testing "control: the send of the stored alert sends to the active recipient"
                (is (= [[200 {:status "sent"}] #{"rasta@metabase.com"}] (emailed send-saved))))
              (testing "the send from the form sends to the active recipient"
                (is (= [[200 {:status "sent"}] #{"rasta@metabase.com"}] (emailed send-now)))))))))))

(deftest goal-alert-on-a-chart-with-an-unedited-goal-value-test
  (testing "A goal alert on a chart that shows a goal line is not answered with the message for a chart that has none"
    (mt/with-model-cleanup [:model/Notification]
      (let [settings {:graph.dimensions ["CATEGORY"] :graph.metrics ["count"]}]
        (mt/with-temp [:model/Card {no-line :id}  {:display :bar :visualization_settings settings}
                       ;; what the chart settings save when the goal line is switched on and its value, 0, is not edited
                       :model/Card {unedited :id} {:display                :bar
                                                   :visualization_settings (assoc settings :graph.show_goal true)}
                       :model/Card {edited :id}   {:display                :bar
                                                   :visualization_settings (assoc settings
                                                                                  :graph.show_goal  true
                                                                                  :graph.goal_value 10)}]
          (let [body   (fn [card-id]
                         {:payload_type  "notification/card"
                          :payload       {:card_id card-id :send_once false :send_condition "goal_above"}
                          :handlers      [{:channel_type "channel/email"
                                           :recipients   [{:type    "notification-recipient/user"
                                                           :user_id (mt/user->id :crowberto)
                                                           :details nil}]}]
                          :subscriptions [{:type            "notification-subscription/cron"
                                           :cron_schedule   daily-cron
                                           :ui_display_type "cron/builder"}]})
                update (fn [card-id]
                         (let [id (:id (mt/user-http-request :crowberto :post 200 "notification"
                                                             (assoc-in (body card-id) [:payload :send_condition] "has_result")))]
                           (answer :crowberto :put (format "notification/%d" id)
                                   (assoc-in (put-body :crowberto id identity) [:payload :send_condition] "goal_above"))))]
            (with-no-delivery [_sends]
              (doseq [[path request] {"POST /api/notification"      #(answer :crowberto :post "notification" (body %))
                                      "POST /api/notification/send" #(answer :crowberto :post "notification/send" (body %))
                                      "PUT /api/notification/:id"   update}
                      :let           [no-line-answer (request no-line)]]
                (testing path
                  (testing "control: a chart with a saved goal value is accepted"
                    (is (= 200 (first (request edited)))))
                  (testing "control: a chart with no goal line is refused with a message about the goal line"
                    (is (=? [400 #"(?i).*goal line.*"] no-line-answer)))
                  (testing "a chart that shows a goal line does not get that message"
                    (is (not= no-line-answer (request unedited)))))))))))))

;;; --------------------------------------------- change of the question --------------------------------------------

(defn- stored-card-settings
  "The settings of alert `id` as stored."
  [id]
  (t2/select-one [:model/NotificationCard :card_id :send_condition :send_once]
                 :id (t2/select-one-fn :payload_id :model/Notification :id id)))

(defn- change-payload!
  "The status of Crowberto's PUT of alert `id` with `changes` to its payload."
  [id changes]
  (first (answer :crowberto :put (format "notification/%d" id)
                 (update (put-body :crowberto id identity) :payload #(-> % (dissoc :card) (merge changes))))))

(deftest update-of-only-the-question-is-stored-test
  (testing "PUT /api/notification/:id with another card_id stores the new question"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {old-id :id} {}
                     :model/Card {new-id :id} {}]
        (let [create! #(create-with! old-id {})]
          (testing "control: when send_once changes too"
            (let [id (create!)]
              (is (= 200 (change-payload! id {:card_id new-id :send_once true})))
              (is (= {:card_id new-id :send_condition :has_result :send_once true} (stored-card-settings id)))))
          (testing "when nothing else changes"
            (let [id (create!)]
              (is (= 200 (change-payload! id {:card_id new-id})))
              (is (= {:card_id new-id :send_condition :has_result :send_once false} (stored-card-settings id))))))))))

(deftest update-of-a-goal-alert-to-a-question-without-a-goal-line-test
  (testing "PUT /api/notification/:id that moves a goal alert to a question with no goal line is refused"
    (mt/with-model-cleanup [:model/Notification]
      (let [goal-chart {:display                :line
                        :visualization_settings {:graph.show_goal true :graph.goal_value 10}}]
        (mt/with-temp [:model/Card {goal-id :id}  goal-chart
                       :model/Card {other-id :id} goal-chart
                       :model/Card {table-id :id} {:display :table}]
          (let [create! #(:id (mt/user-http-request :crowberto :post 200 "notification"
                                                    (alert-body goal-id {:handlers       [(my-email-handler {})]
                                                                         :send-condition "goal_above"})))]
            (testing "control: a new goal alert on the question with no goal line is refused"
              (mt/user-http-request :crowberto :post 400 "notification"
                                    (alert-body table-id {:handlers [(my-email-handler {})] :send-condition "goal_above"})))
            ;; send_once changes in each case, so that the update writes the settings
            (testing "control: a move to another question with a goal line is stored"
              (let [id (create!)]
                (is (= 200 (change-payload! id {:card_id other-id :send_once true})))
                (is (= {:card_id other-id :send_condition :goal_above :send_once true} (stored-card-settings id)))))
            (testing "a move to a question with no goal line is refused, and nothing is stored"
              (let [id (create!)]
                (is (= 400 (change-payload! id {:card_id table-id :send_once true})))
                (is (= {:card_id goal-id :send_condition :goal_above :send_once false} (stored-card-settings id)))))))))))

(deftest update-keeps-the-payload-type-test
  (testing "PUT /api/notification/:id refuses to change an alert into another type of notification, and keeps its question"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [id   (create-with! card-id {})
              put! (fn [f] (answer :crowberto :put (format "notification/%d" id) (f (put-body :crowberto id identity))))]
          (is (= [400 "You can't change the type of a notification."]
                 (put! #(-> % (dissoc :payload :payload_id) (assoc :payload_type "notification/testing")))))
          (is (= {:card_id card-id :send_condition :has_result :send_once false} (stored-card-settings id)))
          (testing "control: an update with the stored type"
            (is (= 200 (first (put! identity))))))))))

;;; ------------------------------------------------ old stored rows -----------------------------------------------

(deftest alert-with-a-stored-mismatched-handler-can-be-turned-off-test
  (testing "An alert whose stored handler names a channel or a template of another kind takes the update that turns it off"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card            {card-id :id} {}
                     :model/Channel         {webhook-id :id} {:type    :channel/http
                                                              :details {:url "https://example.com/webhook" :auth-method "none"}}
                     :model/ChannelTemplate {template-id :id} notification.tu/channel-template-email-with-handlebars-body]
        (notification.tu/with-slack-channels ["#data-team"]
          (doseq [[label handler stored] [["control: a handler in the present shape" (my-email-handler {}) {}]
                                          ["an email handler that names a webhook" (my-email-handler {}) {:channel_id webhook-id}]
                                          ["a Slack handler with an email template" (slack-handler "#data-team") {:template_id template-id}]]]
            (testing label
              (let [id (:id (mt/user-http-request :crowberto :post 200 "notification" (alert-body card-id {:handlers [handler]})))]
                (when (seq stored)
                  (t2/update! :notification_handler {:notification_id id} stored))
                ;; the app deletes an alert with a PUT of the alert as fetched, with `active` false
                (is (=? [200 {:active false}]
                        (answer :crowberto :put (format "notification/%d" id)
                                (assoc (mt/user-http-request :crowberto :get 200 (format "notification/%d" id))
                                       :active false))))
                (is (false? (t2/select-one-fn :active :model/Notification :id id)))))))))))

;;; ---------------------------------------- answers to a person who may not edit ----------------------------------------

(deftest refused-update-does-not-tell-the-creator-test
  (testing "PUT /api/notification/:id by a person who may not edit the alert answers the same for each creator_id"
    (mt/with-premium-features #{}
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Card {hidden-id :id} {:collection_id (personal-collection-id :crowberto)}
                       :model/Card {own-id :id}    {:collection_id (personal-collection-id :rasta)}]
          (let [url     (format "notification/%d" (create-with! hidden-id {}))
                body    (alert-body own-id {:handlers [(email-handler (user-recipient (mt/user->id :rasta)))]})
                request (fn [user creator]
                          (answer user :put url (assoc body :creator_id (mt/user->id creator))))]
            (testing "premise: Rasta may not read the alert"
              (mt/user-http-request :rasta :get 403 url))
            (testing "control: an update that names no creator is a plain 403"
              (is (= [403 "You don't have permissions to do that."] (answer :rasta :put url body))))
            (testing "the user who created the alert"
              (is (= [403 "You don't have permissions to do that."] (request :rasta :crowberto))))
            (testing "a user who did not"
              (is (= [403 "You don't have permissions to do that."] (request :rasta :lucky))))
            (testing "control: a person who may edit the alert changes its creator"
              (is (= 200 (first (request :crowberto :rasta)))))))))))

;;; -------------------------------------------- private Slack channels --------------------------------------------

(defn- fake-slack
  "Routes of a Slack workspace with the public channel #general and the private channel #leadership, whose app is a member
  of both and has no `groups:read` scope. `posts` is an atom that gets the channel of each post that Slack accepts."
  [posts]
  (let [ok #(hash-map :status 200 :headers {"x-oauth-scopes" "chat:write,channels:read"} :body (json/encode %))]
    {#"^https://slack\.com/api/auth\.test.*"
     (fn [_] (ok {:ok true}))

     #"^https://slack\.com/api/conversations\.list.*"
     (fn [{:keys [query-string]}]
       (ok (if (str/includes? (str query-string) "private_channel")
             {:ok false :error "missing_scope"}
             {:ok true :channels [{:id "C1" :name "general"}]})))

     #"^https://slack\.com/api/chat\.postMessage.*"
     (fn [request]
       (let [channel (get (codec/form-decode (slurp (:body request))) "channel")]
         (if (#{"#general" "#leadership"} channel)
           (do (swap! posts conj channel) (ok {:ok true}))
           (ok {:ok false :error "channel_not_found"}))))}))

(deftest alert-to-a-private-slack-channel-that-metabase-cannot-list-test
  (testing "An alert can name a private Slack channel that has the app when the app may not list private channels"
    (let [posts (atom [])]
      (mt/with-model-cleanup [:model/Notification]
        (http-fake/with-fake-routes (fake-slack posts)
          (mt/with-temporary-setting-values [slack-app-token                           "test-token"
                                             slack-cached-channels-and-usernames       {:channels []}
                                             slack-channels-and-usernames-last-updated nil]
            (slack/refresh-channels-and-usernames!)
            (notification.tu/with-card-notification
              [{{card-id :card_id} :payload} {:card {:display :scalar}}]
              (let [create! (fn [channel]
                              (answer :rasta :post "notification" (alert-body card-id {:handlers [(slack-handler channel)]})))]
                (testing "premise: Metabase's list of channels lacks the private channel"
                  (is (= ["#general"] (map :display-name (:channels (channel.settings/slack-cached-channels-and-usernames))))))
                (testing "control: an alert to the public channel is created"
                  (is (=? [200 {:id pos-int?}] (create! "#general"))))
                (testing "premise: Metabase delivers a stored alert to the private channel"
                  (let [[_ {:keys [id handlers]}] (create! "#general")]
                    (t2/update! :notification_recipient {:notification_handler_id (:id (first handlers))}
                                {:details (json/encode {:value "#leadership"})})
                    (is (= [200 {:status "sent"}] (answer :rasta :post (format "notification/%d/send" id) {})))
                    (is (= #{"#leadership"} (set @posts)))))
                (testing "an alert to the private channel is created"
                  (is (=? [200 {:id pos-int?}] (create! "#leadership"))))))))))))

;;; ------------------------------------------------ blank and omitted ------------------------------------------------

(deftest blank-slack-channel-is-no-recipient-test
  (testing "an alert to a blank Slack channel is refused, as one with no recipient"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (notification.tu/with-slack-channels ["#data-team"]
          (doseq [[channel status] {"#data-team" 200, "" 400, " " 400}]
            (testing (pr-str channel)
              (is (= status (first (answer :crowberto :post "notification"
                                           (alert-body card-id {:handlers [(slack-handler channel)]}))))))))))))

(deftest omitted-recipients-are-kept-only-for-a-stored-handler-test
  (testing "PUT /api/notification/:id keeps the recipients that a handler omits only when it has the id of a stored one"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [id   (create-with! card-id {})
              put! (fn [f] (first (answer :crowberto :put (format "notification/%d" id) (put-body :crowberto id f))))]
          (testing "a handler with the stored id"
            (is (= 200 (put! (partial mapv #(dissoc % :recipients))))))
          (testing "a handler with no id has no recipient, and is refused"
            (is (= 400 (put! (partial mapv #(dissoc % :recipients :id))))))
          (is (= [(mt/user->id :crowberto)]
                 (t2/select-fn-vec :user_id :model/NotificationRecipient
                                   :notification_handler_id (t2/select-one-pk :model/NotificationHandler :notification_id id)))))))))

(deftest update-adds-no-template-of-another-type-test
  (testing "PUT /api/notification/:id refuses to give a destination a template of another channel type"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (let [id   (create-with! card-id {})
              put! (fn [template]
                     (answer :crowberto :put (format "notification/%d" id)
                             (put-body :crowberto id (partial mapv #(assoc % :template template)))))]
          (testing "control: an email template of an email destination"
            (is (= 200 (first (put! {:name         "Email"
                                     :channel_type "channel/email"
                                     :details      {:type "email/handlebars-text" :subject "Subject" :body "Body"}})))))
          (is (= [400 "The template doesn't exist, or it is for a different channel than the destination."]
                 (put! {:name "Slack" :channel_type "channel/slack"}))))))))

(deftest direct-writes-of-the-alert-models-throw-test
  (testing "An insert or update of an alert model outside its write functions throws"
    (notification.tu/with-card-notification
      [{[subscription] :subscriptions [handler] :handlers :as alert}
       {:subscriptions [{:type :notification-subscription/cron :cron_schedule daily-cron}]
        :handlers      [{:channel_type :channel/email
                         :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}]
      (doseq [[model id changes]
              [[:model/Notification             (:id alert)                         {:active false}]
               [:model/NotificationCard         (:payload_id alert)                 {:send_once true}]
               [:model/NotificationSubscription (:id subscription)                  {:cron_schedule "0 0 10 * * ? *"}]
               [:model/NotificationHandler      (:id handler)                       {:active false}]
               [:model/NotificationRecipient    (:id (first (:recipients handler))) {:user_id (mt/user->id :lucky)}]]
              :let [row (t2/select-one model :id id)]]
        (testing model
          (testing "premise: the row is stored"
            (is (some? row)))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is a proven model"
                                (t2/insert! model (dissoc (into {} row) :id :entity_id))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is a proven model"
                                (t2/update! model :id id changes))))))))

(def ^:private open-in-subscriber
  "Whether `:model/Notification` was open in each call of the subscriber below, by topic."
  (atom {}))

(events.hierarchy/derive! ::notification-written :metabase/event)
(run! #(events.hierarchy/derive! % ::notification-written) [:event/notification-create :event/notification-update])

(methodical/defmethod events/publish-event! ::notification-written
  [topic _event]
  (swap! open-in-subscriber update topic (fnil conj #{}) (u.rec/open? :model/Notification)))

(deftest subscribers-of-a-write-find-the-models-closed-test
  (testing "The events of a write run their subscribers with the models closed, which only the sealed value opened"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {}]
        (reset! open-in-subscriber {})
        (let [id (create-with! card-id {})]
          (is (= 200 (first (answer :crowberto :put (format "notification/%d" id)
                                    (assoc (put-body :crowberto id identity) :active false))))))
        (is (= {:event/notification-create #{false} :event/notification-update #{false}} @open-in-subscriber))))))
