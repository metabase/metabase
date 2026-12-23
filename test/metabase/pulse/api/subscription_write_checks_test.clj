(ns metabase.pulse.api.subscription-write-checks-test
  "Checks that every dashboard-subscription write path (`POST /api/pulse`, `PUT /api/pulse/:id`,
  `POST /api/pulse/test`) must run on the channels it is given: the request is refused with a 4xx, nothing is
  stored, and nothing is sent. Also the writes that store a subscription: they take only sealed write values, and
  store what the sealed value holds."
  (:require
   [clj-http.fake :as http-fake]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as slack]
   [metabase.events.core :as events]
   [metabase.events.hierarchy :as events.hierarchy]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.models :as models.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.pulse.api :as pulse.api]
   ;; `send-test-pulse!` is not exported by `metabase.pulse.api`
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.pulse.api.pulse :as api.pulse]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.models.pulse-channel-test :as pulse-channel-test]
   [metabase.pulse.stored :as stored]
   [metabase.pulse.test-util :as pulse.test-util]
   [metabase.pulse.write :as pulse.write]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.recognitum :as u.rec]
   [methodical.core :as methodical]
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

(defn- stored-pulse-count [pulse-name]
  (t2/count :model/Pulse :name pulse-name))

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(defmacro ^:private with-dashboard
  "Bind `dash-id` and `card-id` to a dashboard in the root collection holding one card (a count of venues), and
  `pulse-id` to an email subscription to it created by Rasta."
  [[dash-id card-id pulse-id] & body]
  `(mt/with-model-cleanup [:model/Pulse]
     (mt/with-temp [:model/Card          {~card-id :id} {:dataset_query (venues-count-query)}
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

(defn- slack-channel
  [details]
  {:enabled true :channel_type "slack" :schedule_type "hourly" :details details :recipients []})

(deftest slack-channel-missing-from-the-cache-is-accepted-test
  (testing "A Slack channel that is not in Metabase's cache, such as a private one, is accepted"
    (with-slack-configured
      (with-dashboard [dash-id card-id pulse-id]
        (let [channels [(slack-channel {:channel "#a-private-channel"})]
              body     (subscription-body dash-id card-id channels)]
          (is (= 200 (:status (request :rasta :post "pulse" body))))
          (is (= 200 (:status (request :rasta :put (str "pulse/" pulse-id) {:channels channels}))))
          (is (= #{:slack} (channel-types pulse-id)))
          (let [sent (pulse.test-util/with-captured-channel-send-messages!
                       (is (= 200 (:status (request :rasta :post "pulse/test" body)))))]
            (is (= 1 (count (:channel/slack sent))))))))))

(deftest restricted-user-cannot-redirect-a-slack-channel-by-its-channel-id-test
  (testing "A send prefers a Slack channel's channel_id to its name, so a new channel_id is a new Slack target"
    (with-slack-configured
      (with-dashboard [_dash-id _card-id pulse-id]
        (let [put!   (fn [channel-id]
                       (:status (request :rasta :put (str "pulse/" pulse-id)
                                         {:channels [(assoc (slack-channel {:channel "#general" :channel_id channel-id})
                                                            :id (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id :channel_type :slack))]})))
              stored #(t2/select-one-fn (comp :channel_id :details) :model/PulseChannel :pulse_id pulse-id)]
          (is (= 200 (put! "C3MJRZ9EUVA")))
          (mt/with-dynamic-fn-redefs [perms/sandboxed-or-impersonated-user? (constantly true)]
            (testing "control: an update that keeps the target"
              (is (= 200 (put! "C3MJRZ9EUVA"))))
            (is (= 403 (put! "C999")))
            (is (= "C3MJRZ9EUVA" (stored)))))))))

(deftest slack-destination-needs-slack-configured-test
  (testing "A subscription to a Slack channel is refused when Slack is no longer configured and Metabase still has its
            list of channels"
    (with-slack-configured
      (with-dashboard [dash-id card-id pulse-id]
        (let [channels [(slack-channel {:channel "#general"})]
              body     (subscription-body dash-id card-id channels)
              requests {"POST /api/pulse"      #(request :rasta :post "pulse" body)
                        "PUT /api/pulse/:id"   #(request :rasta :put (str "pulse/" pulse-id) {:channels channels})
                        "POST /api/pulse/test" #(request :rasta :post "pulse/test" body)}
              sent     (pulse.test-util/with-captured-channel-send-messages!
                         (mt/with-temporary-setting-values [channel.settings/slack-app-token nil]
                           (doseq [[path send-request] requests]
                             (testing path
                               (is (= {:status 400 :body "Slack is not configured."} (send-request)))))))]
          (is (empty? (:channel/slack sent)))
          (is (zero? (stored-pulse-count (:name body))))
          (is (= #{:email} (channel-types pulse-id)))
          (testing "control: with Slack configured"
            (pulse.test-util/with-captured-channel-send-messages!
              (doseq [[path send-request] requests]
                (testing path
                  (is (= 200 (:status (send-request)))))))))))))

;;; ---------------------------------------------- private Slack channel ---------------------------------------------

(defn- refresh-slack-cache-without-private-scope!
  "Refresh Metabase's Slack cache from a fake Slack that has the public channel `#general` and the private channel
  `#leadership`, for an app without the `groups:read` scope."
  []
  (http-fake/with-fake-routes
    {#"^https://slack\.com/api/auth\.test.*"
     (constantly {:status 200 :headers {"x-oauth-scopes" "channels:read,chat:write"} :body (json/encode {:ok true})})
     #"^https://slack\.com/api/conversations\.list.*"
     (fn [{:keys [query-string]}]
       {:status 200
        :body   (json/encode {:ok       true
                              :channels (cond-> [{:id "C3MJRZ9EUVA" :name "general"}]
                                          (str/includes? query-string "private_channel")
                                          (conj {:id "C0PRIVATE01" :name "leadership" :is_private true}))})})}
    (slack/refresh-channels-and-usernames!)))

