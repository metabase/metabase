(ns metabase-enterprise.sandbox.pulse-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.pulse-test]}}}}}}
  ;; exercises the deprecated /api/pulse endpoints under sandboxing until notification APIs replace them
  #_{:clj-kondo/ignore [:deprecated-namespace]}
  (:require
   [clojure.data.csv :as csv]
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.payload.execute :as notification.payload.execute]
   [metabase.notification.send :as notification.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.util :as perms-util]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.send :as pulse.send]
   [metabase.query-processor.test :as qp]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :each (fn [thunk]
                      (notification.tu/with-send-notification-sync
                        (thunk))))

(set! *warn-on-reflection* true)

(defn- alert-results!
  "Results for creating and running an Alert"
  [query]
  (mt/with-temp [:model/Card                  pulse-card {:name          "Test card"
                                                          :dataset_query query}
                 :model/Pulse                 pulse {:alert_condition "rows"}
                 :model/PulseCard             _ {:pulse_id (:id pulse), :card_id (:id pulse-card)}
                 :model/PulseChannel          pc {:channel_type :email
                                                  :pulse_id     (:id pulse)
                                                  :enabled      true}
                 :model/PulseChannelRecipient _ {:pulse_channel_id (:id pc)
                                                 :user_id          (mt/user->id :rasta)}]
    (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
      (let [pulse (models.pulse/retrieve-pulse pulse)]
        (-> (notification.payload.execute/execute-card (:creator_id pulse) (-> pulse :cards first :id)) :result)))))

(defn- email-recipient-ids
  "The sorted ids of the users among the recipients of the email channel of the Pulse `pulse-id`."
  [pulse-id]
  (->> (:channels (models.pulse/retrieve-notification pulse-id))
       (u/seek (comp #{:email} keyword :channel_type))
       :recipients
       (map :id)
       sort))

(defn- latest-run-id
  [dashboard-id]
  (or (t2/select-one-pk :model/TaskRun :entity_type "dashboard" :entity_id dashboard-id {:order-by [[:id :desc]]})
      (throw (ex-info "No task run found" {:dashboard-id dashboard-id}))))

(deftest dashboard-subscription-send-event-test
  (testing "When we send a pulse, we also log the event:"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp
        [:model/Card                  pulse-card {:dataset_query (mt/mbql-query venues {:limit 1})}
         :model/Dashboard             dashboard {:name "Test Dashboard"}
         :model/Pulse                 pulse {:creator_id (mt/user->id :crowberto)
                                             :name "Test Pulse"
                                             :dashboard_id (:id dashboard)}
         :model/PulseCard             _ {:pulse_id (:id pulse)
                                         :card_id (:id pulse-card)}
         :model/PulseChannel          pc {:channel_type :email
                                          :pulse_id     (:id pulse)
                                          :enabled      true}
         :model/PulseChannelRecipient _ {:pulse_channel_id (:id pc)
                                         :user_id          (mt/user->id :rasta)}]
        (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
          (mt/with-fake-inbox
            (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying!  (fn [_ _ _ _] nil)]
              (mt/with-test-user :lucky
                (pulse.send/send-pulse! pulse)))
            (is (= {:topic    :subscription-send
                    :user_id  (mt/user->id :crowberto)
                    :model    "Pulse"
                    :model_id (:id pulse)
                    :details  {:recipients [(select-keys (mt/fetch-user :rasta) [:id :email :first_name :last_name])]
                               :filters    []
                               :status     "delivered"
                               :run_id     (latest-run-id (:id dashboard))}}
                   (mt/latest-audit-log-entry :subscription-send (:id pulse))))))))))

