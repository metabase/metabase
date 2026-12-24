(ns metabase-enterprise.sandbox.notification-slack-test
  "A sandboxed user may not send to Slack through notifications, but keeps a Slack handler an admin gave them."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.api-scope.core :as api-scope]
   [metabase.channel.settings :as channel.settings]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.subscription :as tools.subscription]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.runtime :as tools.runtime]
   [metabase.metabot.tools.subscriptions :as agent-subscriptions]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(comment tools.subscription/keep-me)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(def ^:private slack-recipient
  {:type :notification-recipient/raw-value :details {:value "#general" :channel_id "C1"}})

(def ^:private slack-handler
  {:channel_type :channel/slack :recipients [slack-recipient]})

(defn- email-handler []
  {:channel_type :channel/email
   :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]})

(defn- alert-body [card-id handlers]
  {:payload_type  :notification/card
   :payload       {:card_id card-id :send_condition :has_result :send_once false}
   :subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 0 * * ?"}]
   :handlers      handlers})

(defmacro ^:private sandboxed [& body]
  `(met/with-gtaps! {:gtaps {:venues {}}}
     ~@body))

(deftest create-slack-handler-test
  (testing "POST /api/notification refuses a Slack handler from a sandboxed user"
    (notification.tu/with-notification-cleanup!
      (mt/with-temp [:model/Card {card-id :id} {}]
        (testing "control: the same user unsandboxed creates it"
          (notification.tu/with-channel-fixtures [:channel/slack]
            (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id [slack-handler]))))
        (sandboxed
         (is (= "You cannot send to Slack."
                (mt/user-http-request :rasta :post 403 "notification" (alert-body card-id [slack-handler]))))
         (testing "an email handler is fine"
           (mt/user-http-request :rasta :post 200 "notification" (alert-body card-id [(email-handler)]))))))))

(defn- slack-handler-of [notification]
  (some #(when (= "channel/slack" (:channel_type %)) %) (:handlers notification)))

(defn- update-slack-handler [notification f]
  (update notification :handlers (fn [handlers]
                                   (mapv #(if (= "channel/slack" (:channel_type %)) (f %) %) handlers))))

(deftest update-slack-handler-test
  (testing "PUT /api/notification/:id keeps a Slack handler an admin gave a sandboxed user, and refuses any other"
    (notification.tu/with-card-notification
      [{id :id} {:notification {:creator_id (mt/user->id :rasta)}
                 :handlers     [(email-handler) slack-handler]}]
      (let [url     (str "notification/" id)
            fetched (mt/user-http-request :rasta :get 200 url)]
        (sandboxed
         (testing "the notification sent back unchanged saves"
           (mt/user-http-request :rasta :put 200 url fetched))
         (testing "a change elsewhere saves"
           (mt/user-http-request :rasta :put 200 url (update fetched :handlers
                                                             (fn [hs] (mapv #(if (= "channel/email" (:channel_type %))
                                                                               (assoc % :recipients [{:type    :notification-recipient/raw-value
                                                                                                      :details {:value "new@example.com"}}])
                                                                               %)
                                                                            hs)))))
         (testing "a new Slack handler is refused"
           (is (= "You cannot send to Slack."
                  (mt/user-http-request :rasta :put 403 url (update fetched :handlers conj slack-handler)))))
         (testing "another Slack channel on the kept handler is refused"
           (mt/user-http-request :rasta :put 403 url
                                 (update-slack-handler fetched #(assoc-in (update % :recipients vec)
                                                                          [:recipients 0 :details :value] "#random"))))
         (testing "another recipient on the kept handler is refused"
           (mt/user-http-request :rasta :put 403 url
                                 (update-slack-handler fetched #(update % :recipients conj
                                                                        {:type    :notification-recipient/raw-value
                                                                         :details {:value "#random"}})))))
        (testing "control: the same user unsandboxed adds a Slack handler"
          (notification.tu/with-channel-fixtures [:channel/slack]
            (mt/user-http-request :rasta :put 200 url (update fetched :handlers conj slack-handler))))))))

(deftest reactivate-slack-handler-test
  (testing "PUT /api/notification/:id lets a sandboxed user turn a Slack handler off, but not back on"
    (notification.tu/with-card-notification
      [{id :id} {:notification {:creator_id (mt/user->id :rasta)}
                 :handlers     [(email-handler) slack-handler]}]
      (let [url     (str "notification/" id)
            active? #(:active (slack-handler-of (mt/user-http-request :rasta :get 200 url)))
            set-to  (fn [status active]
                      (mt/user-http-request :rasta :put status url
                                            (update-slack-handler (mt/user-http-request :rasta :get 200 url)
                                                                  #(assoc % :active active))))]
        (sandboxed
         (set-to 200 false)
         (is (false? (active?)))
         (testing "an inactive Slack handler sent back unchanged saves"
           (mt/user-http-request :rasta :put 200 url (mt/user-http-request :rasta :get 200 url)))
         (is (= "You cannot send to Slack." (set-to 403 true)))
         (is (false? (active?))))
        (testing "control: the same user unsandboxed turns it back on"
          (set-to 200 true)
          (is (true? (active?))))))))

(deftest unarchive-with-slack-handler-test
  (testing "PUT /api/notification/:id lets a sandboxed user archive a notification with a Slack handler, but not unarchive it"
    (notification.tu/with-card-notification
      [{id :id} {:notification {:creator_id (mt/user->id :rasta)}
                 :handlers     [(email-handler) slack-handler]}]
      (let [url        (str "notification/" id)
            fetched    #(mt/user-http-request :rasta :get 200 url)
            put!       (fn [status notification] (mt/user-http-request :rasta :put status url notification))
            archived?  #(false? (:active (t2/select-one :model/Notification :id id)))]
        (sandboxed
         (put! 200 (assoc (fetched) :active false))
         (is (archived?))
         (is (= "You cannot send to Slack." (put! 403 (assoc (fetched) :active true))))
         (is (archived?))
         (testing "unarchiving while turning the Slack handler off saves"
           (put! 200 (-> (fetched) (assoc :active true) (update-slack-handler #(assoc % :active false))))
           (is (not (archived?)))
           (is (false? (:active (slack-handler-of (fetched)))))))
        (testing "control: the same user unsandboxed unarchives it with an active Slack handler"
          (put! 200 (-> (fetched) (assoc :active false) (update-slack-handler #(assoc % :active true))))
          (put! 200 (assoc (fetched) :active true))
          (is (not (archived?))))
        (sandboxed
         (testing "unarchiving after removing the Slack handler saves"
           (put! 200 (assoc (fetched) :active false))
           (put! 200 (-> (fetched)
                         (assoc :active true)
                         (update :handlers #(filterv (fn [h] (not= "channel/slack" (:channel_type h))) %))))
           (is (not (archived?)))))))))

(defn- do-with-venues-alert
  "Call `(thunk card-id notification)` with a card on venues of the current test database and a card alert of rasta's
  on it with an email and a Slack handler."
  [thunk]
  (notification.tu/with-card-notification
    [notification {:card         {:dataset_query (let [mp (mt/metadata-provider)] (lib/query mp (lib.metadata/table mp (mt/id :venues))))}
                   :notification {:creator_id (mt/user->id :rasta)}
                   :handlers     [(email-handler) slack-handler]}]
    (notification.tu/with-channel-fixtures [:channel/email :channel/slack]
      (thunk (-> notification :payload :card_id) notification))))

(deftest send-slack-handler-test
  (testing "control: an unsandboxed user sends to Slack"
    (do-with-venues-alert
     (fn [card-id {id :id}]
       (is (=? {:channel/slack [some?]}
               (notification.tu/with-captured-channel-send!
                 (mt/user-http-request :rasta :post 200 "notification/send" (alert-body card-id [slack-handler])))))
       (is (=? {:channel/slack [some?]}
               (notification.tu/with-captured-channel-send!
                 (mt/user-http-request :rasta :post 200 (str "notification/" id "/send") {})))))))
  (sandboxed
   (do-with-venues-alert
    (fn [card-id {id :id :as notification}]
      (testing "POST /api/notification/send refuses a Slack handler from a sandboxed user"
        (is (= {}
               (notification.tu/with-captured-channel-send!
                 (is (= "You cannot send to Slack."
                        (mt/user-http-request :rasta :post 403 "notification/send"
                                              (alert-body card-id [slack-handler])))))))
        (testing "an inactive Slack handler is not sent, so it is fine"
          (is (=? {:channel/email [some?]}
                  (notification.tu/with-captured-channel-send!
                    (mt/user-http-request :rasta :post 200 "notification/send"
                                          (alert-body card-id [(email-handler) (assoc slack-handler :active false)])))))))
      (testing "POST /api/notification/:id/send refuses a stored Slack handler from a sandboxed user"
        (let [url (str "notification/" id "/send")]
          (is (= {}
                 (notification.tu/with-captured-channel-send!
                   (mt/user-http-request :rasta :post 403 url {}))))
          (testing "sending only its email handler is fine"
            (let [email-id (:id (some #(when (= :channel/email (:channel_type %)) %) (:handlers notification)))]
              (is (=? {:channel/email [some?]}
                      (notification.tu/with-captured-channel-send!
                        (mt/user-http-request :rasta :post 200 url {:handler_ids [email-id]}))))))))))))

(defn- with-slack [thunk]
  (mt/with-dynamic-fn-redefs [channel.settings/slack-configured? (constantly true)
                              channel.settings/slack-cached-channels-and-usernames
                              (constantly {:channels [{:display-name "#data-team" :name "data-team" :id "C123"}]})]
    (thunk)))

(defn- dashboard-slack-handler-count [dashboard-id]
  (let [notification-ids (when-let [payload-ids (seq (t2/select-pks-vec :model/NotificationDashboard
                                                                        :dashboard_id dashboard-id))]
                           (t2/select-pks-vec :model/Notification
                                              :payload_type :notification/dashboard
                                              :payload_id [:in payload-ids]))]
    (if (seq notification-ids)
      (t2/count :model/NotificationHandler :channel_type :channel/slack :notification_id [:in notification-ids])
      0)))

(deftest mcp-subscription-slack-test
  (testing "MCP subscription_write refuses a Slack subscription from a sandboxed user"
    (with-slack
      (fn []
        (notification.tu/with-notification-cleanup!
          (mt/with-temp [:model/Card          {card-id :id} {}
                         :model/Dashboard     {dash-id :id} {}
                         :model/DashboardCard _             {:dashboard_id dash-id :card_id card-id}]
            (let [create! #(mt/with-current-user (mt/user->id :rasta)
                             (registry/call-tool v2.tu/all-scopes nil "subscription_write"
                                                 {:method        "create"
                                                  :dashboard_id  dash-id
                                                  :schedule      {:schedule_type "daily" :schedule_hour 8}
                                                  :channel       "slack"
                                                  :slack_channel "data-team"}))]
              (sandboxed
               (is (=? {:result {:isError true :content [{:text "\"You cannot send to Slack.\""}]}} (create!)))
               (is (zero? (dashboard-slack-handler-count dash-id))))
              (testing "control: the same user unsandboxed creates it"
                (is (not (get-in (create!) [:result :isError])))
                (is (= 1 (dashboard-slack-handler-count dash-id)))))))))))

(deftest metabot-subscription-slack-test
  (testing "Metabot create_dashboard_subscription refuses a Slack subscription from a sandboxed user"
    (with-slack
      (fn []
        (notification.tu/with-notification-cleanup!
          (mt/with-temp [:model/Card          {card-id :id} {}
                         :model/Dashboard     {dash-id :id} {}
                         :model/DashboardCard _             {:dashboard_id dash-id :card_id card-id}]
            (let [subscribe! #(mt/with-current-user (mt/user->id :rasta)
                                (tools.runtime/invoke (tools.core/entries [agent-subscriptions/create-dashboard-subscription-tool])
                                                      {:profile-id :internal
                                                       :metabot    nil
                                                       :user-scope api-scope/unrestricted
                                                       :tool-names #{"create_dashboard_subscription"}}
                                                      "create_dashboard_subscription"
                                                      {:dashboard_id  dash-id
                                                       :slack_channel "#data-team"
                                                       :schedule      {:frequency "daily" :hour 9}}))]
              (sandboxed
               (is (some? (:error (subscribe!))))
               (is (zero? (dashboard-slack-handler-count dash-id))))
              (testing "control: the same user unsandboxed creates it"
                (is (nil? (:error (subscribe!))))
                (is (= 1 (dashboard-slack-handler-count dash-id)))))))))))