(deftest private-slack-channel-missing-from-the-cache-is-accepted-test
  (testing "A subscription can name a private Slack channel that Metabase's Slack app may post to but may not list"
    (with-slack-configured
      (refresh-slack-cache-without-private-scope!)
      (with-dashboard [dash-id card-id _]
        (let [body      (fn [channel-name]
                          (subscription-body dash-id card-id
                                             [{:enabled true :channel_type "slack" :schedule_type "hourly"
                                               :details {:channel channel-name} :recipients []}]))
              test-send (fn [channel-name]
                          (let [response (atom nil)
                                sent     (pulse.test-util/with-captured-channel-send-messages!
                                           (reset! response (request :rasta :post "pulse/test" (body channel-name))))]
                            [@response (map :channel (:channel/slack sent))]))]
          (testing "premise: the cache holds the public channel only"
            (is (= ["#general"] (map :display-name (:channels (channel.settings/slack-cached-channels-and-usernames))))))
          (testing "control: the public channel"
            (is (= 200 (:status (request :rasta :post "pulse" (body "#general")))))
            (is (= [{:status 200 :body {:ok true}} ["#general"]] (test-send "#general"))))
          (testing "POST /api/pulse"
            (let [response (request :rasta :post "pulse" (body "#leadership"))]
              (is (= [200 "#leadership"]
                     [(:status response) (-> response :body :channels first :details :channel)]))))
          (testing "POST /api/pulse/test"
            (is (= [{:status 200 :body {:ok true}} ["#leadership"]] (test-send "#leadership")))))))))

;;; ------------------------------------------------ invalid schedule -----------------------------------------------