(deftest dashboard-subscription-send-event-failed-test
  (testing "When no message of a dashboard subscription went out, the subscription-send event has status failed"
    (mt/with-premium-features #{:audit-app}
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/limit 1))]
        (mt/with-temp
          [:model/Card                  pulse-card {:dataset_query query}
           :model/Dashboard             dashboard {:name "Egret Dashboard"}
           :model/Pulse                 pulse {:creator_id (mt/user->id :crowberto)
                                               :name "Egret Pulse"
                                               :alert_condition "rows"
                                               :dashboard_id (:id dashboard)}
           :model/PulseCard             _ {:pulse_id (:id pulse)
                                           :card_id (:id pulse-card)}
           :model/PulseChannel          pc {:channel_type :email
                                            :pulse_id     (:id pulse)
                                            :enabled      true}
           :model/PulseChannelRecipient _ {:pulse_channel_id (:id pc)
                                           :user_id          (mt/user->id :rasta)}]
          (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
            (mt/with-fake-inbox
              (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! (fn [_ _ _ _]
                                                                                     {:message "SMTP is down"})]
                (mt/with-test-user :lucky
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                        (pulse.send/send-pulse! pulse)))))
              (let [entry (mt/latest-audit-log-entry :subscription-send (:id pulse))]
                (is (=? {:topic   :subscription-send
                         :details {:status "failed"
                                   :run_id (latest-run-id (:id dashboard))}}
                        entry))
                (testing "the delivery errors stay out of the event"
                  (is (= #{:recipients :filters :status :run_id}
                         (set (keys (:details entry))))))))))))))

(deftest dashboard-subscription-send-event-per-channel-test
  (testing "When one channel of a dashboard subscription fails and another delivers, each channel logs its own status"
    (mt/with-premium-features #{:audit-app}
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/limit 1))]
        (mt/with-temp
          [:model/Card                  pulse-card {:dataset_query query}
           :model/Dashboard             dashboard {:name "Heron Dashboard"}
           :model/Pulse                 pulse {:creator_id   (mt/user->id :crowberto)
                                               :name         "Heron Pulse"
                                               :dashboard_id (:id dashboard)}
           :model/PulseCard             _ {:pulse_id (:id pulse) :card_id (:id pulse-card)}
           :model/PulseChannel          rasta-pc {:channel_type :email :pulse_id (:id pulse) :enabled true}
           :model/PulseChannelRecipient _ {:pulse_channel_id (:id rasta-pc) :user_id (mt/user->id :rasta)}
           :model/PulseChannel          lucky-pc {:channel_type :email :pulse_id (:id pulse) :enabled true}
           :model/PulseChannelRecipient _ {:pulse_channel_id (:id lucky-pc) :user_id (mt/user->id :lucky)}]
          (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
            (let [rasta?   (fn [handler]
                             (some #(= (mt/user->id :rasta) (get-in % [:user :id] (:user_id %))) (:recipients handler)))
                  refusal  (fn [_ _ handler _] (when (rasta? handler) {:message "SMTP is down"}))]
              (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! refusal]
                (mt/with-test-user :lucky
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                        (pulse.send/send-pulse! pulse))))))
            (let [rows      (t2/select-fn-vec :details :model/AuditLog
                                              :topic "subscription-send" :model_id (:id pulse) {:order-by [[:id :asc]]})
                  user->row (into {} (map (juxt (comp :id first :recipients) identity)) rows)
                  run-id    (latest-run-id (:id dashboard))]
              (testing "premise: each channel logged one event"
                (is (= 2 (count rows))))
              (is (=? {(mt/user->id :rasta) {:status "failed"    :run_id run-id}
                       (mt/user->id :lucky) {:status "delivered" :run_id run-id}}
                      user->row)))))))))

