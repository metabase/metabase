(ns metabase.pulse.api.subscription-recipients-test
  "A read of a dashboard subscription that skips `maybe-filter-pulses-recipients` fails, and shows no recipient."
  (:require
   [clojure.test :refer :all]
   [metabase.mcp.v2.projections :as projections]
   [metabase.mcp.v2.redaction :as redaction]
   [metabase.notification.models :as models.notification]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.test :as mt]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private unfiltered-message
  (str "A response held recipients of a dashboard subscription that were not filtered for the reader. This is a bug "
       "in the code that built the response, not in the request: that code must get the subscription from "
       "metabase.pulse.models.pulse/maybe-filter-pulses-recipients."))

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
              (is (= "Renamed" (:name (:details (mt/latest-audit-log-entry "subscription-update" id)))))
              (is (true? (:archived (:details (mt/latest-audit-log-entry "subscription-update" id))))))))))))
