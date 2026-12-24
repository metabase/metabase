(ns metabase.notification.api.proof-send-test
  "What `POST /api/notification/send`, the send of an alert or a dashboard subscription that is not saved, must deliver.
  Each test asserts the correct behavior."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(defn- user-recipient [user-id]
  {:type "notification-recipient/user" :user_id user-id})

(defn- body [payload-type payload handlers]
  {:payload_type  payload-type
   :active        true
   :payload       payload
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      handlers})

(defn- alert-body [payload handlers]
  (body "notification/card" (merge {:send_condition "has_result" :send_once false} payload) handlers))

(defn- emailed!
  "The status of `request!`, a function that makes a request and returns its response, and the addresses that got an
  email whose subject holds `title`, the name of the question or the dashboard that the request sends. Metabase sends
  other emails in the background, such as \"You set up an alert\"."
  [title request!]
  (let [status (volatile! nil)
        sent   (notification.tu/with-channel-fixtures [:channel/email]
                 (notification.tu/with-captured-channel-send!
                   (vreset! status (:status (request!)))))]
    [@status (into #{}
                   (comp (filter #(str/includes? (str (:subject %)) title)) (mapcat :recipients))
                   (:channel/email sent))]))

(deftest send-now-with-a-deactivated-recipient-test
  (testing "\"Send now\" sends to the active recipients, and to nobody else, after another recipient is deactivated"
    (mt/with-premium-features #{}
      (notification.tu/with-card-notification
        [{{card-id :card_id} :payload} {:card {:name "Orders by month"}}]
        (mt/with-temp [:model/Dashboard     {dash-id :id}     {:name "Orders by month"}
                       :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
          (notification.tu/with-notification-cleanup!
            (doseq [[kind request-body] {"an alert"                 (partial alert-body {:card_id card-id})
                                         "a dashboard subscription" (partial body "notification/dashboard"
                                                                             {:dashboard_id                     dash-id
                                                                              :parameters                       []
                                                                              :skip_if_empty                    false
                                                                              :dashboard_subscription_dashcards
                                                                              [{:card_id card-id :dashboard_card_id dashcard-id}]})}]
              (testing kind
                (mt/with-temp [:model/User {other-id :id other-email :email} {}]
                  (let [handlers   [{:channel_type "channel/email"
                                     :recipients   [(user-recipient (mt/user->id :rasta)) (user-recipient other-id)]}]
                        id         (:id (mt/user-http-request :rasta :post 200 "notification" (request-body handlers)))
                        request    #(mt/user-http-request-full-response :rasta :post %1 %2)
                        send-now   #(request "notification/send" (request-body handlers))
                        send-saved #(request (format "notification/%d/send" id) {})]
                    (testing "control: with both recipients active, both get the email"
                      (is (= [200 #{"rasta@metabase.com" other-email}] (emailed! "Orders by month" send-now))))
                    (mt/user-http-request :crowberto :delete 200 (format "user/%d" other-id))
                    (testing "the send of the saved one"
                      (is (= [200 #{"rasta@metabase.com"}] (emailed! "Orders by month" send-saved))))
                    (testing "the send of the form"
                      (is (= [200 #{"rasta@metabase.com"}] (emailed! "Orders by month" send-now))))
                    (testing "a send whose one recipient is deactivated emails nobody"
                      (is (= #{} (second (emailed! "Orders by month" #(request "notification/send"
                                                                               (request-body [{:channel_type "channel/email"
                                                                                               :recipients   [(user-recipient other-id)]}])))))))))))))))))

(deftest send-of-an-unsaved-send-once-alert-test
  (testing "POST /api/notification/send of an alert that is to be sent only once sends it, and answers that it did"
    (notification.tu/with-card-notification
      [{{card-id :card_id} :payload} {:card {:name "Orders by month"}}]
      (doseq [send-once? [false true]]
        (testing (str (when-not send-once? "control: ") "send_once " send-once?)
          (is (= [200 #{"crowberto@metabase.com"}]
                 (emailed! "Orders by month" #(mt/user-http-request-full-response
                                               :crowberto :post "notification/send"
                                               (alert-body {:card_id card-id :send_once send-once?}
                                                           [{:channel_type "channel/email"
                                                             :recipients   [(user-recipient (mt/user->id :crowberto))]}]))))))))))

(deftest unsaved-send-uses-a-stored-template-test
  (testing "POST /api/notification/send with the handler of a stored alert sends with that alert's template"
    (mt/with-model-cleanup [:model/Notification :model/ChannelTemplate]
      (notification.tu/with-card-notification
        [{{card-id :card_id} :payload} {}]
        (let [recipient {:channel_type "channel/email" :recipients [(user-recipient (mt/user->id :crowberto))]}
              template  {:name         "Custom template"
                         :channel_type "channel/email"
                         :details      {:type "email/handlebars-text" :subject "Custom subject" :body "{{payload.card.name}}"}}
              request   (fn [handler] (alert-body {:card_id card-id} [handler]))
              stored    (:id (mt/user-http-request :crowberto :post 200 "notification" (request (assoc recipient :template template))))
              handler   (-> (mt/user-http-request :crowberto :get 200 (format "notification/%d" stored))
                            :handlers first (select-keys [:channel_type :template_id :template :recipients]))
              subjects! (fn [handler]
                          (->> (notification.tu/with-captured-channel-send!
                                 (mt/user-http-request :crowberto :post 200 "notification/send" (request handler)))
                               :channel/email
                               (map :subject)
                               (remove #{"You set up an alert"})))]
          (testing "control: without a template the email has the default subject"
            (is (not= ["Custom subject"] (subjects! recipient))))
          (testing "the handler as GET answers it"
            (is (= ["Custom subject"] (subjects! handler))))
          (testing "the handler with the id of the template alone"
            (is (= ["Custom subject"] (subjects! (dissoc handler :template))))))))))

(deftest goal-alert-that-is-accepted-can-be-sent-test
  (testing "A goal alert that POST /api/notification accepts can be sent. A chart whose goal line was switched on, and
            whose goal value nobody edited, draws the line at 0 and has no saved goal value."
    (mt/with-model-cleanup [:model/Notification]
      (let [settings {:graph.dimensions ["CATEGORY"] :graph.metrics ["count"] :graph.show_goal true}
            query    (mt/mbql-query products {:aggregation [[:count]] :breakout [$category]})]
        (doseq [[label settings] {"control: a chart with a saved goal value" (assoc settings :graph.goal_value 10)
                                  "a chart whose goal value nobody edited"   settings}]
          (testing label
            (mt/with-temp [:model/Card {card-id :id} {:name                   "Orders by month"
                                                      :display                :bar
                                                      :dataset_query          query
                                                      :visualization_settings settings}]
              (let [request          (alert-body {:card_id card-id :send_condition "goal_above"}
                                                 [{:channel_type "channel/email"
                                                   :recipients   [(user-recipient (mt/user->id :crowberto))]}])
                    {:keys [status]} (mt/user-http-request-full-response :crowberto :post "notification" request)]
                (when (= 200 status)
                  (testing "it is accepted, so a send of it works"
                    (is (= [200 #{"crowberto@metabase.com"}]
                           (emailed! "Orders by month" #(mt/user-http-request-full-response :crowberto :post "notification/send" request))))))
                (is (contains? #{200 400} status))))))
        (testing "control: a chart with a saved goal value is accepted"
          (mt/with-temp [:model/Card {card-id :id} {:display                :bar
                                                    :dataset_query          query
                                                    :visualization_settings (assoc settings :graph.goal_value 10)}]
            (is (pos-int? (:id (mt/user-http-request :crowberto :post 200 "notification"
                                                     (alert-body {:card_id card-id :send_condition "goal_above"}
                                                                 [{:channel_type "channel/email"
                                                                   :recipients   [(user-recipient (mt/user->id :crowberto))]}])))))))))))