(deftest dashboard-subscription-send-event-partial-test
  (testing "A subscription channel with one failed and one delivered message logs status partial"
    (mt/with-premium-features #{:audit-app}
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/limit 1))]
        (mt/with-temp
          [:model/Card                  pulse-card {:dataset_query query}
           :model/Dashboard             dashboard {:name "Ibis Dashboard"}
           :model/Pulse                 pulse {:creator_id   (mt/user->id :crowberto)
                                               :name         "Ibis Pulse"
                                               :dashboard_id (:id dashboard)}
           :model/PulseCard             _ {:pulse_id (:id pulse) :card_id (:id pulse-card)}
           :model/PulseChannel          pc {:channel_type :email
                                            :pulse_id     (:id pulse)
                                            :enabled      true
                                            :details      {:emails ["outsider@metabase.com"]}}
           :model/PulseChannelRecipient _ {:pulse_channel_id (:id pc) :user_id (mt/user->id :rasta)}]
          (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
            ;; the email channel builds one message for the users and one for each raw address
            (let [messages (atom [])
                  refusal  (fn [_ _ _ message]
                             (swap! messages conj (:recipients message))
                             (when (some #{"outsider@metabase.com"} (:recipients message))
                               {:message "SMTP is down"}))]
              (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! refusal]
                (mt/with-test-user :lucky
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                        (pulse.send/send-pulse! pulse)))))
              (testing "premise: the channel built two messages"
                (is (= #{["rasta@metabase.com"] ["outsider@metabase.com"]}
                       (set @messages))))))
          (let [rows (t2/select-fn-vec :details :model/AuditLog :topic "subscription-send" :model_id (:id pulse))]
            (testing "premise: the channel logged one event"
              (is (= 1 (count rows))))
            (is (=? {:status "partial"
                     :run_id (latest-run-id (:id dashboard))}
                    (first rows)))
            (testing "the event lists the recipients of both messages"
              (is (= #{"outsider@metabase.com" (mt/user->id :rasta)}
                     (set (map #(if (map? %) (:id %) %) (:recipients (first rows)))))))))))))

(deftest dashboard-subscription-send-event-no-recipients-test
  (testing "A subscription channel with no recipients logs no event, and a channel that delivers logs one"
    (mt/with-premium-features #{:audit-app}
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/limit 1))]
        (mt/with-temp
          [:model/Card                  pulse-card {:dataset_query query}
           :model/Dashboard             dashboard {:name "Kite Dashboard"}
           :model/Pulse                 pulse {:creator_id   (mt/user->id :crowberto)
                                               :name         "Kite Pulse"
                                               :dashboard_id (:id dashboard)}
           :model/PulseCard             _ {:pulse_id (:id pulse) :card_id (:id pulse-card)}
           :model/PulseChannel          _ {:channel_type :email :pulse_id (:id pulse) :enabled true}
           :model/PulseChannel          lucky-pc {:channel_type :email :pulse_id (:id pulse) :enabled true}
           :model/PulseChannelRecipient _ {:pulse_channel_id (:id lucky-pc) :user_id (mt/user->id :lucky)}]
          (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
            (let [sent (atom 0)]
              (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! (fn [& _] (swap! sent inc) nil)]
                (mt/with-test-user :lucky
                  (pulse.send/send-pulse! pulse)))
              (testing "premise: only the channel with a recipient sent a message"
                (is (= 1 @sent)))))
          (let [rows (t2/select-fn-vec :details :model/AuditLog :topic "subscription-send" :model_id (:id pulse))]
            (testing "premise: one event for two channels"
              (is (= 1 (count rows))))
            (is (=? {:recipients [{:id (mt/user->id :lucky)}]
                     :status     "delivered"
                     :run_id     (latest-run-id (:id dashboard))}
                    (first rows)))))))))

(deftest e2e-sandboxed-pulse-test
  (testing "Sending Pulses w/ sandboxing, end-to-end"
    (met/with-gtaps! {:gtaps {:venues {:query (mt/mbql-query venues
                                                {:filter [:= $price 3]})}}}
      (let [query (mt/mbql-query venues
                    {:aggregation [[:count]]
                     :breakout    [$price]})]
        (is (= [[3 13]]
               (mt/formatted-rows
                [int int]
                (mt/with-test-user :rasta
                  (qp/process-query query))))
            "Basic sanity check: make sure the query is properly set up to apply GTAPs")
        (testing "GTAPs should apply to Pulses — they should get the same results as if running that query normally"
          (is (= [[3 13]]
                 (mt/rows
                  (alert-results! query)))))))))

(defn- html->row-count [html]
  (or (some->> html (re-find #"of <strong.+>(\d+)</strong> rows") second Integer/parseUnsignedInt)
      html))

(defn- csv->row-count [attachment-url]
  (when attachment-url
    (with-open [reader (io/reader attachment-url)]
      (count (csv/read-csv reader)))))

(deftest user-attributes-test
  (testing "Pulses should be sandboxed correctly by User login_attributes"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:price [:dimension [:field (mt/id :venues :price) nil]]}}}
                      :attributes {"price" "1"}}
      (let [query (mt/mbql-query venues)]
        (mt/with-test-user :rasta
          (mt/with-temp [:model/Card card {:dataset_query query}]
            (testing "Sanity check: make sure user is seeing sandboxed results outside of Pulses"
              (testing "ad-hoc query"
                (is (= 22
                       (count (mt/rows (qp/process-query query))))))
              (testing "in a Saved Question"
                (is (= 22
                       (count (mt/rows (mt/user-http-request :rasta :post 202 (format "card/%d/query" (u/the-id card)))))))))
            (testing "Pulse should be sandboxed"
              (is (= 22
                     (count (mt/rows (alert-results! query))))))))))))

