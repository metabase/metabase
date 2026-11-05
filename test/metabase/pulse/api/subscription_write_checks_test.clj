(ns metabase.pulse.api.subscription-write-checks-test
  "Checks that every dashboard-subscription write path (`POST /api/pulse`, `PUT /api/pulse/:id`,
  `POST /api/pulse/test`) must run on the channels it is given. Each test asserts the correct
  behavior: the request is refused with a 4xx, nothing is stored, and nothing is sent."
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.channel.settings :as channel.settings]
   [metabase.pulse.test-util :as pulse.test-util]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private slack-cache
  {:channels [{:type "channel" :name "general" :display-name "#general" :id "C3MJRZ9EUVA"}]})

(defmacro ^:private with-slack-configured
  "Run `body` with Slack connected and `#general` as the only channel in Metabase's Slack cache."
  [& body]
  `(mt/with-temporary-setting-values [channel.settings/slack-channels-and-usernames-last-updated (t/zoned-date-time)
                                      channel.settings/slack-app-token                         "test-token"
                                      channel.settings/slack-cached-channels-and-usernames      slack-cache]
     ~@body))

(defn- daily-email-channel
  [recipients]
  {:enabled       true
   :channel_type  "email"
   :schedule_type "daily"
   :schedule_hour 9
   :recipients    recipients})

(defn- subscription-body
  "A `POST /api/pulse` (or `/test`) body subscribing `channels` to `dashboard-id`, which holds `card-id`."
  [dashboard-id card-id channels]
  {:name         (mt/random-name)
   :dashboard_id dashboard-id
   :cards        [{:id card-id :include_csv false :include_xls false :dashboard_card_id nil}]
   :channels     channels})

(defn- request
  "Issue a request as `user` and return `{:status .. :body ..}` without asserting a status."
  [user method url body]
  (select-keys (mt/user-http-request-full-response user method url body) [:status :body]))

(defn- client-error? [{:keys [status]}]
  (<= 400 status 499))

(defn- stored-pulse-count [pulse-name]
  (t2/count :model/Pulse :name pulse-name))

(defmacro ^:private with-dashboard
  "Bind `dash-id` and `card-id` to a dashboard in the root collection holding one card (a count of venues), and
  `pulse-id` to an email subscription to it created by Rasta."
  [[dash-id card-id pulse-id] & body]
  `(mt/with-model-cleanup [:model/Pulse]
     (mt/with-temp [:model/Card          {~card-id :id} {:dataset_query (mt/mbql-query ~'venues {:aggregation [[:count]]})}
                    :model/Dashboard     {~dash-id :id} {:parameters [{:id "p1" :name "P" :slug "p" :type "category"}]}
                    :model/DashboardCard _#             {:dashboard_id ~dash-id :card_id ~card-id}]
       (let [~pulse-id (:id (mt/user-http-request :rasta :post 200 "pulse"
                                                  (subscription-body ~dash-id ~card-id
                                                                     [(daily-email-channel [{:id (mt/user->id :rasta)}])])))]
         ~@body))))

(defn- channel-types [pulse-id]
  (t2/select-fn-set :channel_type :model/PulseChannel :pulse_id pulse-id))

;;; ------------------------------------------- webhooks for non-admins ---------------------------------------------

(deftest non-admin-cannot-attach-webhook-test
  (testing "A non-admin cannot add an admin-configured webhook (`http` channel with a `channel_id`) to a
            subscription. `POST /api/notification/send` refuses the same thing with a 403."
    (with-dashboard [dash-id card-id pulse-id]
      (mt/with-temp [:model/Channel {webhook-id :id} {:type    :channel/http
                                                      :details {:url "https://example.com/hook" :auth-method :none}}]
        (let [http-channel {:enabled true :channel_type "http" :channel_id webhook-id :schedule_type "hourly"
                            :recipients []}]
          (testing "control: an admin may"
            (let [body (subscription-body dash-id card-id [http-channel])]
              (is (= 200 (:status (request :crowberto :post "pulse" body))))))
          (testing "POST /api/pulse"
            (let [body (subscription-body dash-id card-id [http-channel])
                  resp (request :rasta :post "pulse" body)]
              (is (= 403 (:status resp)))
              (is (zero? (stored-pulse-count (:name body))))))
          (testing "PUT /api/pulse/:id"
            (let [resp (request :rasta :put (str "pulse/" pulse-id)
                                {:channels [(daily-email-channel [{:id (mt/user->id :rasta)}]) http-channel]})]
              (is (= 403 (:status resp)))
              (is (= #{:email} (channel-types pulse-id)))))
          ;; The webhook channel renders only a card payload, which a test send without a `dashboard_id` produces.
          (testing "POST /api/pulse/test"
            (let [sent (pulse.test-util/with-captured-channel-send-messages!
                         (is (= 403 (:status (request :rasta :post "pulse/test"
                                                      (-> (subscription-body dash-id card-id [http-channel])
                                                          (dissoc :dashboard_id)
                                                          (assoc :alert_condition "rows")))))))]
              (is (empty? (:channel/http sent))))))))))

;;; ---------------------------------------------- unknown Slack channel --------------------------------------------

(deftest unknown-slack-channel-is-refused-test
  (testing "A Slack channel that is not in Metabase's Slack cache is refused with a 400, as MCP
            `subscription_write` and Metabot `create_dashboard_subscription` refuse it."
    (with-slack-configured
      (with-dashboard [dash-id card-id pulse-id]
        (let [slack-channel (fn [channel-name] {:enabled true :channel_type "slack" :schedule_type "hourly"
                                                :details {:channel channel-name} :recipients []})]
          (testing "control: a cached channel is accepted"
            (is (= 200 (:status (request :rasta :post "pulse"
                                         (subscription-body dash-id card-id [(slack-channel "#general")]))))))
          (testing "POST /api/pulse"
            (let [body (subscription-body dash-id card-id [(slack-channel "#no-such-channel")])
                  resp (request :rasta :post "pulse" body)]
              (is (= 400 (:status resp)))
              (is (zero? (stored-pulse-count (:name body))))))
          (testing "PUT /api/pulse/:id"
            (let [resp (request :rasta :put (str "pulse/" pulse-id)
                                {:channels [(slack-channel "#no-such-channel")]})]
              (is (= 400 (:status resp)))
              (is (= #{:email} (channel-types pulse-id)))))
          (testing "POST /api/pulse/test"
            (let [sent (pulse.test-util/with-captured-channel-send-messages!
                         (is (= 400 (:status (request :rasta :post "pulse/test"
                                                      (subscription-body dash-id card-id
                                                                         [(slack-channel "#no-such-channel")]))))))]
              (is (empty? (:channel/slack sent))))))))))

;;; ------------------------------------------------ invalid schedule -----------------------------------------------

(deftest invalid-schedule-is-a-400-test
  (testing "A schedule missing a field its type needs (`daily` without `schedule_hour`) is a 400, as in MCP
            `subscription_write`, not a 500 from the pulse-channel writer's `:pre` assertion."
    (with-dashboard [dash-id card-id pulse-id]
      (let [bad-channel (dissoc (daily-email-channel [{:id (mt/user->id :rasta)}]) :schedule_hour)]
        (testing "POST /api/pulse"
          (let [body (subscription-body dash-id card-id [bad-channel])
                resp (request :rasta :post "pulse" body)]
            (is (= 400 (:status resp)))
            (is (zero? (stored-pulse-count (:name body))))))
        (testing "PUT /api/pulse/:id"
          (is (= 400 (:status (request :rasta :put (str "pulse/" pulse-id) {:channels [bad-channel]})))))))))

;;; -------------------------------------- parameters without the feature -------------------------------------------

(deftest subscription-parameters-need-the-feature-test
  (testing "Without `dashboard-subscription-filters`, the send path ignores a subscription's `parameters`, so
            a write that sets them is refused with a 400, as MCP `subscription_write` refuses it."
    (mt/with-premium-features #{}
      (with-dashboard [dash-id card-id pulse-id]
        (let [params [{:id "p1" :name "P" :slug "p" :type "category" :value ["a"]}]
              email  (daily-email-channel [{:id (mt/user->id :rasta)}])]
          (testing "POST /api/pulse"
            (let [body (assoc (subscription-body dash-id card-id [email]) :parameters params)
                  resp (request :rasta :post "pulse" body)]
              (is (= 400 (:status resp)))
              (is (zero? (stored-pulse-count (:name body))))))
          (testing "PUT /api/pulse/:id"
            (let [resp (request :rasta :put (str "pulse/" pulse-id) {:parameters params})]
              (is (= 400 (:status resp)))
              (is (= [] (t2/select-one-fn :parameters :model/Pulse :id pulse-id)))))
          (testing "POST /api/pulse/test"
            (pulse.test-util/with-captured-channel-send-messages!
              (is (= 400 (:status (request :rasta :post "pulse/test"
                                           (assoc (subscription-body dash-id card-id [email])
                                                  :parameters params))))))))))))

;;; ------------------------------------------------ empty recipients -----------------------------------------------

(deftest empty-recipient-list-is-refused-test
  (testing "An email channel with no recipients delivers to nobody; it is refused with a 400, as MCP
            `subscription_write` refuses an empty recipient list."
    (with-dashboard [dash-id card-id pulse-id]
      (let [empty-email (daily-email-channel [])]
        (testing "POST /api/pulse"
          (let [body (subscription-body dash-id card-id [empty-email])
                resp (request :rasta :post "pulse" body)]
            (is (= 400 (:status resp)))
            (is (zero? (stored-pulse-count (:name body))))))
        (testing "PUT /api/pulse/:id"
          (is (= 400 (:status (request :rasta :put (str "pulse/" pulse-id) {:channels [empty-email]})))))
        (testing "POST /api/pulse/test"
          (pulse.test-util/with-captured-channel-send-messages!
            (is (= 400 (:status (request :rasta :post "pulse/test"
                                         (subscription-body dash-id card-id [empty-email])))))))))))