(deftest invalid-schedule-is-a-400-test
  (testing "A schedule missing a field its type needs (`daily` without `schedule_hour`) is a 400"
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

(deftest empty-channel-is-judged-by-id-test
  (testing "An update refuses an email channel with no recipient unless it keeps the id of a stored channel that
            had none. A stored empty channel of the same type does not excuse another one."
    (with-dashboard [_dash-id _card-id pulse-id]
      (let [rasta-id    (mt/user->id :rasta)
            ;; a channel whose recipients all unsubscribed by email link stays stored with none
            empty-id    (u.rec/with-unproven-write [:model/PulseChannel]
                          "test setup: a channel left with no recipients"
                          (t2/insert-returning-pk! :model/PulseChannel
                                                   {:pulse_id pulse-id :channel_type :email :schedule_type :daily
                                                    :schedule_hour 9 :details {} :enabled true}))
            rasta-chan  (t2/select-one-fn :id :model/PulseChannel :pulse_id pulse-id :id [:not= empty-id])
            with-id     (fn [id channel] (assoc channel :id id))
            rasta-email (daily-email-channel [{:id rasta-id}])
            put!        (fn [channels] (request :crowberto :put (str "pulse/" pulse-id) {:channels channels}))
            refused     {:status 400 :body "An email or Slack destination needs at least one recipient."}]
        (testing "control: both channels sent back with their ids"
          (is (= 200 (:status (put! [(with-id rasta-chan rasta-email) (with-id empty-id (daily-email-channel []))])))))
        (testing "an empty channel sent without its id"
          (is (= refused (put! [(with-id rasta-chan rasta-email) (daily-email-channel [])]))))
        (testing "a channel emptied while another stored channel is already empty"
          (is (= refused (put! [(with-id rasta-chan (daily-email-channel [])) (with-id empty-id (daily-email-channel []))]))))))))

;;; ------------------------------------------------ gates and stored values ----------------------------------------

(deftest webhook-channel-must-be-a-webhook-test
  (testing "A webhook channel of a subscription names a channel of the webhook type, as an alert's handler does"
    (with-dashboard [dash-id card-id pulse-id]
      (mt/with-temp [:model/Channel {slack-id :id}   {:type :channel/slack :details {:url "https://example.com"}}
                     :model/Channel {webhook-id :id} {:type :channel/http :details {:url "https://example.com/hook" :auth-method :none}}]
        (let [webhook (fn [channel-id] {:enabled true :channel_type "http" :channel_id channel-id :schedule_type "hourly"})
              refused {:status 400 :body "The destination's channel type doesn't match its channel."}]
          (testing "control: a webhook channel with a webhook"
            (is (= 200 (:status (request :crowberto :post "pulse" (subscription-body dash-id card-id [(webhook webhook-id)]))))))
          (testing "POST /api/pulse: a webhook channel with a Slack channel"
            (let [body (subscription-body dash-id card-id [(webhook slack-id)])]
              (is (= refused (request :crowberto :post "pulse" body)))
              (testing "stores no subscription"
                (is (zero? (stored-pulse-count (:name body)))))))
          (testing "PUT /api/pulse/:id: a webhook channel with a Slack channel"
            (testing "premise: the subscription has one email channel"
              (is (= #{:email} (channel-types pulse-id))))
            (is (= refused (request :crowberto :put (str "pulse/" pulse-id)
                                    {:channels [(daily-email-channel [{:id (mt/user->id :rasta)}]) (webhook slack-id)]})))
            (testing "leaves the stored channels as they were"
              (is (= #{:email} (channel-types pulse-id))))))))))

(deftest references-to-missing-rows-are-404s-test
  (testing "A subscription that names a question, a dashboard or a webhook that does not exist is a 404"
    (with-dashboard [dash-id card-id _]
      (let [missing Integer/MAX_VALUE
            email   [(daily-email-channel [{:id (mt/user->id :rasta)}])]
            webhook [{:enabled true :channel_type "http" :channel_id missing :schedule_type "hourly" :recipients []}]
            status  (fn [url body] (:status (request :crowberto :post url body)))]
        (testing "control: rows that exist"
          (is (= 200 (status "pulse" (subscription-body dash-id card-id email)))))
        (testing "POST /api/pulse"
          (is (= {:question 404 :dashboard 404 :webhook 404}
                 {:question  (status "pulse" (subscription-body dash-id missing email))
                  :dashboard (status "pulse" (subscription-body missing card-id email))
                  :webhook   (status "pulse" (subscription-body dash-id card-id webhook))})))
        (testing "POST /api/pulse/test"
          (is (= {:question 404 :webhook 404}
                 {:question (status "pulse/test" (subscription-body dash-id missing email))
                  :webhook  (status "pulse/test" (subscription-body dash-id card-id webhook))})))))))

(defn- channel-state
  "The stored channels of `pulse-id`, each with the user ids of its recipient rows, and the send triggers of `pulse-id`."
  [pulse-id]
  {:channels (set (for [channel (t2/select [:model/PulseChannel :id :channel_type :channel_id :details :schedule_type
                                            :schedule_hour]
                                           :pulse_id pulse-id)]
                    (assoc (into {} channel)
                           :user-ids (t2/select-fn-set :user_id :model/PulseChannelRecipient
                                                       :pulse_channel_id (:id channel)))))
   :triggers (pulse-channel-test/send-pulse-triggers pulse-id)})

(deftest update-keeps-the-type-and-webhook-of-each-kept-channel-test
  (testing "PUT /api/pulse/:id refuses a channel that keeps a stored channel's id with another type or another webhook,
            and changes nothing"
    (pulse-channel-test/with-send-pulse-setup!
      (with-slack-configured
        (with-dashboard [dash-id card-id _]
          (mt/with-temp [:model/Channel {hook-a :id} {:type :channel/http :details {:url "https://example.com/a" :auth-method :none}}
                         :model/Channel {hook-b :id} {:type :channel/http :details {:url "https://example.com/b" :auth-method :none}}]
            (let [slack       {:enabled true :channel_type "slack" :schedule_type "hourly" :details {:channel "#general"}}
                  webhook     (fn [hook] {:enabled true :channel_type "http" :channel_id hook :schedule_type "hourly"})
                  create!     (fn [user channel]
                                (:id (mt/user-http-request user :post 200 "pulse" (subscription-body dash-id card-id [channel]))))
                  slack-pulse (create! :rasta slack)
                  hook-pulse  (create! :crowberto (webhook hook-a))
                  slack-id    (t2/select-one-pk :model/PulseChannel :pulse_id slack-pulse)
                  hook-id     (t2/select-one-pk :model/PulseChannel :pulse_id hook-pulse)
                  refused     {:status 400 :body "A destination can't change its type or its webhook: remove it and add a new one."}]
              (testing "premise: each subscription has one channel of its type, and a send trigger"
                (is (= #{:slack} (channel-types slack-pulse)))
                (is (= #{:http} (channel-types hook-pulse)))
                (is (seq (:triggers (channel-state slack-pulse))))
                (is (seq (:triggers (channel-state hook-pulse)))))
              (testing "a kept Slack channel named as an email channel, with recipients and another schedule"
                (let [before (channel-state slack-pulse)]
                  (is (= refused (request :rasta :put (str "pulse/" slack-pulse)
                                          {:channels [(assoc (daily-email-channel [{:id (mt/user->id :lucky)}
                                                                                   {:email "outsider@example.com"}])
                                                             :id slack-id
                                                             :details {:channel "#general"})]})))
                  (testing "leaves the row, its recipients and its trigger as they were"
                    (is (= before (channel-state slack-pulse))))))
              (testing "a kept webhook channel with another webhook and another schedule"
                (let [before (channel-state hook-pulse)]
                  (is (= refused (request :crowberto :put (str "pulse/" hook-pulse)
                                          {:channels [(assoc (webhook hook-b) :id hook-id :schedule_type "daily" :schedule_hour 9)]})))
                  (testing "leaves the row and its trigger as they were"
                    (is (= before (channel-state hook-pulse))))))
              (testing "control: a kept channel with its own type and webhook and a new schedule"
                (let [before (channel-state slack-pulse)]
                  (is (= 200 (:status (request :rasta :put (str "pulse/" slack-pulse)
                                               {:channels [(assoc slack :id slack-id :schedule_type "daily" :schedule_hour 9)]}))))
                  (is (=? [{:id slack-id :channel_type :slack :schedule_type :daily :schedule_hour 9}]
                          (vec (:channels (channel-state slack-pulse)))))
                  (is (not= (:triggers before) (:triggers (channel-state slack-pulse)))))
                (is (= 200 (:status (request :crowberto :put (str "pulse/" hook-pulse)
                                             {:channels [(assoc (webhook hook-a) :id hook-id :schedule_type "daily" :schedule_hour 10)]}))))
                (is (=? [{:id hook-id :channel_type :http :channel_id hook-a :schedule_hour 10}]
                        (vec (:channels (channel-state hook-pulse))))))
              (testing "control: a channel removed and a channel of another type added in one request"
                (is (= 200 (:status (request :rasta :put (str "pulse/" slack-pulse)
                                             {:channels [(daily-email-channel [{:id (mt/user->id :rasta)}])]}))))
                (let [[channel :as channels] (vec (:channels (channel-state slack-pulse)))]
                  (is (= 1 (count channels)))
                  (is (=? {:channel_type :email :user-ids #{(mt/user->id :rasta)}} channel))
                  (is (not= slack-id (:id channel))))))))))))

(deftest test-send-webhook-channel-must-be-a-webhook-test
  (testing "POST /api/pulse/test refuses a webhook channel that names a channel of another type"
    (with-dashboard [dash-id card-id _]
      (mt/with-temp [:model/Channel {slack-id :id}   {:type :channel/slack :details {:url "https://example.com"}}
                     :model/Channel {webhook-id :id} {:type :channel/http :details {:url "https://example.com/hook" :auth-method :none}}]
        (let [test-send (fn [channel-id]
                          (request :crowberto :post "pulse/test"
                                   (-> (subscription-body dash-id card-id [{:enabled true :channel_type "http" :channel_id channel-id
                                                                            :schedule_type "hourly" :recipients []}])
                                       (dissoc :dashboard_id)
                                       (assoc :alert_condition "rows"))))]
          (testing "control: a webhook channel with a webhook"
            (pulse.test-util/with-captured-channel-send-messages!
              (is (= 200 (:status (test-send webhook-id))))))
          (testing "a webhook channel with a Slack channel"
            (let [sent (pulse.test-util/with-captured-channel-send-messages!
                         (is (= {:status 400 :body "The destination's channel type doesn't match its channel."}
                                (test-send slack-id))))]
              (is (empty? (:channel/http sent))))))))))

(deftest missing-user-id-is-refused-like-a-hidden-user-test
  (testing "A recipient id that names no user is a 403 for an actor who is not an admin, like the id of a user the actor
            may not see"
    (with-dashboard [dash-id card-id _]
      (mt/with-temp [:model/User {inactive-id :id} {:is_active false}]
        (is (= {:status 403 :body "You can't add one of these recipients."}
               (request :rasta :post "pulse" (subscription-body dash-id card-id [(daily-email-channel [{:id 2147483000}])]))))
        (testing "control: an inactive user the actor may see"
          (is (= {:status 400 :body "A recipient is not an active user."}
                 (request :rasta :post "pulse" (subscription-body dash-id card-id [(daily-email-channel [{:id inactive-id}])])))))))))

(deftest test-send-refuses-a-deactivated-recipient-test
  (testing "POST /api/pulse/test that names a deactivated user is a 400, and sends nothing"
    (with-dashboard [dash-id card-id _]
      (mt/with-temp [:model/User active   {}
                     :model/User inactive {:is_active false}]
        (mt/with-fake-inbox
          (let [test-send (fn [user]
                            (let [response (atom nil)
                                  sent     (pulse.test-util/with-captured-channel-send-messages!
                                             (reset! response (request :crowberto :post "pulse/test"
                                                                       (subscription-body dash-id card-id
                                                                                          [(daily-email-channel [(select-keys user [:id :email])])]))))]
                              [@response (count (:channel/email sent))]))]
            (testing "control: an active user"
              (is (= [{:status 200 :body {:ok true}} 1] (test-send active))))
            (is (= [{:status 400 :body "A recipient is not an active user."} 0] (test-send inactive)))))))))

(deftest test-send-address-must-match-user-test
  (testing "POST /api/pulse/test refuses an address next to a user id that is not that user's address"
    (with-dashboard [dash-id card-id _]
      (let [rasta (mt/user->id :rasta)]
        (mt/with-fake-inbox
          (is (= {:status 403 :body (str "Wrong email address for User " rasta ".")}
                 (request :rasta :post "pulse/test"
                          (subscription-body dash-id card-id [(daily-email-channel [{:id rasta :email "someone-else@example.com"}])]))))
          (testing "control: the user's own address"
            (is (= 200 (:status (request :rasta :post "pulse/test"
                                         (subscription-body dash-id card-id [(daily-email-channel [{:id rasta :email "rasta@metabase.com"}])])))))))))))

(deftest test-send-checks-every-address-of-a-user-test
  (testing "POST /api/pulse/test checks each address the request gives for a user, also when it names the user twice"
    (with-dashboard [dash-id card-id _]
      (let [rasta (mt/user->id :rasta)
            wrong {:id rasta :email "someone-else@example.com"}
            own   {:id rasta :email "rasta@metabase.com"}]
        (doseq [recipients [[wrong own] [own wrong]]]
          (let [sent (pulse.test-util/with-captured-channel-send-messages!
                       (is (= {:status 403 :body (str "Wrong email address for User " rasta ".")}
                              (request :rasta :post "pulse/test"
                                       (subscription-body dash-id card-id [(daily-email-channel recipients)])))))]
            (is (empty? (:channel/email sent)))))))))

(deftest test-send-checks-each-address-given-for-a-user-test
  (testing "POST /api/pulse/test checks every address given for a user id, also when the request gives the id twice"
    (with-dashboard [dash-id card-id _]
      (let [rasta     (mt/user->id :rasta)
            own       {:id rasta :email "rasta@metabase.com"}
            other     {:id rasta :email "someone-else@example.com"}
            refused   {:status 403 :body (str "Wrong email address for User " rasta ".") :sent-to #{}}
            test-send (fn [recipients]
                        (mt/with-fake-inbox
                          (assoc (request :rasta :post "pulse/test"
                                          (subscription-body dash-id card-id [(daily-email-channel recipients)]))
                                 :sent-to (set (keys @mt/inbox)))))]
        (testing "control: the user's own address"
          (is (= {:status 200 :body {:ok true} :sent-to #{"rasta@metabase.com"}} (test-send [own]))))
        (testing "control: the other address last"
          (is (= refused (test-send [own other]))))
        (testing "the other address first"
          (is (= refused (test-send [other own]))))))))

(deftest refused-write-does-not-depend-on-the-values-given-test
  (testing "PUT /api/pulse/:id by a user who may neither read nor edit the subscription gets the same refusal whatever
            the request holds"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection    {coll-id :id}    {}
                     :model/Card          {card-id :id}    {:collection_id coll-id :dataset_query (venues-count-query)}
                     :model/Card          {other-card :id} {:collection_id coll-id :dataset_query (venues-count-query)}
                     :model/Dashboard     {dash-id :id}    {:collection_id coll-id}
                     :model/DashboardCard _                {:dashboard_id dash-id :card_id card-id}]
        (mt/with-model-cleanup [:model/Pulse]
          (let [rasta      (mt/user->id :rasta)
                pulse-url  (str "pulse/" (:id (mt/user-http-request :crowberto :post 200 "pulse"
                                                                    (subscription-body dash-id card-id
                                                                                       [(daily-email-channel [{:id rasta}])]))))
                channel-id (t2/select-one-pk :model/PulseChannel :pulse_id (parse-long (subs pulse-url 6)))
                refused    {:status 403 :body "You don't have permissions to do that."}
                with-card  (fn [id] {:cards [{:id id :include_csv false :include_xls false :dashboard_card_id nil}]})
                with-email (fn [email]
                             {:channels [(assoc (daily-email-channel [{:id rasta :email email}]) :id channel-id)]})]
            (testing "premise: Lucky cannot read the subscription"
              (mt/user-http-request :lucky :get 403 pulse-url))
            (testing "control: its creator may write it"
              (is (= 200 (:status (request :crowberto :put pulse-url (with-email "rasta@metabase.com"))))))
            (testing "control: a rename"
              (is (= refused (request :lucky :put pulse-url {:name "New name"}))))
            (testing "a question"
              (is (= {:on-the-subscription refused :not-on-it refused}
                     {:on-the-subscription (request :lucky :put pulse-url (with-card card-id))
                      :not-on-it           (request :lucky :put pulse-url (with-card other-card))})))
            (testing "a recipient's address"
              (is (= {:the-recipients-own refused :another refused}
                     {:the-recipients-own (request :lucky :put pulse-url (with-email "rasta@metabase.com"))
                      :another            (request :lucky :put pulse-url (with-email "someone-else@example.com"))})))))))))

;;; -------------------------------------- what an update leaves as it is stored -------------------------------------

(deftest rename-leaves-the-stored-recipients-test
  (testing "PUT /api/pulse/:id with only a name leaves the subscription's stored recipients, active or not"
    (with-dashboard [dash-id card-id _]
      (mt/with-temp [:model/User {recipient-id :id} {}]
        (let [pulse-id   (:id (mt/user-http-request :rasta :post 200 "pulse"
                                                    (subscription-body dash-id card-id
                                                                       [(daily-email-channel [{:id (mt/user->id :rasta)}
                                                                                              {:id recipient-id}])])))
              channel-id (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id)
              recipients #(t2/select-fn-set (juxt :id :user_id) :pulse_channel_recipient :pulse_channel_id channel-id)
              stored     (recipients)
              rename     #(mt/user-http-request :rasta :put 200 (str "pulse/" pulse-id) {:name %})]
          (testing "premise: both recipients are stored"
            (is (= #{(mt/user->id :rasta) recipient-id} (into #{} (map second) stored))))
          (testing "control: both are active"
            (rename "First name")
            (is (= stored (recipients))))
          (testing "one is inactive"
            (t2/update! :core_user :id recipient-id {:is_active false})
            (rename "Second name")
            (is (= stored (recipients)))))))))

;;; ------------------------------------------- the dashboard of a test send -------------------------------------------

(deftest test-send-refuses-a-dashboard-the-sender-cannot-read-test
  (testing "POST /api/pulse/test of a dashboard the sender cannot read is a 403 and sends nothing of the dashboard; an
            id that names no dashboard gets the same answer"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-fake-inbox
        (mt/with-temp [:model/Collection    admin-coll        {}
                       :model/Collection    rasta-coll        {}
                       :model/Dashboard     {hidden-dash :id} {:name          "HiddenName"
                                                               :description   "HiddenDescription"
                                                               :collection_id (:id admin-coll)}
                       :model/DashboardTab  {tab-one :id}     {:dashboard_id hidden-dash :name "HiddenTabOne" :position 0}
                       :model/DashboardTab  {tab-two :id}     {:dashboard_id hidden-dash :name "HiddenTabTwo" :position 1}
                       :model/DashboardCard _                 {:dashboard_id           hidden-dash
                                                               :dashboard_tab_id       tab-one
                                                               :visualization_settings {:virtual_card {:display "text"}
                                                                                        :text         "HiddenTextCard"}}
                       :model/DashboardCard _                 {:dashboard_id           hidden-dash
                                                               :dashboard_tab_id       tab-two
                                                               :visualization_settings {:virtual_card {:display "heading"}
                                                                                        :text         "HiddenHeading"}}
                       :model/Dashboard     {rasta-dash :id}  {:name "RastaName" :collection_id (:id rasta-coll)}
                       :model/Card          {rasta-card :id}  {:collection_id (:id rasta-coll) :dataset_query (venues-count-query)}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) rasta-coll)
          (let [missing   Integer/MAX_VALUE
                test-send (fn [dash-id]
                            (let [response (atom nil)
                                  sent     (pulse.test-util/with-captured-channel-send-messages!
                                             (reset! response (request :rasta :post "pulse/test"
                                                                       (subscription-body dash-id rasta-card
                                                                                          [(daily-email-channel [{:email "outsider@example.com"}])]))))]
                              [@response (pr-str (:channel/email sent))]))]
            (testing "premise: Rasta cannot read the dashboard, and no dashboard has the missing id"
              (mt/user-http-request :rasta :get 403 (str "dashboard/" hidden-dash))
              (is (not (t2/exists? :model/Dashboard :id missing))))
            (testing "control: a test send of a dashboard the sender reads"
              (let [[response email] (test-send rasta-dash)]
                (is (= {:status 200 :body {:ok true}} response))
                (is (str/includes? email "RastaName"))))
            (testing "a dashboard the sender cannot read"
              (let [[response email] (test-send hidden-dash)]
                (is (= {:status 403 :body "You don't have permissions to do that."} response))
                (doseq [word ["HiddenName" "HiddenDescription" "HiddenTextCard" "HiddenHeading" "HiddenTabOne" "HiddenTabTwo"]]
                  (is (not (str/includes? email word)) word))))
            (testing "an id that names no dashboard"
              (is (= (first (test-send hidden-dash)) (first (test-send missing)))))))))))

(deftest test-send-refuses-a-card-the-sender-cannot-read-test
  (testing "POST /api/pulse/test with a question the sender cannot read is a 403 and sends nothing, also when the
            question is on a dashboard that the sender reads"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-fake-inbox
        (mt/with-temp [:model/Collection    rasta-coll         {}
                       :model/Collection    admin-coll         {}
                       :model/Card          {rasta-card :id}   {:collection_id (:id rasta-coll) :dataset_query (venues-count-query)}
                       :model/Card          {hidden-card :id}  {:collection_id (:id admin-coll) :dataset_query (venues-count-query)}
                       :model/Dashboard     {dash-id :id}      {:collection_id (:id rasta-coll)}
                       :model/DashboardCard _                  {:dashboard_id dash-id :card_id hidden-card}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) rasta-coll)
          (let [test-send (fn [card-id]
                            (let [response (atom nil)
                                  sent     (pulse.test-util/with-captured-channel-send-messages!
                                             (reset! response (request :rasta :post "pulse/test"
                                                                       (subscription-body dash-id card-id
                                                                                          [(daily-email-channel [{:email "outsider@example.com"}])]))))]
                              [@response (count (:channel/email sent))]))]
            (testing "premise: Rasta reads the dashboard and not the question"
              (mt/user-http-request :rasta :get 200 (str "dashboard/" dash-id))
              (mt/user-http-request :rasta :get 403 (str "card/" hidden-card)))
            (testing "control: a question the sender reads"
              (is (= [{:status 200 :body {:ok true}} 1] (test-send rasta-card))))
            (is (= [{:status 403 :body "You can't view one of the subscription's questions, or you can't download the results that its attachment needs."} 0]
                   (test-send hidden-card)))))))))

(defn- refusal
  "The status code and message of the `ExceptionInfo` that `thunk` throws, or `:no-throw`."
  [thunk]
  (try (thunk) :no-throw
       (catch clojure.lang.ExceptionInfo e
         [(:status-code (ex-data e)) (ex-message e)])))

(defn- own-refusal
  "[[refusal]] of `thunk` with no schema enforced on an argument, as in production: what the function itself refuses."
  [thunk]
  (mu/disable-enforcement (refusal thunk)))

(deftest write-functions-take-sealed-values-test
  (testing "The write functions refuse with a 500 a plain map, a draft, and a sealed value of another type"
    (with-dashboard [dash-id card-id pulse-id]
      (mt/with-current-user (mt/user->id :rasta)
        (let [actor         (models.notification/current-viewer)
              body          (assoc (subscription-body dash-id card-id [(daily-email-channel [{:id (mt/user->id :rasta)}])])
                                   :creator_id (mt/user->id :rasta))
              create-draft  (pulse.api/create-draft body actor)
              create        (pulse.write/seal! create-draft)
              update        (pulse.write/seal! (pulse.api/update-draft (models.pulse/retrieve-pulse pulse-id) {:name "renamed"} actor))
              stored-pulse  (pulse.write/stored create)
              status        (pulse.write/status-changes [{:id pulse-id :archived true}] nil)
              channel-id    (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id)
              email-change  (pulse.write/email-change channel-id [] ["a@example.com"])
              dashboard     (u.rec/seal! (stored/dashboard-sync-draft {dash-id {:name "Moved" :collection_id nil}})
                                         stored/messages)
              synced        (u.rec/seal! (stored/synced-cards-draft
                                          [{:card_id           card-id
                                            :pulse_id          pulse-id
                                            :dashboard_card_id (t2/select-one-pk :model/DashboardCard :dashboard_id dash-id)
                                            :position          9}])
                                         stored/messages)
              a-subscription "Expected a sealed metabase.pulse.write.SubscriptionWrite, not "
              rows          #(mapv (fn [model] (t2/count model)) [:model/Pulse :model/PulseCard :model/PulseChannel])
              before        (rows)]
          (doseq [[function type-name other] [[#(models.pulse/create-pulses! [%]) "metabase.pulse.write.SubscriptionWrite" status]
                                              [models.pulse/update-pulse! "metabase.pulse.write.SubscriptionWrite" status]
                                              [models.pulse/update-pulses! "metabase.pulse.write.PulseStatusChanges" update]
                                              [models.pulse/update-pulse-channel-details! "metabase.pulse.write.ChannelEmailChange" status]
                                              [models.pulse/update-pulses-for-dashboards! "metabase.pulse.stored.DashboardSync" synced]
                                              [models.pulse/append-pulse-cards! "metabase.pulse.stored.SyncedCards" dashboard]]]
            (testing type-name
              (is (= [500 (str "Expected a sealed " type-name ", not a clojure.lang.PersistentArrayMap")]
                     (own-refusal #(function {}))))
              (is (= [500 (str "Expected a sealed " type-name ", not a draft: seal it with rek/seal")]
                     (own-refusal #(function create-draft))))
              (is (= [500 (str "Expected a sealed " type-name ", not a " (.getName (class other)))]
                     (own-refusal #(function other))))))
          (testing "a stored subscription alone is not a write"
            (is (= [500 (str a-subscription "a metabase.pulse.stored.StoredPulse")]
                   (own-refusal #(models.pulse/create-pulses! [stored-pulse])))))
          (testing "one value of a list that is not sealed refuses the list"
            (is (= [500 (str a-subscription "a clojure.lang.PersistentArrayMap")]
                   (own-refusal #(models.pulse/create-pulses! [create {}])))))
          (testing "a write of an existing subscription does not create, and a write of a new one does not update"
            (is (= [500 "Expected a write of a new subscription, not of an existing one"]
                   (own-refusal #(models.pulse/create-pulses! [update]))))
            (is (= [500 "Expected a write of an existing subscription, not of a new one"]
                   (own-refusal #(models.pulse/update-pulse! create)))))
          (is (= before (rows)))
          (testing "control: each function writes the sealed value of its type"
            (is (=? [{:id pos-int?}] (models.pulse/create-pulses! [create])))
            (is (nil? (models.pulse/update-pulse! update)))
            (is (= "renamed" (t2/select-one-fn :name :model/Pulse :id pulse-id)))
            (is (nil? (models.pulse/update-pulses-for-dashboards! dashboard)))
            (is (= "Moved" (t2/select-one-fn :name :model/Pulse :id pulse-id)))
            (is (nil? (models.pulse/append-pulse-cards! synced)))
            (is (t2/exists? :model/PulseCard :pulse_id pulse-id :position 9))
            (is (nil? (models.pulse/update-pulse-channel-details! email-change)))
            (is (= ["a@example.com"] (:emails (t2/select-one-fn :details :model/PulseChannel :id channel-id))))
            (is (nil? (models.pulse/update-pulses! status)))
            (is (true? (t2/select-one-fn :archived :model/Pulse :id pulse-id)))))))))

(deftest direct-writes-of-the-alert-and-subscription-models-throw-test
  (testing "An insert or update of an alert or subscription model outside its write functions throws"
    (with-dashboard [_dash-id _card-id pulse-id]
      (notification.tu/with-card-notification
        [{[subscription] :subscriptions [handler] :handlers :as alert}
         {:subscriptions [{:type :notification-subscription/cron :cron_schedule "0 0 9 * * ? *"}]
          :handlers      [{:channel_type :channel/email
                           :recipients   [{:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}]
        (let [lucky         (mt/user->id :lucky)
              pulse-card-id (t2/select-one-pk :model/PulseCard :pulse_id pulse-id)
              channel-id    (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id)
              recipient-id  (t2/select-one-pk :model/PulseChannelRecipient :pulse_channel_id channel-id)]
          (doseq [[model id changes]
                  [[:model/Notification             (:id alert)                         {:active false}]
                   [:model/NotificationCard         (:payload_id alert)                 {:send_once true}]
                   [:model/NotificationSubscription (:id subscription)                  {:cron_schedule "0 0 10 * * ? *"}]
                   [:model/NotificationHandler      (:id handler)                       {:active false}]
                   [:model/NotificationRecipient    (:id (first (:recipients handler))) {:user_id lucky}]
                   [:model/Pulse                    pulse-id                            {:name "New name"}]
                   [:model/PulseCard                pulse-card-id                       {:position 5}]
                   [:model/PulseChannel             channel-id                          {:enabled false}]
                   [:model/PulseChannelRecipient    recipient-id                        {:user_id lucky}]]
                  :let [row (t2/select-one model :id id)]]
            (testing model
              (testing "premise: the row is stored"
                (is (some? row)))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is a proven model"
                                    (t2/insert! model (dissoc (into {} row) :id :entity_id))))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"is a proven model"
                                    (t2/update! model :id id changes))))))))))

(deftest api-functions-take-sealed-write-values-test
  (testing "The API functions refuse with a 500 a value that is not a sealed write of the kind they take"
    (with-dashboard [dash-id card-id _]
      (mt/with-current-user (mt/user->id :rasta)
        (let [actor   (models.notification/current-viewer)
              body    (assoc (subscription-body dash-id card-id [(daily-email-channel [{:id (mt/user->id :rasta)}])])
                             :creator_id (mt/user->id :rasta))
              create  (pulse.write/seal! (pulse.api/create-draft body actor))
              stored  #(t2/count :model/Pulse :name (:name body))]
          (is (= [500 "Expected a sealed metabase.pulse.write.SubscriptionWrite, not a clojure.lang.PersistentArrayMap"]
                 (refusal #(pulse.api/create-pulse! {}))))
          (is (= [500 "Expected a sealed metabase.pulse.write.SubscriptionWrite, not a clojure.lang.PersistentArrayMap"]
                 (mu/disable-enforcement (refusal #(pulse.api/update-pulse! {})))))
          (is (= [500 "Expected a write of an existing subscription, not of a new one"]
                 (refusal #(pulse.api/update-pulse! create))))
          (is (= [500 "Expected a sealed metabase.pulse.write.TestSend, not a metabase.pulse.write.SubscriptionWrite"]
                 (refusal #(api.pulse/send-test-pulse! create))))
          (is (zero? (stored)))
          (testing "control: the sealed write of a new subscription is created"
            (let [pulse  (pulse.api/create-pulse! create)
                  update (pulse.write/seal! (pulse.api/update-draft (models.pulse/retrieve-pulse (:id pulse)) {:name "renamed"} actor))]
              (is (= 1 (stored)))
              (testing "a write of an existing subscription is refused as a create"
                (is (= [500 "Expected a write of a new subscription, not of an existing one"]
                       (refusal #(pulse.api/create-pulse! update))))
                (is (= 1 (stored)))))))))))

(deftest stored-subscription-is-written-as-sealed-test
  (testing "The recipients and the schedule of a subscription are the ones of its sealed value"
    (with-dashboard [dash-id card-id _]
      (let [pulse (pulse.test-util/create-pulse! (subscription-body dash-id card-id [(assoc (daily-email-channel [{:id (mt/user->id :rasta)} {:email "x@example.com"}])
                                                                                            :schedule_type "hourly"
                                                                                            :schedule_hour 12)]))
            channel (t2/select-one :model/PulseChannel :pulse_id (:id pulse))]
        (is (= {:schedule_type :hourly :schedule_hour nil :details {:emails ["x@example.com"]}}
               (select-keys channel [:schedule_type :schedule_hour :details])))
        (is (= #{(mt/user->id :rasta)}
               (t2/select-fn-set :user_id :model/PulseChannelRecipient :pulse_channel_id (:id channel))))))))

(deftest update-keeps-columns-another-writer-changed-test
  (testing "An update writes only the columns it changes: a change that another writer commits after the update read
            the subscription, and before it writes, stays"
    (with-dashboard [dash-id _ pulse-id]
      (mt/with-temp [:model/Collection {collection-id :id} {}]
        ;; an admin, who may edit the subscription in the collection the sync moves it to
        (mt/with-current-user (mt/user->id :crowberto)
          (let [actor   (models.notification/current-viewer)
                ;; `:archived` as the PUT endpoint's schema adds it to a request that does not name it
                draft   #(pulse.api/update-draft (models.pulse/retrieve-pulse pulse-id) {:skip_if_empty % :archived false} actor)
                columns #(select-keys (t2/select-one :model/Pulse :id pulse-id) [:name :collection_id :archived :skip_if_empty])]
            (testing "the dashboard sync renames the subscription and moves it with its dashboard"
              (let [update (draft true)]
                (models.pulse/update-pulses-for-dashboards!
                 (u.rec/seal! (stored/dashboard-sync-draft {dash-id {:name "Moved" :collection_id collection-id}})
                              stored/messages))
                (is (= {:name "Moved" :collection_id collection-id :archived false :skip_if_empty false} (columns)))
                (pulse.api/update-pulse! (pulse.write/seal! update))
                (is (= {:name "Moved" :collection_id collection-id :archived false :skip_if_empty true} (columns)))))
            (testing "a status write archives the subscription"
              (let [update (draft false)]
                (models.pulse/update-pulses! (pulse.write/status-changes [{:id pulse-id :archived true}] nil))
                (is (= {:name "Moved" :collection_id collection-id :archived true :skip_if_empty true} (columns)))
                (pulse.api/update-pulse! (pulse.write/seal! update))
                (is (= {:name "Moved" :collection_id collection-id :archived true :skip_if_empty false} (columns)))))))))))

(deftest update-that-names-no-channels-leaves-them-test
  (testing "An update that names no channels writes none: a person who unsubscribed after the update read the subscription stays unsubscribed"
    (doseq [updates [{:name "Renamed"} {:archived true}]]
      (testing (pr-str updates)
        (with-dashboard [_dash-id _card-id pulse-id]
          (mt/with-current-user (mt/user->id :crowberto)
            (let [actor      (models.notification/current-viewer)
                  update!    #(pulse.api/update-pulse! (pulse.write/seal! %))
                  draft      #(pulse.api/update-draft (models.pulse/retrieve-pulse pulse-id) % actor)
                  recipients #(t2/select-fn-set :user_id :model/PulseChannelRecipient
                                                :pulse_channel_id (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id))]
              (update! (draft {:channels [(daily-email-channel [{:id (mt/user->id :rasta)} {:id (mt/user->id :lucky)}])]}))
              (let [stale (draft updates)]
                (mt/user-http-request :lucky :delete 204 (format "pulse/%d/subscription" pulse-id))
                (is (= #{(mt/user->id :rasta)} (recipients)))
                (update! stale)
                (is (= #{(mt/user->id :rasta)} (recipients)))
                (is (=? updates (t2/select-one :model/Pulse :id pulse-id)))
                (is (= (not (:archived updates))
                       (t2/select-one-fn :enabled :model/PulseChannel :pulse_id pulse-id)))))))))))

(deftest update-with-the-same-recipients-in-another-order-leaves-the-channels-test
  (testing "An update that names the recipients of a channel in another order writes no channels: an archive that commits
            after the update read the subscription keeps them disabled"
    (with-dashboard [_dash-id _card-id pulse-id]
      (mt/with-current-user (mt/user->id :crowberto)
        (let [actor    (models.notification/current-viewer)
              ids      [(mt/user->id :rasta) (mt/user->id :lucky)]
              update!  #(pulse.api/update-pulse! (pulse.write/seal! %))
              existing #(models.pulse/retrieve-pulse pulse-id)
              enabled? #(t2/select-one-fn :enabled :model/PulseChannel :pulse_id pulse-id)]
          (update! (pulse.api/update-draft (existing) {:channels [(daily-email-channel (map #(hash-map :id %) ids))]} actor))
          (let [stale (pulse.api/update-draft (existing)
                                              {:name "Renamed" :channels (map #(update % :recipients reverse) (:channels (existing)))}
                                              actor)]
            (is (true? (enabled?)))
            (models.pulse/update-pulses! (pulse.write/status-changes [{:id pulse-id :archived true}] nil))
            (is (false? (enabled?)))
            (update! stale)
            (is (= "Renamed" (t2/select-one-fn :name :model/Pulse :id pulse-id)))
            (is (false? (enabled?)))))))))

(deftest update-by-a-user-who-may-not-edit-says-nothing-else-test
  (testing "PUT /api/pulse/:id answers every update by a user who may not edit the subscription alike"
    (with-dashboard [_dash-id _card-id pulse-id]
      (doseq [updates [{:name "Renamed"}
                       {:cards [{:id Integer/MAX_VALUE :include_csv false :include_xls false :dashboard_card_id nil}]}
                       {:channels [(daily-email-channel [{:id (mt/user->id :rasta) :email "someone-else@example.com"}])]}]]
        (testing (pr-str updates)
          (is (= {:status 403 :body "You don't have permissions to do that."}
                 (request :lucky :put (str "pulse/" pulse-id) updates))))))))

(def ^:private open-in-subscriber
  "Whether `:model/Pulse` was open in each call of the subscriber below, by topic."
  (atom {}))

(events.hierarchy/derive! ::pulse-written :metabase/event)
(run! #(events.hierarchy/derive! % ::pulse-written) [:event/pulse-create :event/pulse-update])

(methodical/defmethod events/publish-event! ::pulse-written
  [topic _event]
  (swap! open-in-subscriber update topic (fnil conj #{}) (u.rec/open? :model/Pulse)))

(deftest subscribers-of-a-write-find-the-models-closed-test
  (testing "The events of a write run their subscribers with the models closed, which only the sealed value opened"
    (reset! open-in-subscriber {})
    (with-dashboard [_dash-id _card-id pulse-id]
      (is (= 200 (:status (request :rasta :put (str "pulse/" pulse-id) {:name "Renamed"}))))
      (is (= {:event/pulse-create #{false} :event/pulse-update #{false}} @open-in-subscriber)))))

;;; ------------------------------------------ the actor is the current user ------------------------------------------

(defn- seal-as!
  "The ex-data of the HTTP error of sealing `draft` with `user` bound as the current user (nil: no user), or `:sealed`."
  [user draft]
  (try (if user
         (mt/with-current-user (mt/user->id user) (pulse.write/seal! draft))
         (pulse.write/seal! draft))
       :sealed
       (catch clojure.lang.ExceptionInfo e
         (ex-data e))))

(deftest test-send-takes-no-saved-subscription-test
  (testing "A test send of a subscription that carries the id of a saved one does not seal"
    (with-dashboard [dash-id card-id pulse-id]
      (let [actor (mt/with-current-user (mt/user->id :crowberto) (models.notification/current-viewer))
            body  (assoc (subscription-body dash-id card-id [(daily-email-channel [{:id (mt/user->id :crowberto)}])])
                         :creator_id (mt/user->id :crowberto))]
        (testing "control: a subscription with no id seals"
          (is (= :sealed (seal-as! :crowberto (pulse.write/test-draft actor body)))))
        (is (=? {:status-code 400
                 :failures    {::pulse.write/unsaved some?}}
                (seal-as! :crowberto (pulse.write/test-draft actor (assoc body :id pulse-id)))))))))

(deftest subscription-writes-check-that-the-actor-is-the-current-user-test
  (testing "A draft built for Crowberto seals only with Crowberto bound as the current user"
    (with-dashboard [dash-id card-id _]
      (let [actor  (mt/with-current-user (mt/user->id :crowberto) (models.notification/current-viewer))
            body   (assoc (subscription-body dash-id card-id [(daily-email-channel [{:id (mt/user->id :crowberto)}])])
                          :creator_id (mt/user->id :crowberto))
            drafts {"SubscriptionWrite" #(pulse.api/create-draft body actor)
                    "TestSend"          #(pulse.write/test-draft actor body)}]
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
                      (seal-as! nil (draft)))))))))))

(deftest wrong-address-message-shows-the-user-id-without-separators-test
  (is (= "Wrong email address for User 1234567."
         (:body (mt/with-temp [:model/User {user-id :id} {:id 1234567}]
                  (with-dashboard [dash-id card-id _]
                    (request :crowberto :post "pulse"
                             (subscription-body dash-id card-id [(daily-email-channel [{:id user-id :email "someone-else@example.com"}])]))))))))

(deftest write-address-must-match-user-test
  (testing "POST /api/pulse and PUT /api/pulse/:id refuse an address next to a user id that is not that user's address"
    (with-dashboard [dash-id card-id pulse-id]
      (let [rasta  (mt/user->id :rasta)
            wrong  [(daily-email-channel [{:id rasta :email "someone-else@example.com"}])]
            own    [(daily-email-channel [{:id rasta :email "rasta@metabase.com"}])]
            stored #(mt/derecordize (t2/select-one [:model/PulseChannel :details :schedule_hour] :pulse_id pulse-id))
            refusal {:status 403 :body (str "Wrong email address for User " rasta ".")}]
        (testing "POST /api/pulse"
          (let [body (subscription-body dash-id card-id wrong)]
            (is (= refusal (request :rasta :post "pulse" body)))
            (is (zero? (stored-pulse-count (:name body))))))
        (testing "PUT /api/pulse/:id"
          (let [before (stored)]
            (is (= refusal (request :rasta :put (str "pulse/" pulse-id) {:channels (assoc-in wrong [0 :schedule_hour] 10)})))
            (is (= before (stored)))))
        (testing "control: the user's own address"
          (is (= 200 (:status (request :rasta :post "pulse" (subscription-body dash-id card-id own)))))
          (is (= 200 (:status (request :rasta :put (str "pulse/" pulse-id) {:channels (assoc-in own [0 :schedule_hour] 10)}))))
          (is (= 10 (:schedule_hour (stored)))))))))

(deftest update-keeps-the-dashboard-and-collection-of-a-dashboard-subscription-test
  (testing "A write of an existing dashboard subscription refuses another dashboard, collection or collection position"
    (with-dashboard [_dash-id _card-id pulse-id]
      (mt/with-temp [:model/Dashboard  {other-dash-id :id} {}
                     :model/Collection {coll-id :id}       {}]
        (mt/with-current-user (mt/user->id :rasta)
          (let [actor    (models.notification/current-viewer)
                existing (models.pulse/retrieve-pulse pulse-id)
                refusal  (fn [changes]
                           (try
                             (pulse.write/seal! (pulse.write/write-draft actor
                                                                         (-> (merge existing changes)
                                                                             (update :cards #(mapv models.pulse/card->ref %)))
                                                                         existing
                                                                         (:channels existing)))
                             nil
                             (catch clojure.lang.ExceptionInfo e
                               [(:status-code (ex-data e)) (ex-message e)])))]
            (testing "control: the subscription as stored seals"
              (is (nil? (refusal {}))))
            (doseq [changes [{:dashboard_id other-dash-id}
                             {:collection_id coll-id}
                             {:collection_position 1}]]
              (testing (pr-str changes)
                (is (= [400 "A dashboard subscription can't change its dashboard, its collection, or its collection position."]
                       (refusal changes)))))))))))

(deftest subscription-stored-with-an-undeclared-key-stays-editable-test
  (testing "A subscription whose stored row holds a key that the API no longer accepts can be renamed, archived, and
            restored"
    (doseq [[stored-value store!]
            {"control: only accepted keys"
             (constantly nil)

             "a filter with another key"
             (fn [pulse-id]
               (t2/update! :pulse :id pulse-id
                           {:parameters (json/encode [{:id "p1" :name "P" :slug "p" :type "category" :note "x"}])}))

             "channel details with another key"
             (fn [pulse-id]
               (t2/update! :pulse_channel {:pulse_id pulse-id} {:details (json/encode {:emails [] :note "x"})}))}]
      (testing stored-value
        (with-dashboard [_dash-id _card-id pulse-id]
          (store! pulse-id)
          (let [put (fn [body column]
                      [(:status (request :rasta :put (str "pulse/" pulse-id) body))
                       (t2/select-one-fn column :pulse :id pulse-id)])]
            (is (= [200 "New name"] (put {:name "New name"} :name)))
            (is (= [200 true] (put {:archived true} :archived)))
            (t2/update! :pulse :id pulse-id {:archived true})
            (is (= [200 false] (put {:archived false} :archived)))))))))
