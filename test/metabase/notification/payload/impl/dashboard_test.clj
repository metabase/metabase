(ns metabase.notification.payload.impl.dashboard-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.notification.payload.impl.dashboard-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.config.core :as config]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.dashboard-test-util :as dashboard.tu]
   [metabase.notification.models :as models.notification]
   [metabase.notification.payload.core :as notification.payload]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.users.models.user :as user]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- user-recipient [user-id]
  {:type :notification-recipient/user :user_id user-id})

(defn- raw-recipient [email]
  {:type :notification-recipient/raw-value :details {:value email}})

(defn- email-handler [recipients]
  {:channel_type :channel/email :recipients recipients})

(defn- emailed-addresses
  "The set of every address that the email `emails` of a send went to."
  [emails]
  (into #{} (mapcat :recipients) emails))

(defn- send-and-collect!
  "Send the stored `notification`, returning the set of addresses its emails went to. The notification is re-fetched and
  hydrated first, as the scheduled send of a stored dashboard notification is."
  [notification]
  (let [result (atom nil)]
    (notification.tu/test-send-notification!
     (models.notification/hydrate-notification
      (t2/select-one :model/Notification :id (:id notification)))
     {:channel/email #(reset! result (emailed-addresses %))})
    @result))

(deftest subscription-value-keeps-the-dashboard-parameter-type-test
  (mt/when-ee-evailable
   (testing "a subscription value stored without a :type is sent with the dashboard parameter's type"
     (mt/with-premium-features #{:dashboard-subscription-filters}
       (notification.tu/with-dashboard-notification
         [notification {:dashboard              {:parameters [{:id "p1" :name "Category" :slug "category"
                                                               :type "string/="}]}
                        :notification-dashboard {:parameters [{:id "p1" :value ["Gadget"]}]}}]
         (is (=? [{:id "p1" :type :string/= :value ["Gadget"]}]
                 (-> (models.notification/hydrate-notification
                      (t2/select-one :model/Notification :id (:id notification)))
                     notification.payload/notification-payload
                     :payload
                     :parameters))))))))

(deftest native-template-tag-parameter-at-send-test
  (testing "a stored dashboard notification runs its native card with the subscription's parameter value (#18669)"
    (notification.tu/with-notification-testing-setup!
      (notification.tu/with-channel-fixtures [:channel/email]
        (dashboard.tu/do-with-native-parameter-dashboard
         (fn [dashboard-id dashcards]
           (let [email-body (fn [parameters]
                              (notification.tu/with-dashboard-notification
                                [notification {:dashboard-id           dashboard-id
                                               :notification-dashboard {:dashboard_subscription_dashcards dashcards
                                                                        :parameters                       parameters}
                                               :subscriptions          [notification.tu/default-cron-subscription]
                                               :handlers               [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
                                (-> (notification.tu/send-dashboard-notification! notification)
                                    :channel/email first :message first :content)))]
             (testing "without a subscription value, the card runs with the dashboard default"
               (let [body (email-body [])]
                 (is (str/includes? body "row-default-val"))))
             (mt/when-ee-evailable
              (testing "with :dashboard-subscription-filters, the subscription value overrides the default"
                (mt/with-premium-features #{:dashboard-subscription-filters}
                  (let [body (email-body [{:id "__P__" :value "override-val"}])]
                    (is (str/includes? body "row-override-val"))
                    (is (not (str/includes? body "row-default-val"))))))))))))))

(deftest deactivated-user-recipients-are-not-emailed-test
  (testing "dashboard notification emails skip deactivated direct user recipients (GDGT-3651)"
    (mt/with-temp [:model/User {deactivated-id :id} {:email "deactivated@metabase.com" :is_active false}
                   :model/User {active-id :id}      {:email "active@metabase.com"      :is_active true}]
      (notification.tu/with-dashboard-notification
        [notification {:handlers [(email-handler [(user-recipient deactivated-id)
                                                  (user-recipient active-id)
                                                  (raw-recipient "external@metabase.com")])]}]
        (is (= #{"active@metabase.com" "external@metabase.com"}
               (send-and-collect! notification)))))))

(deftest reactivated-user-is-emailed-again-test
  (testing "a deactivated recipient is kept, gets nothing, and gets emails again once reactivated (GDGT-3651)"
    (mt/with-temp [:model/User {user-id :id} {:email "flapping@metabase.com" :is_active true}]
      (notification.tu/with-dashboard-notification
        [notification {:handlers [(email-handler [(user-recipient user-id)
                                                  (raw-recipient "external@metabase.com")])]}]
        (let [recipient-rows #(t2/count :model/NotificationRecipient :user_id user-id)]
          (testing "active: emailed"
            (is (= #{"flapping@metabase.com" "external@metabase.com"}
                   (send-and-collect! notification))))
          (user/update-users! [{:id user-id :is_active false}])
          (testing "deactivated: not emailed, the recipient row stays"
            (is (= 1 (recipient-rows)))
            (is (= #{"external@metabase.com"}
                   (send-and-collect! notification))))
          (user/update-users! [{:id user-id :is_active true}])
          (testing "reactivated: emailed again, same notification"
            (is (= 1 (recipient-rows)))
            (is (= #{"flapping@metabase.com" "external@metabase.com"}
                   (send-and-collect! notification)))))))))

(deftest all-user-recipients-deactivated-test
  (testing "a send whose user recipients are all deactivated completes and emails nothing (GDGT-3651)"
    (mt/with-temp [:model/User {user-id :id}  {:email "gone@metabase.com" :is_active false}
                   :model/User {user-2-id :id} {:email "gone-too@metabase.com" :is_active false}]
      (notification.tu/with-dashboard-notification
        [notification {:handlers [(email-handler [(user-recipient user-id)
                                                  (user-recipient user-2-id)])]}]
        (is (= #{} (or (send-and-collect! notification) #{})))))))

(deftest subscription-send-audit-row-test
  (when config/ee-available?
    (mt/with-premium-features #{:audit-app}
      (mt/with-model-cleanup [:model/AuditLog]
        (notification.tu/with-dashboard-notification
          [notification {:handlers [(email-handler [(raw-recipient "external@metabase.com")])]}]
          (testing "sending a stored, hydrated dashboard notification records subscription-send under the Notification"
            (send-and-collect! notification)
            (is (=? {:topic    :subscription-send
                     :model    "Notification"
                     :model_id (:id notification)
                     :details  {:recipients some?}}
                    (mt/latest-audit-log-entry "subscription-send" (:id notification)))))
          (testing "an unsaved one is recorded under the Notification with no id"
            (notification.tu/test-send-notification!
             (dissoc (models.notification/hydrate-notification
                      (t2/select-one :model/Notification :id (:id notification)))
                     :id)
             {:channel/email (constantly nil)})
            (is (=? {:model "Notification" :model_id nil}
                    (mt/latest-audit-log-entry "subscription-send")))))))))

(defn- send-and-collect-emails!
  "Send the stored `notification` as [[send-and-collect!]] does, returning the emails of the send."
  [notification]
  (let [result (atom nil)]
    (notification.tu/test-send-notification!
     (models.notification/hydrate-notification
      (t2/select-one :model/Notification :id (:id notification)))
     {:channel/email #(reset! result %)})
    @result))

(deftest stored-notification-unsubscribe-link-test
  (testing "a stored dashboard notification links an external recipient to the notification unsubscribe endpoint (GDGT-3652)"
    (notification.tu/with-dashboard-notification
      [notification {:handlers [(email-handler [(raw-recipient "external@metabase.com")])]}]
      (let [handler-id (-> notification :handlers first :id)
            hash       (messages/generate-notification-unsubscribe-hash handler-id "external@metabase.com")
            body       (->> (send-and-collect-emails! notification)
                            (filter #(= ["external@metabase.com"] (:recipients %)))
                            first
                            pr-str)]
        (is (str/includes? body "Unsubscribe"))
        (is (re-find (re-pattern (str "notification-handler-id(?:&#x3D;|=|&amp;#x3D;)" handler-id)) body))
        (is (str/includes? body hash))
        (is (not (re-find #"pulse-id" body)))))))

;;; ------------------------- copied from metabase.pulse.dashboard-subscription-test (GDGT-3723) -------------------------

(deftest skip-if-empty-drops-tab-without-results-test
  (testing "Tab whose cards have no results is left out with its title and heading when empty results are skipped (#57098)"
    (let [mp     (mt/metadata-provider)
          venues (lib.metadata/table mp (mt/id :venues))
          id-col (lib.metadata/field mp (mt/id :venues :id))]
      (mt/with-temp
        [:model/Card          {empty-card-id :id} {:name          "Empty card"
                                                   :dataset_query (-> (lib/query mp venues)
                                                                      (lib/filter (lib/= id-col -1)))}
         :model/Card          {full-card-id :id}  {:name          "Full card"
                                                   :dataset_query (lib/query mp venues)}
         :model/Dashboard     {dashboard-id :id}  {:name       "Dashboard"
                                                   :parameters [{:id "p1" :name "Category" :slug "category"
                                                                 :type "category" :default ["Gizmo"]}
                                                                {:id "p2" :name "Price" :slug "price"
                                                                 :type "category" :default [1]}]}
         :model/DashboardTab  {empty-tab-id :id}  {:name "Empty tab" :position 0 :dashboard_id dashboard-id}
         :model/DashboardTab  {full-tab-id :id}   {:name "Full tab" :position 1 :dashboard_id dashboard-id}
         :model/DashboardCard _                   {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       empty-tab-id
                                                   :row                    0
                                                   :inline_parameters      ["p1"]
                                                   :visualization_settings {:virtual_card {:display "heading"}
                                                                            :text         "Empty tab heading"}}
         :model/DashboardCard _                   {:dashboard_id     dashboard-id
                                                   :dashboard_tab_id empty-tab-id
                                                   :row              1
                                                   :card_id          empty-card-id}
         :model/DashboardCard _                   {:dashboard_id     dashboard-id
                                                   :dashboard_tab_id full-tab-id
                                                   :card_id          full-card-id}]
        (let [payload (notification.payload/payload
                       {:payload_type           :notification/dashboard
                        :creator_id             (mt/user->id :rasta)
                        :handlers               []
                        :payload                {:dashboard_id  dashboard-id
                                                 :skip_if_empty true}})]
          (is (= [[:tab-title "Full tab"] [:card nil]]
                 (map (juxt :type :text) (:dashboard_parts payload))))
          (testing "filter shown inline on left-out heading is not shown as dashboard filter"
            (is (= ["Price"]
                   (map :name (:top_level_parameters payload))))))))))

(deftest skip-if-empty-keeps-tab-without-question-cards-test
  (testing "Tab with only text cards is kept with its title when empty results are skipped (#57098)"
    (let [mp     (mt/metadata-provider)
          venues (lib.metadata/table mp (mt/id :venues))
          id-col (lib.metadata/field mp (mt/id :venues :id))]
      (mt/with-temp
        [:model/Card          {empty-card-id :id} {:name          "Empty card"
                                                   :dataset_query (-> (lib/query mp venues)
                                                                      (lib/filter (lib/= id-col -1)))}
         :model/Dashboard     {dashboard-id :id}  {:name "Dashboard"}
         :model/DashboardTab  {text-tab-id :id}   {:name "Text tab" :position 0 :dashboard_id dashboard-id}
         :model/DashboardTab  {empty-tab-id :id}  {:name "Empty tab" :position 1 :dashboard_id dashboard-id}
         :model/DashboardCard _                   {:dashboard_id           dashboard-id
                                                   :dashboard_tab_id       text-tab-id
                                                   :visualization_settings {:virtual_card {:display "heading"}
                                                                            :text         "Text tab heading"}}
         :model/DashboardCard _                   {:dashboard_id     dashboard-id
                                                   :dashboard_tab_id empty-tab-id
                                                   :card_id          empty-card-id}]
        (is (= [[:tab-title "Text tab"] [:heading "Text tab heading"]]
               (->> (notification.payload/payload
                     {:payload_type           :notification/dashboard
                      :creator_id             (mt/user->id :rasta)
                      :handlers               []
                      :payload                {:dashboard_id  dashboard-id
                                               :skip_if_empty true}})
                    :dashboard_parts
                    (map (juxt :type :text)))))))))

(deftest send-dashboard-notification-through-job-test
  (testing "a stored dashboard notification sent through the job's path reaches email and Slack"
    (dashboard.tu/tests!
     {:card {:dataset_query (mt/mbql-query orders {:limit 1})} :display :table}
     "with the dashboard name as subject"
     {:assert
      {:email
       (fn [_ [email]]
         (is (= (dashboard.tu/rasta-dashsub-message {:message [{"Aviary KPIs"          true
                                                                "Sent by Rasta Toucan" true}
                                                               dashboard.tu/png-attachment]})
                (mt/summarize-multipart-single-email email #"Aviary KPIs" #"Sent by Rasta Toucan"))))
       :slack
       (fn [{:keys [card-id dashboard-id]} [message]]
         (is (= {:channel "#general"
                 :blocks  (dashboard.tu/default-slack-blocks dashboard-id [card-id])}
                message)))}}
     "with the handler's subject"
     {:handler-details {:subject "A custom subject"}
      :assert
      {:email
       (fn [_ [email]]
         (is (= "A custom subject" (:subject email))))}})))
