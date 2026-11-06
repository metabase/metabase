(ns metabase.pulse.write-test
  "Checks of the dashboard-subscription write that the proof tests in
  [[metabase.pulse.api.subscription-write-checks-test]] do not cover."
  (:require
   [clojure.test :refer :all]
   [metabase.pulse.api :as pulse.api]
   [metabase.pulse.db.write :as pulse.db.write]
   [metabase.pulse.test-util :as pulse.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(defn- email-channel
  [recipients]
  {:enabled true :channel_type "email" :schedule_type "daily" :schedule_hour 9 :recipients recipients})

(defmacro ^:private with-dashboard
  "Bind `dash-id` and `card-id` to a dashboard in the root collection that holds one card."
  [[dash-id card-id] & body]
  `(mt/with-model-cleanup [:model/Pulse]
     (mt/with-temp [:model/Card          {~card-id :id} {:dataset_query (mt/mbql-query ~'venues {:aggregation [[:count]]})}
                    :model/Dashboard     {~dash-id :id} {}
                    :model/DashboardCard ~'_            {:dashboard_id ~dash-id :card_id ~card-id}]
       ~@body)))

(defn- body
  [dash-id card-id channels]
  {:name         (mt/random-name)
   :dashboard_id dash-id
   :cards        [{:id card-id :include_csv false :include_xls false :dashboard_card_id nil}]
   :channels     channels})

(defn- request
  [user method url body]
  (select-keys (mt/user-http-request-full-response user method url body) [:status :body]))

(deftest webhook-channel-must-be-a-webhook-test
  (testing "A webhook channel of a subscription names a channel of the webhook type, as an alert's destination does"
    (with-dashboard [dash-id card-id]
      (mt/with-temp [:model/Channel {slack-id :id}   {:type :channel/slack :details {:url "https://example.com"}}
                     :model/Channel {webhook-id :id} {:type :channel/http :details {:url "https://example.com/hook" :auth-method :none}}]
        (let [webhook (fn [channel-id] {:enabled true :channel_type "http" :channel_id channel-id :schedule_type "hourly"})]
          (testing "control: a webhook channel with a webhook"
            (is (= 200 (:status (request :crowberto :post "pulse" (body dash-id card-id [(webhook webhook-id)]))))))
          (testing "a webhook channel with a Slack channel"
            (is (= {:status 400 :body "The destination's channel type does not match its channel."}
                   (request :crowberto :post "pulse" (body dash-id card-id [(webhook slack-id)]))))))))))

(deftest missing-user-id-is-refused-like-a-hidden-user-test
  (testing "A recipient id that names no user is a 403 for a user who is not an admin, as the id of a user they may not
            see is"
    (with-dashboard [dash-id card-id]
      (mt/with-temp [:model/User {inactive-id :id} {:is_active false}]
        (is (= {:status 403 :body "You can't add one of these recipients."}
               (request :rasta :post "pulse" (body dash-id card-id [(email-channel [{:id 2147483000}])]))))
        (testing "control: an inactive user the actor may see"
          (is (= {:status 400 :body "A recipient is not an active user."}
                 (request :rasta :post "pulse" (body dash-id card-id [(email-channel [{:id inactive-id}])])))))))))

(deftest test-send-address-must-match-user-test
  (testing "POST /api/pulse/test refuses an address next to a user id that is not that user's address"
    (with-dashboard [dash-id card-id]
      (let [rasta (mt/user->id :rasta)]
        (mt/with-fake-inbox
          (is (= {:status 403 :body (str "Wrong email address for User " rasta ".")}
                 (request :rasta :post "pulse/test"
                          (body dash-id card-id [(email-channel [{:id rasta :email "someone-else@example.com"}])]))))
          (testing "control: the user's own address"
            (is (= 200 (:status (request :rasta :post "pulse/test"
                                         (body dash-id card-id [(email-channel [{:id rasta :email "rasta@metabase.com"}])])))))))))))

(deftest gates-take-sealed-values-test
  (testing "The write functions refuse a plain map, and a draft"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes a metabase.pulse.stored.StoredPulse, not a plain map"
                          (pulse.db.write/create-pulse! {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"takes a metabase.pulse.write.SubscriptionWrite, not a plain map"
                          (pulse.api/create-pulse! {})))
    (testing "control: a sealed value is written"
      (with-dashboard [dash-id card-id]
        (is (pos-int? (:id (pulse.tu/create-pulse! (body dash-id card-id [(email-channel [{:id (mt/user->id :rasta)}])])))))))))

(deftest stored-subscription-is-written-as-sealed-test
  (testing "The recipients and the schedule of a subscription are the ones of its sealed value"
    (with-dashboard [dash-id card-id]
      (let [pulse (pulse.tu/create-pulse! (body dash-id card-id [(assoc (email-channel [{:id (mt/user->id :rasta)} {:email "x@example.com"}])
                                                                        :schedule_type "hourly"
                                                                        :schedule_hour 12)]))
            channel (t2/select-one :model/PulseChannel :pulse_id (:id pulse))]
        (is (= {:schedule_type :hourly :schedule_hour nil :details {:emails ["x@example.com"]}}
               (select-keys channel [:schedule_type :schedule_hour :details])))
        (is (= #{(mt/user->id :rasta)}
               (t2/select-fn-set :user_id :model/PulseChannelRecipient :pulse_channel_id (:id channel))))))))
