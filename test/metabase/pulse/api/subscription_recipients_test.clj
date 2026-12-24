(ns metabase.pulse.api.subscription-recipients-test
  "A read of a dashboard subscription shows the recipients that `maybe-filter-pulses-recipients` leaves, and a read
  that skips it fails and shows no recipient."
  (:require
   [clojure.test :refer :all]
   [medley.core :as m]
   [metabase.mcp.v2.projections :as projections]
   [metabase.mcp.v2.redaction :as redaction]
   [metabase.notification.models :as models.notification]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private unfiltered-message
  (str "Recipients of a dashboard subscription reached the JSON encoder or a response without being filtered for the "
       "reader. This is a bug in Metabase's code, not in the request. A response must get the subscription from "
       "metabase.pulse.models.pulse/maybe-filter-pulses-recipients. A log or a task history must leave the recipients "
       "out."))

(defn- refusal
  "The message and status code of what `thunk` throws, or :no-throw."
  [thunk]
  (try (thunk) :no-throw
       (catch clojure.lang.ExceptionInfo e {:message (ex-message e) :status-code (:status-code (ex-data e))})))

(def ^:private refused
  {:message unfiltered-message :status-code 500})

(defn- user-ids
  "The user ids among the recipients of the channels of `x`, one subscription or a list of them."
  [x]
  (set (keep :id (mapcat :recipients (mapcat :channels (if (sequential? x) x [x]))))))

(defn- skip-the-filter
  "A stand-in for [[models.pulse/maybe-filter-pulses-recipients]] that returns the subscriptions unfiltered: a read
  path written without the filter."
  [_viewer pulses]
  pulses)

(defn- response
  "The status and the body of a GET of `path` by Rasta."
  [path]
  (select-keys (mt/client-full-response (mt/user->credentials :rasta) :get path) [:status :body]))

(defn- mcp-read
  "The MCP projection of subscription `pulse-id` as Rasta reads it."
  [pulse-id]
  (mt/with-current-user (mt/user->id :rasta)
    (projections/subscription-row (redaction/redact-pulse (models.notification/current-viewer)
                                                          (models.pulse/retrieve-pulse pulse-id)))))

(defn- subscription-body
  [dashboard-id card-id user-ids]
  {:name          "Subscription"
   :dashboard_id  dashboard-id
   :cards         [{:id card-id :include_csv false :include_xls false}]
   :channels      [{:channel_type  "email"
                    :enabled       true
                    :schedule_type "daily"
                    :schedule_hour 9
                    :recipients    (mapv (fn [id] {:id id}) user-ids)}]
   :skip_if_empty false})

(deftest a-read-that-skips-the-filter-fails-test
  (testing "A user recipient of a subscription reaches no response unless maybe-filter-pulses-recipients filtered it"
    (let [ids (set (map mt/user->id [:rasta :lucky]))]
      (mt/with-temp [:model/Dashboard           {dashboard-id :id} {}
                     :model/Pulse               {pulse-id :id}     {:dashboard_id dashboard-id
                                                                    :creator_id   (mt/user->id :crowberto)}
                     :model/PulseChannel        {channel-id :id}   {:pulse_id     pulse-id
                                                                    :channel_type :email
                                                                    :details      {:emails ["outside@example.com"]}}
                     :model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id (mt/user->id :rasta)}
                     :model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id (mt/user->id :lucky)}]
        (let [hydrated (models.pulse/retrieve-pulse pulse-id)]
          (testing "premise: the hydration gives user rows as recipients"
            (is (= ids (user-ids hydrated)))
            (is (every? #(t2/instance-of? :model/User %) (filter :id (mapcat :recipients (:channels hydrated))))))
          (testing "control: through the filter, each path shows both users"
            (is (= ids (user-ids (:body (response (str "pulse/" pulse-id))))))
            (is (= ids (user-ids (:body (response "pulse?creator_or_recipient=true")))))
            (is (= ids (user-ids (mcp-read pulse-id)))))
          (testing "the JSON encoder does not refuse a user row: the guard is not in the encoder"
            (is (string? (json/encode hydrated))))
          (mt/with-dynamic-fn-redefs [models.pulse/maybe-filter-pulses-recipients skip-the-filter]
            (doseq [[path-name path] {"GET /api/pulse/:id" (str "pulse/" pulse-id)
                                      "GET /api/pulse"     "pulse?creator_or_recipient=true"}]
              (testing (str path-name " answers a 500 with the guard's message, and no recipient")
                (let [{:keys [status body]} (response path)]
                  (is (= [500 unfiltered-message] [status (:message body)]))
                  (is (empty? (user-ids body))))))
            (testing "an MCP subscription read refuses the subscription in its projection"
              (is (= refused (refusal #(mcp-read pulse-id)))))))))))

(deftest the-create-answer-goes-through-the-filter-test
  (testing "The answer of POST /api/pulse shows the recipients through maybe-filter-pulses-recipients"
    (mt/with-model-cleanup [:model/Pulse]
      (mt/with-temp [:model/Card      {card-id :id}      {}
                     :model/Dashboard {dashboard-id :id} {}]
        (let [ids  (set (map mt/user->id [:rasta :lucky]))
              body (subscription-body dashboard-id card-id ids)]
          (testing "control: the answer shows both users"
            (is (= ids (user-ids (mt/user-http-request :rasta :post 200 "pulse" body)))))
          (mt/with-dynamic-fn-redefs [models.pulse/maybe-filter-pulses-recipients skip-the-filter]
            (testing "an answer built without the filter is a 500 with the guard's message"
              (is (= unfiltered-message (:message (mt/user-http-request :rasta :post 500 "pulse" body)))))))))))

(defn- stored-user-ids
  "The user ids of the recipient rows of the channel `channel-id`."
  [channel-id]
  (t2/select-fn-set :user_id :model/PulseChannelRecipient :pulse_channel_id channel-id))

(defn- channel-user-ids
  "The user ids among the recipients of the channel of type `channel-type`, a string, in `pulse`, a response body."
  [pulse channel-type]
  (set (keep :id (:recipients (m/find-first (comp #{channel-type} :channel_type) (:channels pulse))))))

(defn- recipient-body
  [recipient]
  (select-keys recipient [:id :email]))

(defn- channel-body
  [channel]
  (assoc (select-keys channel [:id :channel_type :enabled :details
                               :schedule_type :schedule_day :schedule_hour :schedule_frame])
         :recipients (mapv recipient-body (:recipients channel))))

(defn- update-body
  "`pulse`, the body of a GET of a subscription, as the body of PUT /api/pulse/:id: its name and its channels, with
  the keys that the endpoint takes."
  [pulse]
  {:name (:name pulse) :channels (mapv channel-body (:channels pulse))})

(defn- do-with-subscription
  "Call `f` with the ids of a subscription that `reader` created on a new dashboard: `:pulse-id`; `:email-id`, an email
  channel with Lucky and `:hidden-id`, a user of a tenant; `:slack-id`, a Slack channel with `:slack-user-id`, a user
  with no tenant who is on no other channel. Needs the `:tenants` feature."
  [reader f]
  (mt/with-temp [:model/Tenant              {tenant-id :id}      {:name "Subfix T" :slug "subfix-t"}
                 :model/User                {hidden-id :id}      {:tenant_id tenant-id}
                 :model/User                {slack-user-id :id}  {}
                 :model/Card                {card-id :id}        {}
                 :model/Dashboard           {dashboard-id :id}   {}
                 :model/Pulse               {pulse-id :id}       {:dashboard_id dashboard-id
                                                                  :creator_id   (mt/user->id reader)}
                 :model/PulseCard           _                    {:pulse_id pulse-id :card_id card-id}
                 :model/PulseChannel        {email-id :id}       {:pulse_id      pulse-id
                                                                  :channel_type  :email
                                                                  :schedule_type :daily
                                                                  :schedule_hour 9
                                                                  :details       {}}
                 :model/PulseChannel        {slack-id :id}       {:pulse_id      pulse-id
                                                                  :channel_type  :slack
                                                                  :schedule_type :daily
                                                                  :schedule_hour 9
                                                                  :details       {:channel "#general"}}
                 :model/PulseChannelRecipient _ {:pulse_channel_id email-id :user_id (mt/user->id :lucky)}
                 :model/PulseChannelRecipient _ {:pulse_channel_id email-id :user_id hidden-id}
                 :model/PulseChannelRecipient _ {:pulse_channel_id slack-id :user_id slack-user-id}]
    (let [ids {:pulse-id pulse-id :email-id email-id :slack-id slack-id :hidden-id hidden-id
               :slack-user-id slack-user-id}]
      (testing (str "premise: the email channel stores Lucky and a user of a tenant, the Slack channel a user with no "
                    "tenant who is on no other channel")
        (is (= [#{(mt/user->id :lucky) hidden-id} #{slack-user-id}]
               [(stored-user-ids email-id) (stored-user-ids slack-id)])))
      (f ids))))

(defn- channel-without-user
  "`channel`, of the body of an update, without the user `user-id` among its recipients when it is an email channel."
  [user-id channel]
  (cond-> channel
    (= "email" (:channel_type channel)) (update :recipients (partial into [] (remove (comp #{user-id} :id))))))

(defn- read-without-lucky
  "`read`, the body of a GET of a subscription, as the body of an update that removes Lucky from its email channel."
  [read]
  (update (update-body read) :channels (partial mapv (partial channel-without-user (mt/user->id :lucky)))))

(deftest a-read-judges-every-user-recipient-test
  (testing (str "A read shows each user recipient that the reader may see, on a channel of any type, and an update "
                "with the body read keeps the stored recipient rows")
    (mt/when-ee-evailable
     (mt/with-premium-features #{:tenants}
       (doseq [reader [:crowberto :rasta]]
         (testing (str "reader " reader)
           (do-with-subscription
            reader
            (fn [{:keys [pulse-id email-id slack-id hidden-id slack-user-id]}]
              (let [lucky-id (mt/user->id :lucky)
                    read     (mt/user-http-request reader :get 200 (str "pulse/" pulse-id))]
                (testing "the read shows the user of the Slack channel, whom every reader may see"
                  (is (= #{slack-user-id} (channel-user-ids read "slack"))))
                (testing "the read shows the user of a tenant to the admin only"
                  (is (= (if (= :crowberto reader) #{lucky-id hidden-id} #{lucky-id}) (channel-user-ids read "email"))))
                (mt/user-http-request reader :put 200 (str "pulse/" pulse-id) (update-body read))
                (testing "an update with the body read keeps every recipient row of the email channel"
                  (is (= #{lucky-id hidden-id} (stored-user-ids email-id))))
                (testing "an update with the body read keeps the recipient row of the Slack channel"
                  (is (= #{slack-user-id} (stored-user-ids slack-id)))))))))))))

(deftest an-update-keeps-the-recipient-rows-of-a-channel-that-is-not-email-test
  (testing (str "An update writes the recipient rows of the email channel only: it keeps the user rows of a Slack "
                "channel, whatever its body")
    (mt/when-ee-evailable
     (mt/with-premium-features #{:tenants}
       (doseq [reader                         [:crowberto :rasta]
               [update-name body-fn lucky-kept?] [["a rename, with no channels" (constantly {:name "Renamed"}) true]
                                                  ["an archive, with no channels" (constantly {:archived true}) true]
                                                  ["the body read, without Lucky" read-without-lucky false]]]
         (testing (str "reader " reader ", " update-name)
           (do-with-subscription
            reader
            (fn [{:keys [pulse-id email-id slack-id hidden-id slack-user-id]}]
              (let [read (mt/user-http-request reader :get 200 (str "pulse/" pulse-id))]
                (mt/user-http-request reader :put 200 (str "pulse/" pulse-id) (body-fn read))
                (testing "the Slack channel keeps its recipient row"
                  (is (= #{slack-user-id} (stored-user-ids slack-id))))
                (testing "the email channel loses Lucky only when the body removes him, and keeps the hidden user"
                  (is (= (if lucky-kept? #{(mt/user->id :lucky) hidden-id} #{hidden-id})
                         (stored-user-ids email-id)))))))))))))

(deftest subscription-writes-with-the-audit-log-on-test
  (testing "With the audit log on, a subscription's create, update and archive succeed and record every recipient"
    (mt/with-premium-features #{:audit-app}
      (mt/with-model-cleanup [:model/Pulse]
        (mt/with-temp [:model/Card      {card-id :id}      {}
                       :model/Dashboard {dashboard-id :id} {}]
          (let [ids         (set (map mt/user->id [:rasta :lucky]))
                {id :id}    (mt/user-http-request :rasta :post 200 "pulse"
                                                  (subscription-body dashboard-id card-id ids))
                recorded-ids (fn [topic]
                               (set (keep :id (apply concat (:recipients (:details (mt/latest-audit-log-entry
                                                                                    topic id)))))))]
            (testing "create"
              (is (= ids (recorded-ids "subscription-create"))))
            (testing "update"
              (mt/user-http-request :rasta :put 200 (str "pulse/" id) {:name "Renamed"})
              (is (= ids (recorded-ids "subscription-update"))))
            (testing "archive"
              (mt/user-http-request :rasta :put 200 (str "pulse/" id) {:archived true})
              (is (=? {:previous {:archived false} :new {:archived true}}
                      (:details (mt/latest-audit-log-entry "subscription-update" id))))
              (is (= ids (recorded-ids "subscription-update"))))))))))