(deftest pulse-test-endpoint-sandboxed-test
  (testing "POST /api/pulse/test should be sandboxed"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:price [:dimension [:field (mt/id :venues :price) nil]]}}}
                      :attributes {"price" "1"}}
      (let [query (mt/mbql-query venues)]
        (mt/with-test-user :rasta
          (mt/with-temp [:model/Card card {:dataset_query query}]
            (mt/with-fake-inbox
              (mt/user-http-request :rasta :post 200 "pulse/test" {:name     "venues"
                                                                   :alert_condition "rows"
                                                                   :cards    [{:id          (u/the-id card)
                                                                               :include_csv true
                                                                               :include_xls false}]
                                                                   :channels [{:channel_type  :email
                                                                               :schedule_type "hourly"
                                                                               :enabled       :true
                                                                               :recipients    [{:id    (mt/user->id :rasta)
                                                                                                :email "rasta@metabase.com"}]}]})
              (let [[{html :content} {_icon :content} {attachment :content}] (get-in @mt/inbox ["rasta@metabase.com" 0 :body])]
                (testing "email"
                  (is (= 22
                         (html->row-count html))))
                (testing "CSV attachment"
                  ;; one extra row because first row is column names
                  (is (= 23
                         (csv->row-count attachment))))))))))))

(deftest csv-downloads-test
  (testing "CSV/XLSX downloads attached to an email should be sandboxed"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:price [:dimension [:field (mt/id :venues :price) nil]]}}}
                      :attributes {"price" "1"}}
      (let [query (mt/mbql-query venues)]
        (mt/with-test-user :rasta
          (mt/with-temp [:model/Card                 {card-id :id}  {:dataset_query query}
                         :model/Pulse                {pulse-id :id} {:name            "Pulse Name"
                                                                     :skip_if_empty   false
                                                                     :alert_condition "rows"}
                         :model/PulseCard             _             {:pulse_id pulse-id
                                                                     :card_id  card-id
                                                                     :position 0
                                                                     :include_csv true}
                         :model/PulseChannel          {pc-id :id}   {:pulse_id pulse-id}
                         :model/PulseChannelRecipient _             {:user_id          (mt/user->id :rasta)
                                                                     :pulse_channel_id pc-id}]
            (mt/with-fake-inbox
              (mt/with-test-user nil
                (pulse.send/send-pulse! (models.pulse/retrieve-notification pulse-id)))
              (let [email-results                           @mt/inbox
                    [{html :content} {_icon :attachment} {attachment :content}] (get-in email-results ["rasta@metabase.com" 0 :body])]
                (testing "email"
                  (is (= 22
                         (html->row-count html))))
                (testing "CSV attachment"
                  (is (= 23
                         (csv->row-count attachment))))))))))))

