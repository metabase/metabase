(ns metabase.notification.api.proof-subscription-test-send-test
  "A test send of a dashboard subscription sends nothing of a dashboard or question that the sender cannot read, and
  gives no unsubscribe link with which a user adds an address to a subscription they cannot read."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(def ^:private address "outsider@example.com")

(defn- subscription-body
  "A body that sends `dashcards` of `dash-id` to `recipients` by email."
  [dash-id dashcards recipients]
  {:payload_type  "notification/dashboard"
   :active        true
   :payload       {:dashboard_id                     dash-id
                   :parameters                       []
                   :skip_if_empty                    false
                   :dashboard_subscription_dashcards dashcards}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email" :recipients recipients}]})

(defn- raw-recipient [value]
  {:type "notification-recipient/raw-value" :details {:value value}})

(defn- test-send!
  "`POST /api/notification/send` of `body` by Rasta: the answer's status, and the emails sent."
  [body]
  (let [status (atom nil)
        sent   (notification.tu/with-channel-fixtures [:channel/email]
                 (notification.tu/with-captured-channel-send!
                   (reset! status (:status (mt/user-http-request-full-response :rasta :post "notification/send" body)))))]
    [@status (vec (:channel/email sent))]))

;;; ------------------------------------- a dashboard the sender cannot read ----------------------------------------

(defn- markers
  "The words that a dashboard named with `prefix` holds in its name, description, text card, heading and tab names."
  [prefix]
  (into {} (for [part ["Name" "Description" "TextCard" "Heading" "TabOne" "TabTwo"]]
             [part (str prefix part)])))

(defn- do-with-dashboard!
  "Call `f` with the id of a dashboard in `collection-id` whose name, description, text card, heading and two tabs hold
  the words of `(markers prefix)`."
  [collection-id prefix f]
  (let [m (markers prefix)]
    (mt/with-temp [:model/Dashboard     {dash-id :id}  {:name          (m "Name")
                                                        :description   (m "Description")
                                                        :collection_id collection-id}
                   :model/DashboardTab  {tab-one :id}  {:dashboard_id dash-id :name (m "TabOne") :position 0}
                   :model/DashboardTab  {tab-two :id}  {:dashboard_id dash-id :name (m "TabTwo") :position 1}
                   :model/DashboardCard _              {:dashboard_id           dash-id
                                                        :dashboard_tab_id       tab-one
                                                        :visualization_settings {:virtual_card {:display "text"}
                                                                                 :text         (m "TextCard")}}
                   :model/DashboardCard _              {:dashboard_id           dash-id
                                                        :dashboard_tab_id       tab-two
                                                        :visualization_settings {:virtual_card {:display "heading"}
                                                                                 :text         (m "Heading")}}]
      (f dash-id))))

(deftest test-send-sends-nothing-of-a-dashboard-the-sender-cannot-read-test
  (testing "POST /api/notification/send with the id of a dashboard the sender cannot read sends no email that holds the
            dashboard's name, description, text card, heading or tab names"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection admin-coll       {}
                     :model/Collection rasta-coll       {}
                     :model/Card       {rasta-card :id} {:collection_id (:id rasta-coll)
                                                         :dataset_query (venues-count-query)}]
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) rasta-coll)
        (do-with-dashboard!
         (:id rasta-coll) "Readable"
         (fn [readable-dash]
           (do-with-dashboard!
            (:id admin-coll) "Hidden"
            (fn [hidden-dash]
              (testing "premise: Rasta reads the one dashboard and not the other"
                (mt/user-http-request :rasta :get 200 (str "dashboard/" readable-dash))
                (mt/user-http-request :rasta :get 403 (str "dashboard/" hidden-dash)))
              (doseq [[label dashcards] {"with no cards"               []
                                         "with a card the sender reads" [{:card_id rasta-card}]}]
                (testing label
                  (testing "control: the email of a test send of a readable dashboard holds each of its words"
                    (let [[status emails] (test-send! (subscription-body readable-dash dashcards [(raw-recipient address)]))]
                      (is (= 200 status))
                      (doseq [[part word] (markers "Readable")]
                        (is (str/includes? (pr-str emails) word) part))))
                  (testing "a dashboard the sender cannot read is refused, and nothing is sent"
                    (is (= [403 []] (test-send! (subscription-body hidden-dash dashcards [(raw-recipient address)])))))))))))))))

