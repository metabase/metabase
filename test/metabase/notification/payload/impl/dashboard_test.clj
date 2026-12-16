(ns metabase.notification.payload.impl.dashboard-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.config.core :as config]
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
  hydrated first, as the scheduled send of a stored dashboard notification will (GDGT-3645): [[notification.send]] does
  not hydrate `:notification/dashboard` itself, since pulse sends pass transient notifications."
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
          (testing "a pulse-built (plain map) notification keeps the Pulse model and the pulse id"
            (let [pulse-id (+ 1000000 (:id notification))
                  info     (-> (models.notification/hydrate-notification
                                (t2/select-one :model/Notification :id (:id notification)))
                               (assoc :id pulse-id))]
              (notification.tu/test-send-notification! (into {} info) {:channel/email (constantly nil)})
              (is (=? {:model "Pulse" :model_id pulse-id}
                      (mt/latest-audit-log-entry "subscription-send" pulse-id))))))))))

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