(deftest sandboxed-users-cant-read-pulse-recipients
  (testing "When sandboxed users fetch a pulse hydrated with recipients, they should only see themselves"
    (mt/with-temp [:model/Pulse        {pulse-id :id} {:name "my pulse"}
                   :model/PulseChannel {pc-id :id} {:pulse_id     pulse-id
                                                    :channel_type :email}
                   :model/PulseChannelRecipient _ {:pulse_channel_id pc-id :user_id (mt/user->id :crowberto)}
                   :model/PulseChannelRecipient _ {:pulse_channel_id pc-id :user_id (mt/user->id :rasta)}]
      (let [recipient-ids (fn [pulses]
                            (let [pulse      (first (filter #(= pulse-id (:id %)) pulses))
                                  recipients (-> pulse :channels first :recipients)]
                              (sort (map :id recipients))))]
        (mt/with-test-user :rasta
          (mt/with-dynamic-fn-redefs [perms-util/sandboxed-or-impersonated-user? (constantly false)]
            (is (= (sort [(mt/user->id :rasta) (mt/user->id :crowberto)])
                   (-> (mt/user-http-request :rasta :get 200 "pulse/")
                       recipient-ids)))
            (is (= (sort [(mt/user->id :rasta) (mt/user->id :crowberto)])
                   (-> (mt/user-http-request :rasta :get 200 (format "pulse/%d" pulse-id))
                       vector
                       recipient-ids))))
          (mt/with-dynamic-fn-redefs [perms-util/sandboxed-or-impersonated-user? (constantly true)]
            (is (= [(mt/user->id :rasta)]
                   (-> (mt/user-http-request :rasta :get 200 "pulse/")
                       recipient-ids)))
            (is (= [(mt/user->id :rasta)]
                   (-> (mt/user-http-request :rasta :get 200 (format "pulse/%d" pulse-id))
                       vector
                       recipient-ids)))))))))

(deftest sandboxed-users-cant-delete-pulse-recipients
  (testing "When sandboxed users update a pulse, Metabase users in the recipients list are not deleted, even if they
           are not included in the request."
    (mt/with-temp [:model/Pulse        {pulse-id :id} {:name            "my pulse"
                                                       :alert_condition "rows"}
                   :model/PulseChannel {pc-id :id :as pc} {:pulse_id     pulse-id
                                                           :channel_type :email
                                                           :details      {:emails ["asdf@metabase.com"]}}
                   :model/PulseChannelRecipient _ {:pulse_channel_id pc-id :user_id (mt/user->id :crowberto)}
                   :model/PulseChannelRecipient _ {:pulse_channel_id pc-id :user_id (mt/user->id :rasta)}]
      (mt/with-test-user :rasta
        (mt/with-dynamic-fn-redefs [perms-util/sandboxed-or-impersonated-user? (constantly true)]
          ;; Rasta, a sandboxed user, updates the pulse, but does not include Crowberto in the recipients list
          (mt/user-http-request :rasta :put 200 (format "pulse/%d" pulse-id)
                                {:channels [(assoc pc :recipients [{:id (mt/user->id :rasta)}])]}))
        ;; Check that both Rasta and Crowberto are still recipients
        (is (= (sort [(mt/user->id :rasta) (mt/user->id :crowberto)])
               (email-recipient-ids pulse-id)))
        (mt/with-dynamic-fn-redefs [perms-util/sandboxed-or-impersonated-user? (constantly false)]
          ;; Rasta, a non-sandboxed user, updates the pulse, but does not include Crowberto in the recipients list
          (mt/user-http-request :rasta :put 200 (format "pulse/%d" pulse-id)
                                {:channels [(assoc pc :recipients [{:id (mt/user->id :rasta)}])]})
          ;; Crowberto should now be removed as a recipient
          (is (= [(mt/user->id :rasta)]
                 (email-recipient-ids pulse-id))))))))

(defn- named-recipients
  "The user ids and raw addresses among the recipients of `pulse`'s channels."
  [pulse]
  (into #{} (comp (mapcat :recipients) (map #(or (:id %) (:email %)))) (:channels pulse)))

(deftest create-response-holds-the-named-recipients-test
  (testing "POST /api/pulse by a sandboxed user answers with exactly the recipients the request named, as the creator's
            GET shows them"
    (met/with-gtaps! {:gtaps {:venues {}}}
      (mt/with-model-cleanup [:model/Pulse]
        (let [coll-id (t2/select-one-pk :model/Collection :personal_owner_id (mt/user->id :rasta))]
          (mt/with-temp [:model/Card          {card-id :id}     {:collection_id coll-id}
                         :model/Dashboard     {dash-id :id}     {:collection_id coll-id}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dash-id :card_id card-id}]
            (testing "premise: rasta is sandboxed"
              (is (true? (perms-util/sandboxed-or-impersonated-user?))))
            (let [named    #{(mt/user->id :rasta) "vendor@vendor.example"}
                  response (mt/user-http-request :rasta :post 200 "pulse"
                                                 {:name         "Sandboxed create"
                                                  :dashboard_id dash-id
                                                  :cards        [{:id card-id :include_csv false :include_xls false
                                                                  :dashboard_card_id dashcard-id}]
                                                  :channels     [{:channel_type  "email"
                                                                  :enabled       true
                                                                  :schedule_type "daily"
                                                                  :schedule_hour 9
                                                                  :recipients    [{:id (mt/user->id :rasta)}
                                                                                  {:email "vendor@vendor.example"}]}]})]
              (testing "the response holds the named recipients"
                (is (= named (named-recipients response))))
              (testing "the creator's GET shows the same recipients"
                (is (= (named-recipients response)
                       (named-recipients (mt/user-http-request :rasta :get 200 (str "pulse/" (:id response))))))))))))))