(deftest test-send-refuses-a-card-the-sender-cannot-read-test
  (testing "POST /api/notification/send with a question the sender cannot read, on a dashboard that the sender reads, is
            a 403 and sends nothing"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-temp [:model/Collection    rasta-coll       {}
                     :model/Collection    admin-coll       {}
                     :model/Card          {readable :id}   {:collection_id (:id rasta-coll) :dataset_query (venues-count-query)}
                     :model/Card          {hidden :id}     {:collection_id (:id admin-coll) :dataset_query (venues-count-query)}
                     :model/Dashboard     {dash-id :id}    {:collection_id (:id rasta-coll)}
                     :model/DashboardCard {readable-dc :id} {:dashboard_id dash-id :card_id readable}
                     :model/DashboardCard {hidden-dc :id}  {:dashboard_id dash-id :card_id hidden}]
        (perms/grant-collection-readwrite-permissions! (perms/all-users-group) rasta-coll)
        (let [send! (fn [card-id dashcard-id]
                      (let [[status emails] (test-send! (subscription-body dash-id
                                                                           [{:card_id card-id :dashboard_card_id dashcard-id}]
                                                                           [(raw-recipient address)]))]
                        [status (count emails)]))]
          (testing "control: a question the sender reads"
            (is (= [200 1] (send! readable readable-dc))))
          (is (= [403 0] (send! hidden hidden-dc))))))))

;;; --------------------------------- a subscription the sender cannot read -----------------------------------------

(defn- email-unsubscribe-link
  "The `[handler-id hash]` of the first unsubscribe link in `emails`, or nil."
  [emails]
  (let [body (pr-str emails)]
    (when-let [hash (second (re-find #"hash(?:=|&#x3D;)([0-9a-f]+)" body))]
      [(some-> (re-find #"notification-handler-id(?:=|&#x3D;)(\d+)" body) second parse-long) hash])))

(defn- raw-addresses [handler-id]
  (into #{} (keep (comp :value :details))
        (t2/select :model/NotificationRecipient :notification_handler_id handler-id)))

(defn- unsubscribe! [[handler-id hash]]
  (:undo_token (mt/client :post "notification/unsubscribe"
                          {:notification-handler-id handler-id :email address :hash hash})))

(deftest test-send-gives-no-way-to-join-a-subscription-the-actor-cannot-read-test
  (testing "POST /api/notification/send with the ids of a subscription the actor cannot read gives no unsubscribe link
            with which the unsubscribe undo adds the actor's address to that subscription"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-temp [:model/Collection admin-coll        {}
                       :model/Collection rasta-coll        {}
                       :model/Dashboard  {victim-dash :id} {:collection_id (:id admin-coll)}
                       :model/Dashboard  {rasta-dash :id}  {:collection_id (:id rasta-coll)}
                       :model/DashboardCard _              {:dashboard_id           rasta-dash
                                                            :visualization_settings {:virtual_card {:display "text"}
                                                                                     :text         "Some text"}}]
          (perms/grant-collection-readwrite-permissions! (perms/all-users-group) rasta-coll)
          (let [victim  (mt/user-http-request :crowberto :post 200 "notification"
                                              (subscription-body victim-dash [] [{:type    "notification-recipient/user"
                                                                                  :user_id (mt/user->id :crowberto)}]))
                handler (-> victim :handlers first :id)
                own     (-> (mt/user-http-request :rasta :post 200 "notification"
                                                  (subscription-body rasta-dash [] [(raw-recipient address)]))
                            :handlers first :id)
                body    (subscription-body rasta-dash [] [(raw-recipient address)])]
            (testing "premise: Rasta cannot read the subscription, whose handler does not hold the address"
              (mt/user-http-request :rasta :get 403 (str "notification/" (:id victim)))
              (is (not (contains? (raw-addresses handler) address))))
            (testing "control: an unsubscribe of a stored address returns a token, and the undo with it restores that address"
              (is (= #{address} (raw-addresses own)))
              (let [token (unsubscribe! [own (messages/generate-notification-unsubscribe-hash own address)])]
                (is (string? token))
                (is (= #{} (raw-addresses own)))
                (mt/client :post 200 "notification/unsubscribe/undo" {:undo_token token})
                (is (= #{address} (raw-addresses own)))))
            (testing "control: a test send of Rasta's own draft emails the address, with no unsubscribe link"
              (let [[status emails] (test-send! body)]
                (is (= 200 status))
                (is (= [[address]] (mapv :recipients emails)))
                (is (nil? (email-unsubscribe-link emails)))))
            (doseq [[label forged] {"the id of the subscription"            (assoc body :id (:id victim))
                                    "the id of its handler"                 (assoc-in body [:handlers 0 :id] handler)
                                    "both ids"                              (-> (assoc body :id (:id victim))
                                                                                (assoc-in [:handlers 0 :id] handler))
                                    "its handler's id, on the recipient"    (assoc-in body [:handlers 0 :recipients 0 :notification_handler_id] handler)}]
              (testing label
                (let [[status emails]     (test-send! forged)
                      [link-handler hash] (email-unsubscribe-link emails)]
                  (testing (str "the request answered " status "; the email holds no link signed for the handler and the address")
                    (is (not= (messages/generate-notification-unsubscribe-hash handler address) hash)))
                  (when (and hash link-handler)
                    (when-let [token (unsubscribe! [link-handler hash])]
                      (mt/client :post "notification/unsubscribe/undo" {:undo_token token})))
                  (is (not (contains? (raw-addresses handler) address))))))))))))
