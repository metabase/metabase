(ns metabase.pulse.api.subscription-write-checks-test
  "Checks that every dashboard-subscription write path (`POST /api/pulse`, `PUT /api/pulse/:id`,
  `POST /api/pulse/test`) must run on the channels it is given: the request is refused with a 4xx, nothing is
  stored, and nothing is sent. Also the writes that store a subscription: they take only sealed write values, and
  store what the sealed value holds."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.channel.email.messages :as messages]
   [metabase.channel.settings :as channel.settings]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.models :as models.notification]
   [metabase.permissions.core :as perms]
   [metabase.pulse.api :as pulse.api]
   ;; `send-test-pulse!` is not exported by `metabase.pulse.api`
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.pulse.api.pulse :as api.pulse]
   [metabase.pulse.db.write]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.models.pulse-channel-test :as pulse-channel-test]
   [metabase.pulse.stored :as stored]
   [metabase.pulse.test-util :as pulse.test-util]
   [metabase.pulse.write :as pulse.write]
   [metabase.test :as mt]
   [metabase.util.recognitum :as u.rec]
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
              refused {:status 400 :body "The destination's channel type does not match its channel."}]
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
                         (is (= {:status 400 :body "The destination's channel type does not match its channel."}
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

;;; ------------------------------------------ test sends of a saved subscription ------------------------------------------

(defn- email-unsubscribe-link
  "The `[pulse-id hash]` of the first unsubscribe link in the emails of `sent`, as captured by
  [[pulse.test-util/with-captured-channel-send-messages!]], or nil."
  [sent]
  (let [body (pr-str (:channel/email sent))]
    (when-let [hash (second (re-find #"hash(?:=|&#x3D;)([0-9a-f]+)" body))]
      [(some-> (re-find #"pulse-id(?:=|&#x3D;)(\d+)" body) second parse-long) hash])))

(defn- raw-emails [pulse-id]
  (set (t2/select-one-fn (comp :emails :details) :model/PulseChannel :pulse_id pulse-id :channel_type :email)))

(defn- test-send-of!
  "`POST /api/pulse/test` by `user` of a subscription to `dash-id` and `card-id` with `address` as its one recipient,
  as a test send of the saved subscription `id`. Returns `[response link]`: the response as [[request]] gives it, and
  the `[pulse-id hash]` of the unsubscribe link of the email sent, or nil."
  [user dash-id card-id address id]
  (let [response (atom nil)
        sent     (pulse.test-util/with-captured-channel-send-messages!
                   (reset! response (request user :post "pulse/test"
                                             (assoc (subscription-body dash-id card-id [(daily-email-channel [{:email address}])])
                                                    :id id))))]
    [@response (email-unsubscribe-link sent)]))

(defn- do-with-hidden-subscription!
  "Call `f` with the id of an email subscription that Crowberto creates on a dashboard in a collection that non-admins
  cannot read, and the ids of a dashboard and a card that every user may write."
  [f]
  (mt/with-non-admin-groups-no-root-collection-perms
    (mt/with-fake-inbox
      (mt/with-model-cleanup [:model/Pulse]
        (mt/with-temp [:model/Collection    admin-coll         {}
                       :model/Dashboard     {victim-dash :id}  {:collection_id (:id admin-coll)}
                       :model/Card          {victim-card :id}  {:collection_id (:id admin-coll) :dataset_query (venues-count-query)}
                       :model/DashboardCard {victim-dc :id}    {:dashboard_id victim-dash :card_id victim-card}
                       :model/Collection    rasta-coll         {}
                       :model/Dashboard     {rasta-dash :id}   {:collection_id (:id rasta-coll)}
                       :model/Card          {rasta-card :id}   {:collection_id (:id rasta-coll) :dataset_query (venues-count-query)}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) rasta-coll)
          (f (:id (mt/user-http-request :crowberto :post 200 "pulse"
                                        (assoc-in (subscription-body victim-dash victim-card
                                                                     [(daily-email-channel [{:id (mt/user->id :crowberto)}])])
                                                  [:cards 0 :dashboard_card_id] victim-dc)))
             rasta-dash
             rasta-card))))))

(deftest test-send-gives-no-way-to-join-a-subscription-the-actor-cannot-read-test
  (testing "POST /api/pulse/test with the id of a subscription the actor cannot read gives no unsubscribe link with
            which the unsubscribe undo adds the actor's address to that subscription"
    (do-with-hidden-subscription!
     (fn [victim-id rasta-dash rasta-card]
       (let [address "outsider@example.com"]
         (testing "premise: Rasta cannot read the subscription"
           (mt/user-http-request :rasta :get 403 (str "pulse/" victim-id)))
         (testing "premise: the subscription has an email channel without the address"
           (is (some? (t2/select-one-pk :model/PulseChannel :pulse_id victim-id :channel_type :email)))
           (is (not (contains? (raw-emails victim-id) address))))
         (testing "control: the undo refuses a hash the server did not make"
           (is (= "Invalid hash."
                  (mt/client :post 400 "pulse/unsubscribe/undo" {:pulse-id victim-id :email address :hash "00ff"}))))
         (let [[response [link-id hash]] (test-send-of! :rasta rasta-dash rasta-card address victim-id)]
           (testing "the test send is refused"
             (is (= 403 (:status response))))
           (testing "the test email holds no unsubscribe link signed for the subscription and the address"
             (is (not= (messages/generate-pulse-unsubscribe-hash victim-id address) hash)))
           (testing "the undo with the link of the test email leaves the subscription's addresses as they were"
             (when hash
               (mt/client :post "pulse/unsubscribe/undo" {:pulse-id link-id :email address :hash hash}))
             (is (not (contains? (raw-emails victim-id) address))))))))))

(deftest test-send-of-a-saved-subscription-keeps-its-unsubscribe-link-test
  (testing "POST /api/pulse/test with the id of a subscription the actor may edit sends an email whose unsubscribe link
            is signed for that subscription and the address"
    (do-with-hidden-subscription!
     (fn [victim-id rasta-dash rasta-card]
       (let [address  "outsider@example.com"
             rasta-id (:id (mt/user-http-request :rasta :post 200 "pulse"
                                                 (subscription-body rasta-dash rasta-card
                                                                    [(daily-email-channel [{:id (mt/user->id :rasta)}])])))]
         (doseq [[label user id] [["the creator, of their own subscription" :rasta rasta-id]
                                  ["an admin, of a subscription another user created" :crowberto rasta-id]
                                  ["an admin, of a subscription in a collection non-admins cannot read" :crowberto victim-id]]]
           (testing label
             (let [[response link] (test-send-of! user rasta-dash rasta-card address id)]
               (is (= {:status 200 :body {:ok true}} response))
               (is (= [id (messages/generate-pulse-unsubscribe-hash id address)] link))))))))))

(deftest test-send-answers-alike-for-a-missing-and-a-hidden-subscription-test
  (testing "POST /api/pulse/test answers an id that names no subscription as it answers the id of a subscription the
            actor may not edit, so the answer does not tell whether the subscription exists"
    (do-with-hidden-subscription!
     (fn [victim-id rasta-dash rasta-card]
       (let [missing-id Integer/MAX_VALUE]
         (testing "premise: no subscription has the id"
           (is (not (t2/exists? :model/Pulse :id missing-id))))
         (is (= (first (test-send-of! :rasta rasta-dash rasta-card "outsider@example.com" victim-id))
                (first (test-send-of! :rasta rasta-dash rasta-card "outsider@example.com" missing-id)))))))))

(deftest test-send-judges-a-legacy-alert-row-by-its-card-test
  (testing "POST /api/pulse/test with the id of a legacy alert row in the pulse table accepts it only when the actor may
            edit the alert, which a legacy alert's card decides"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-fake-inbox
        (mt/with-temp [:model/Collection admin-coll         {}
                       :model/Collection rasta-coll         {}
                       :model/Card       {hidden-card :id}  {:collection_id (:id admin-coll) :dataset_query (venues-count-query)}
                       :model/Card       {rasta-card :id}   {:collection_id (:id rasta-coll) :dataset_query (venues-count-query)}
                       :model/Dashboard  {rasta-dash :id}   {:collection_id (:id rasta-coll)}
                       :model/Pulse      {hidden-alert :id} {:alert_condition "rows" :creator_id (mt/user->id :rasta)
                                                             :collection_id (:id rasta-coll)}
                       :model/PulseCard  _                  {:pulse_id hidden-alert :card_id hidden-card}
                       :model/Pulse      {own-alert :id}    {:alert_condition "rows" :creator_id (mt/user->id :rasta)
                                                             :collection_id (:id rasta-coll)}
                       :model/PulseCard  _                  {:pulse_id own-alert :card_id rasta-card}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) rasta-coll)
          (testing "premise: Rasta created both alerts, and cannot read the card of one"
            (mt/user-http-request :rasta :get 403 (str "card/" hidden-card)))
          (testing "control: an alert on a card the actor may write"
            (is (= {:status 200 :body {:ok true}}
                   (first (test-send-of! :rasta rasta-dash rasta-card "outsider@example.com" own-alert)))))
          (testing "an alert on a card the actor cannot read"
            (is (= {:status 403 :body "You don't have permissions to do that."}
                   (first (test-send-of! :rasta rasta-dash rasta-card "outsider@example.com" hidden-alert))))))))))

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

(defn- refusal
  "The status code and message of the `ExceptionInfo` that `thunk` throws, or `:no-throw`."
  [thunk]
  (try (thunk) :no-throw
       (catch clojure.lang.ExceptionInfo e
         [(:status-code (ex-data e)) (ex-message e)])))

(deftest writes-take-sealed-write-values-test
  (testing "A write refuses a plain map, and a stored subscription alone"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"write! takes a sealed value, not an unsealed"
                          (u.rec/write! {})))
    (is (thrown-with-msg? IllegalArgumentException #"No implementation of method: :-write!"
                          (u.rec/write! (u.rec/seal! (stored/stored-pulse-draft {:creator_id 1 :name "A" :cards [] :channels []})
                                                     stored/messages))))
    (testing "control: a sealed value is written"
      (with-dashboard [dash-id card-id _]
        (is (pos-int? (:id (pulse.test-util/create-pulse! (subscription-body dash-id card-id [(daily-email-channel [{:id (mt/user->id :rasta)}])]))))))))
  (testing "The API functions refuse with a 500 a value that is not a sealed write of the kind they take"
    (with-dashboard [dash-id card-id _]
      (mt/with-current-user (mt/user->id :rasta)
        (let [actor   (models.notification/current-viewer)
              body    (assoc (subscription-body dash-id card-id [(daily-email-channel [{:id (mt/user->id :rasta)}])])
                             :creator_id (mt/user->id :rasta))
              create  (pulse.write/seal! (pulse.api/create-draft body actor))
              stored  #(t2/count :model/Pulse :name (:name body))]
          (is (= [500 "Expected a metabase.pulse.write.SubscriptionWrite, not a clojure.lang.PersistentArrayMap"]
                 (refusal #(pulse.api/create-pulse! {}))))
          (is (= [500 "Expected a write of an existing subscription, not of a new one"]
                 (refusal #(pulse.api/update-pulse! create))))
          (is (= [500 "Expected a metabase.pulse.write.TestSend, not a metabase.pulse.write.SubscriptionWrite"]
                 (refusal #(api.pulse/send-test-pulse! create))))
          (is (zero? (stored)))
          (testing "control: the sealed write of a new subscription is created"
            (let [pulse  (pulse.api/create-pulse! create)
                  update (pulse.write/seal! (pulse.api/update-draft (:id pulse) {:name "renamed"} actor))]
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
                draft   #(pulse.api/update-draft pulse-id {:skip_if_empty % :archived false} actor)
                columns #(select-keys (t2/select-one :model/Pulse :id pulse-id) [:name :collection_id :archived :skip_if_empty])]
            (testing "the dashboard sync renames the subscription and moves it with its dashboard"
              (let [update (draft true)]
                (u.rec/write! (u.rec/seal! (stored/dashboard-sync-draft {dash-id {:name "Moved" :collection_id collection-id}})
                                           stored/messages))
                (is (= {:name "Moved" :collection_id collection-id :archived false :skip_if_empty false} (columns)))
                (pulse.api/update-pulse! (pulse.write/seal! update))
                (is (= {:name "Moved" :collection_id collection-id :archived false :skip_if_empty true} (columns)))))
            (testing "a status write archives the subscription"
              (let [update (draft false)]
                (u.rec/write! (pulse.write/status-changes [{:id pulse-id :archived true}] nil))
                (is (= {:name "Moved" :collection_id collection-id :archived true :skip_if_empty true} (columns)))
                (pulse.api/update-pulse! (pulse.write/seal! update))
                (is (= {:name "Moved" :collection_id collection-id :archived true :skip_if_empty false} (columns)))))))))))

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
                       :failures    {::models.notification/actor-is-current-user {:current-user-id (mt/user->id :rasta)}}}
                      (seal-as! :rasta (draft)))))
            (testing "with no user bound"
              (is (=? {:status-code 403
                       :failures    {::models.notification/actor-is-current-user {:current-user-id nil}}}
                      (seal-as! nil (draft)))))))))))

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
                (is (= [400 "A dashboard subscription can't change its dashboard or its collection."]
                       (refusal changes)))))))))))
