(ns metabase.notification.api.unsubscribe-test
  (:require
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.config.core :as config]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest unsubscribe-hash-test
  (mt/with-temporary-setting-values [site-uuid-for-unsubscribing-url "08534993-94c6-4bac-a1ad-86c9668ee8f5"]
    (let [email "rasta@pasta.com"
          notification-handler-id 12345678
          expected-hash "f3cfa7bc3021186b2abeceac80c3e75524457203e54d27744672e320c65df51a98674961b38683d84d8b36f4b12b310489235dd08e5a9b8464dc8fec51c3d3f4"]
      (testing "We generate a cryptographic hash to validate unsubscribe URLs"
        (is (= expected-hash (messages/generate-notification-unsubscribe-hash notification-handler-id email))))
      (testing "The hash value depends on the notification-id, email, and site-uuid"
        (let [alternate-site-uuid "aa147515-ade9-4298-ac5f-c7e42b69286d"
              alternate-hashes [(messages/generate-notification-unsubscribe-hash 87654321 email)
                                (messages/generate-notification-unsubscribe-hash notification-handler-id "hasta@lavista.com")
                                (mt/with-temporary-setting-values [site-uuid-for-unsubscribing-url alternate-site-uuid]
                                  (messages/generate-notification-unsubscribe-hash notification-handler-id email))]]
          (is (= 3 (count (distinct (remove #{expected-hash} alternate-hashes))))))))))

(defn api:unsubscribe
  ([expected-status handler-id email]
   (api:unsubscribe expected-status handler-id email
                    (messages/generate-notification-unsubscribe-hash handler-id email)))
  ([expected-status handler-id email hash]
   (mt/client :post expected-status "notification/unsubscribe"
              {:notification-handler-id handler-id
               :email    email
               :hash     hash})))

(deftest unsubscribe-test
  (mt/with-premium-features #{:audit-app}
    (testing "POST /api/notification/unsubscribe"
      (let [email "test@metabase.com"]
        (testing "Invalid hash"
          (is (= "Invalid hash."
                 (api:unsubscribe 400 1 email "fake-hash"))))
        (testing "Valid hash but email doesn't exist"
          (notification.tu/with-card-notification
            [notification {:handlers [{:channel_type :channel/email
                                       :recipients   []}]}]
            (let [handler-id (-> notification :handlers first :id)]
              (is (= "Email doesn't exist."
                     (api:unsubscribe 400 handler-id email))))))
        (testing "Valid hash and email"
          (notification.tu/with-card-notification
            [notification {:handlers [{:channel_type :channel/email
                                       :recipients   [{:type    :notification-recipient/raw-value
                                                       :details {:value email}}]}]}]
            (let [handler-id (-> notification :handlers first :id)]
              (is (=? {:status     "success"
                       :title      "Card notification test card"
                       :undo_token (mt/malli=? string?)}
                      (api:unsubscribe 200 handler-id email)))
              (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id)))
              (is (= {:topic    :notification-unsubscribe-ex
                      :user_id  nil
                      :model    "NotificationHandler"
                      :model_id handler-id
                      :details  {:email "test@metabase.com"}}
                     (mt/latest-audit-log-entry :notification-unsubscribe-ex))))))))))

(deftest unsubscribe-undo-rejects-email-hash-test
  (notification.tu/with-card-notification
    [notification {:handlers [{:channel_type :channel/email
                               :recipients   []}]}]
    (let [handler-id (-> notification :handlers first :id)
          email      "test@metabase.com"
          hash       (messages/generate-notification-unsubscribe-hash handler-id email)]
      (mt/client :post 400 "notification/unsubscribe/undo"
                 {:notification-handler-id handler-id :email email :hash hash})
      (is (= "Invalid undo token."
             (mt/client :post 400 "notification/unsubscribe/undo" {:undo_token hash})))
      (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id))))))

(deftest unsubscribe-undo-test
  (mt/with-premium-features #{:audit-app}
    (let [email "test@metabase.com"]
      (notification.tu/with-card-notification
        [notification {:handlers [{:channel_type :channel/email
                                   :recipients   [{:type    :notification-recipient/raw-value
                                                   :details {:value email}}]}]}]
        (let [handler-id (-> notification :handlers first :id)
              token      (:undo_token (api:unsubscribe 200 handler-id email))
              undo       (fn [status undo-token]
                           (mt/client :post status "notification/unsubscribe/undo" {:undo_token undo-token}))]
          (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id)))
          (testing "Undo restores the removed recipient"
            (is (= {:status "success" :title "Card notification test card"}
                   (undo 200 token)))
            (is (=? [{:notification_handler_id handler-id
                      :type                    :notification-recipient/raw-value
                      :details                 {:value email}}]
                    (t2/select :model/NotificationRecipient :notification_handler_id handler-id)))
            (is (= {:topic    :notification-unsubscribe-undo-ex
                    :user_id  nil
                    :model    "NotificationHandler"
                    :model_id handler-id
                    :details  {:email email}}
                   (mt/latest-audit-log-entry :notification-unsubscribe-undo-ex))))
          (testing "Retrying Undo does not add another recipient"
            (is (= "Email already exist." (undo 400 token)))
            (is (= 1 (t2/count :model/NotificationRecipient :notification_handler_id handler-id)))))))))

(deftest unsubscribe-duplicate-address-test
  (testing "unsubscribing an address a handler has twice removes both, and undo restores one"
    (let [email "dup@metabase.com"]
      (notification.tu/with-card-notification
        [notification {:handlers [{:channel_type :channel/email
                                   :recipients   [{:type    :notification-recipient/raw-value
                                                   :details {:value email}}]}]}]
        (let [handler-id (-> notification :handlers first :id)
              addresses  #(t2/select-fn-vec (comp :value :details) :model/NotificationRecipient
                                            :notification_handler_id handler-id)]
          (notification.tu/without-proof (t2/insert! :model/NotificationRecipient {:notification_handler_id handler-id
                                                                                   :type                    :notification-recipient/raw-value
                                                                                   :details                 {:value email}}))
          (is (= [email email] (addresses)))
          (let [token (:undo_token (api:unsubscribe 200 handler-id email))]
            (is (empty? (addresses)))
            (testing "undo"
              (mt/client :post 200 "notification/unsubscribe/undo" {:undo_token token})
              (is (= [email] (addresses))))))))))

(defn- undo-audit-handler-ids
  "The handler ids among `handler-ids` that have an undo audit row, one entry per row."
  [handler-ids]
  (sort (t2/select-fn-vec :model_id :model/AuditLog
                          :topic "notification-unsubscribe-undo-ex" :model_id [:in handler-ids])))

(deftest unsubscribe-undo-deleted-handler-test
  (testing "undo of a handler-id link whose handler was deleted is a 404"
    (let [email "test@metabase.com"]
      (notification.tu/with-card-notification
        [notification {:handlers [{:channel_type :channel/email
                                   :recipients   [{:type    :notification-recipient/raw-value
                                                   :details {:value email}}]}]}]
        (let [handler-id (-> notification :handlers first :id)
              token      (:undo_token (api:unsubscribe 200 handler-id email))]
          (t2/delete! :model/NotificationHandler :id handler-id)
          (is (= "Not found."
                 (mt/client :post 404 "notification/unsubscribe/undo" {:undo_token token}))))))))

(deftest unsubscribe-undo-expired-token-test
  (notification.tu/with-card-notification
    [notification {:handlers [{:channel_type :channel/email :recipients []}]}]
    (let [handler-id (-> notification :handlers first :id)
          token      (mt/with-clock #t "2020-01-01T00:00Z[UTC]"
                       (messages/unsubscribe-undo-token "notification-unsubscribe-undo" handler-id "test@metabase.com"))]
      (is (= "Invalid undo token."
             (mt/client :post 400 "notification/unsubscribe/undo" {:undo_token token})))
      (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id handler-id))))))

;;; --------------------------------- links the old pulse system emailed (GDGT-3652) ---------------------------------

(deftest pulse-unsubscribe-hash-test
  (mt/with-temporary-setting-values [site-uuid-for-unsubscribing-url "08534993-94c6-4bac-a1ad-86c9668ee8f5"]
    (let [email         "rasta@pasta.com"
          pulse-id      12345678
          expected-hash "37bc76b4a24279eb90a71c129a629fb8626ad0089f119d6d095bc5135377f2e2884ad80b037495f1962a283cf57cdbad031fd1f06a21d86a40bba7fe674802dd"]
      (testing "We generate a cryptographic hash to validate the unsubscribe URLs the old pulse system emailed"
        (is (= expected-hash (messages/generate-pulse-unsubscribe-hash pulse-id email))))
      (testing "The hash value depends on the pulse-id, email, and site-uuid"
        (let [alternate-site-uuid "aa147515-ade9-4298-ac5f-c7e42b69286d"
              alternate-hashes    [(messages/generate-pulse-unsubscribe-hash 87654321 email)
                                   (messages/generate-pulse-unsubscribe-hash pulse-id "hasta@lavista.com")
                                   (mt/with-temporary-setting-values [site-uuid-for-unsubscribing-url alternate-site-uuid]
                                     (messages/generate-pulse-unsubscribe-hash pulse-id email))]]
          (is (= 3 (count (distinct (remove #{expected-hash} alternate-hashes))))))))))

(defn- api:unsubscribe-pulse
  ([expected-status pulse-id email]
   (api:unsubscribe-pulse expected-status pulse-id email (messages/generate-pulse-unsubscribe-hash pulse-id email)))
  ([expected-status pulse-id email hash]
   (mt/client :post expected-status "notification/unsubscribe" {:pulse-id pulse-id :email email :hash hash})))

(defn- email-handler [& emails]
  {:channel_type :channel/email
   :recipients   (mapv (fn [email] {:type :notification-recipient/raw-value :details {:value email}}) emails)})

(defn- legacy!
  "Mark the dashboard `notification` as migrated from the Pulse `pulse-id`."
  [notification pulse-id]
  (notification.tu/without-proof (t2/update! :model/NotificationDashboard :id (:payload_id notification) {:legacy_pulse_id pulse-id})))

(defn- handler-emails [notification]
  (into {} (map (fn [{:keys [id]}]
                  [id (into #{} (map #(-> % :details :value))
                            (t2/select :model/NotificationRecipient :notification_handler_id id
                                       :type :notification-recipient/raw-value))]))
        (t2/select :model/NotificationHandler :notification_id (:id notification))))

(deftest unsubscribe-old-pulse-link-test
  (mt/with-premium-features #{:audit-app}
    (let [email    "test@metabase.com"
          pulse-id 987654]
      (notification.tu/with-dashboard-notification
        [notification {:handlers [(email-handler email "other@metabase.com")
                                  (email-handler "unrelated@metabase.com")]}]
        (legacy! notification pulse-id)
        (let [[with-email without-email] (map :id (:handlers notification))]
          (testing "the pulse link removes the address from the notification's email handlers"
            (is (=? {:status "success" :title notification.tu/default-dashboard-name :undo_token (mt/malli=? string?)}
                    (api:unsubscribe-pulse 200 pulse-id email)))
            (is (= {with-email #{"other@metabase.com"} without-email #{"unrelated@metabase.com"}}
                   (handler-emails notification))))
          (testing "one audit entry per affected handler, naming the legacy pulse"
            (is (= {:topic    :notification-unsubscribe-ex
                    :user_id  nil
                    :model    "NotificationHandler"
                    :model_id with-email
                    :details  {:email email :legacy_pulse_id pulse-id}}
                   (mt/latest-audit-log-entry :notification-unsubscribe-ex))))
          (testing "the notification stays active"
            (is (true? (t2/select-one-fn :active :model/Notification :id (:id notification))))))))))

(deftest unsubscribe-old-pulse-link-last-recipient-test
  (let [email "test@metabase.com"]
    (notification.tu/with-dashboard-notification
      [notification {:handlers [(email-handler email)]}]
      (legacy! notification 987654)
      (api:unsubscribe-pulse 200 987654 email)
      (testing "the last recipient leaving keeps the notification active, with no recipients"
        (is (true? (t2/select-one-fn :active :model/Notification :id (:id notification))))
        (is (not (t2/exists? :model/NotificationRecipient :notification_handler_id (-> notification :handlers first :id))))))))

(deftest unsubscribe-old-pulse-link-split-pulse-undo-test
  (testing "a pulse split into several notifications is unsubscribed from all, and undo restores only what was removed"
    (mt/with-premium-features #{:audit-app}
      (let [email "test@metabase.com"]
        (notification.tu/with-dashboard-notification
          [n1 {:handlers [(email-handler email)]}]
          (notification.tu/with-dashboard-notification
            [n2 {:handlers [(email-handler email "kept@metabase.com") (email-handler "never@metabase.com")]}]
            (legacy! n1 987654)
            (legacy! n2 987654)
            (let [[h1] (map :id (:handlers n1))
                  [h2 h3] (map :id (:handlers n2))
                  token (:undo_token (api:unsubscribe-pulse 200 987654 email))]
              (is (= {h1 #{}} (handler-emails n1)))
              (is (= {h2 #{"kept@metabase.com"} h3 #{"never@metabase.com"}} (handler-emails n2)))
              (is (= 2 (t2/count :model/AuditLog :topic "notification-unsubscribe-ex")))
              (testing "undo"
                (is (=? {:status "success"} (mt/client :post 200 "notification/unsubscribe/undo" {:undo_token token})))
                (is (= {h1 #{email}} (handler-emails n1)))
                (is (= {h2 #{email "kept@metabase.com"} h3 #{"never@metabase.com"}} (handler-emails n2)))
                (is (= "Email already exist."
                       (mt/client :post 400 "notification/unsubscribe/undo" {:undo_token token})))))))))))

(deftest unsubscribe-old-pulse-link-rejections-test
  (let [email "test@metabase.com"]
    (notification.tu/with-dashboard-notification
      [notification {:handlers [(email-handler email)]}]
      (legacy! notification 987654)
      (let [handler-id (-> notification :handlers first :id)
            untouched? #(= {handler-id #{email}} (handler-emails notification))]
        (testing "a hash over another pulse id or email is invalid"
          (is (= "Invalid hash." (api:unsubscribe-pulse 400 987654 email (messages/generate-pulse-unsubscribe-hash 1 email))))
          (is (= "Invalid hash." (api:unsubscribe-pulse 400 987654 email (messages/generate-pulse-unsubscribe-hash 987654 "x@metabase.com")))))
        (testing "a handler hash is not valid for a pulse id"
          (is (= "Invalid hash." (api:unsubscribe-pulse 400 987654 email (messages/generate-notification-unsubscribe-hash 987654 email)))))
        (testing "exactly one of the two ids"
          (is (= "Provide exactly one of notification-handler-id and pulse-id."
                 (mt/client :post 400 "notification/unsubscribe"
                            {:pulse-id 987654 :notification-handler-id handler-id :email email
                             :hash (messages/generate-pulse-unsubscribe-hash 987654 email)})))
          (is (= "Provide exactly one of notification-handler-id and pulse-id."
                 (mt/client :post 400 "notification/unsubscribe" {:email email :hash "x"}))))
        (testing "a valid hash for a pulse no notification came from is a 404"
          (is (= "Not found." (api:unsubscribe-pulse 404 987655 email))))
        (testing "a valid hash for an address that is not subscribed is a 400"
          (is (= "Email doesn't exist." (api:unsubscribe-pulse 400 987654 "nobody@metabase.com"))))
        (is (untouched?))))))

(deftest unsubscribe-old-pulse-link-undo-deleted-handler-test
  (mt/with-premium-features #{:audit-app}
    (let [email "test@metabase.com"]
      (doseq [[deleted-label pick-deleted] [["first" first] ["second" second]]]
        (testing (str "undo of a pulse link whose " deleted-label " handler was deleted restores the other one")
          (notification.tu/with-dashboard-notification
            [notification {:handlers [(email-handler email) (email-handler email)]}]
            (legacy! notification 987654)
            (let [handler-ids (mapv :id (:handlers notification))
                  deleted     (pick-deleted handler-ids)
                  [survivor]  (remove #{deleted} handler-ids)
                  token       (:undo_token (api:unsubscribe-pulse 200 987654 email))]
              (t2/delete! :model/NotificationHandler :id deleted)
              (is (= {:status "success" :title notification.tu/default-dashboard-name}
                     (mt/client :post 200 "notification/unsubscribe/undo" {:undo_token token})))
              (is (= {survivor #{email}} (handler-emails notification)))
              (when config/ee-available?
                (is (= [survivor] (undo-audit-handler-ids handler-ids)))))))))))

(deftest unsubscribe-old-pulse-link-undo-deleted-notification-test
  (testing "undo of a pulse link whose handlers are all gone is a 404"
    (let [email "test@metabase.com"]
      (notification.tu/with-dashboard-notification
        [notification {:handlers [(email-handler email) (email-handler email)]}]
        (legacy! notification 987654)
        (let [token (:undo_token (api:unsubscribe-pulse 200 987654 email))]
          (t2/delete! :model/Notification :id (:id notification))
          (is (= "Not found."
                 (mt/client :post 404 "notification/unsubscribe/undo" {:undo_token token}))))))))

(deftest unsubscribe-old-pulse-link-undo-audits-only-restored-test
  (testing "undo audits only the handlers it restored, not one that already had the address again"
    (mt/with-premium-features #{:audit-app}
      (let [email "test@metabase.com"]
        (notification.tu/with-dashboard-notification
          [notification {:handlers [(email-handler email) (email-handler email)]}]
          (legacy! notification 987654)
          (let [[h1 h2 :as handler-ids] (mapv :id (:handlers notification))
                token                   (:undo_token (api:unsubscribe-pulse 200 987654 email))]
            (notification.tu/without-proof (t2/insert! :model/NotificationRecipient {:type                    :notification-recipient/raw-value
                                                                                     :details                 {:value email}
                                                                                     :notification_handler_id h2}))
            (is (=? {:status "success"}
                    (mt/client :post 200 "notification/unsubscribe/undo" {:undo_token token})))
            (is (= {h1 #{email} h2 #{email}} (handler-emails notification)))
            (when config/ee-available?
              (is (= [h1] (undo-audit-handler-ids handler-ids))))))))))
