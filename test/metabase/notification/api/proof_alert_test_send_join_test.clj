(ns metabase.notification.api.proof-alert-test-send-join-test
  "A test send of an unsaved alert gives no unsubscribe link with which a user adds an address to an alert they cannot
  read."
  (:require
   [buddy.sign.jwt :as jwt]
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- venues-count-query []
  (let [mp (mt/metadata-provider)]
    (lib/aggregate (lib/query mp (lib.metadata/table mp (mt/id :venues))) (lib/count))))

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- alert-body
  [card-id recipients]
  {:payload_type  "notification/card"
   :active        true
   :payload       {:card_id card-id :send_condition "has_result" :send_once false}
   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
   :handlers      [{:channel_type "channel/email" :recipients recipients}]})

(defn- raw-recipient
  [address]
  {:type "notification-recipient/raw-value" :details {:value address}})

(defn- email-unsubscribe-link
  "The `[handler-id hash]` of the first unsubscribe link in the emails of `sent`, or nil. The handler id is nil when
  the link names none."
  [sent]
  (let [body (pr-str (:channel/email sent))]
    (when-let [hash (second (re-find #"hash(?:=|&#x3D;)([0-9a-f]+)" body))]
      [(some-> (re-find #"notification-handler-id(?:=|&#x3D;)(\d+)" body) second parse-long) hash])))

(defn- raw-addresses
  "The raw addresses that the handler `handler-id` stores as recipients."
  [handler-id]
  (set (keep (comp :value :details)
             (t2/select :model/NotificationRecipient :notification_handler_id handler-id
                        :type :notification-recipient/raw-value))))

(defn- test-send!
  "`POST /api/notification/send` by `user` of `body`. Returns `[response link recipients]`: the answer's status and
  body, the [[email-unsubscribe-link]] of the email sent, and the recipients of each email sent."
  [user body]
  (let [response (atom nil)
        sent     (notification.tu/with-captured-channel-send!
                   (reset! response (select-keys (mt/user-http-request-full-response user :post "notification/send" body)
                                                 [:status :body])))]
    [@response (email-unsubscribe-link sent) (mapv :recipients (:channel/email sent))]))

(defn- unsubscribe!
  "`POST /api/notification/unsubscribe` with the link `[handler-id hash]` for `address`, by a client with no session.
  Returns the undo token of the answer, or nil when the unsubscribe was refused."
  [[handler-id hash] address]
  (:undo_token (mt/client :post "notification/unsubscribe"
                          {:notification-handler-id handler-id :email address :hash hash})))

(defn- forged-undo-token
  "An undo token for `handler-id` and `address` in the form the server signs, signed with a key that is not the
  server's."
  [handler-id address]
  (jwt/sign {:aud   "notification-unsubscribe-undo"
             :id    handler-id
             :email address
             :exp   (+ (quot (u/now-epoch-ms) 1000) 300)}
            "not-the-server-key"
            {:alg :hs256}))

(deftest test-send-gives-no-way-to-join-an-alert-the-actor-cannot-read-test
  (testing "POST /api/notification/send with a raw address that carries the handler id of an alert the actor cannot
            read gives no unsubscribe link with which the undo adds the address to that alert"
    (mt/with-non-admin-groups-no-root-collection-perms
      (mt/with-fake-inbox
        (notification.tu/with-channel-fixtures [:channel/email]
          (mt/with-model-cleanup [:model/Notification]
            (mt/with-temp [:model/Collection admin-coll        {}
                           :model/Card       {victim-card :id} {:collection_id (:id admin-coll)
                                                                :dataset_query (venues-count-query)}
                           :model/Card       {rasta-card :id}  {:collection_id (t2/select-one-pk :model/Collection
                                                                                                 :personal_owner_id (mt/user->id :rasta))
                                                                :dataset_query (venues-count-query)}]
              (let [address   "outsider@example.com"
                    victim    (mt/user-http-request :crowberto :post 200 "notification"
                                                    (alert-body victim-card [{:type    "notification-recipient/user"
                                                                              :user_id (mt/user->id :crowberto)}]))
                    handler   (-> victim :handlers first :id)
                    own-alert (mt/user-http-request :rasta :post 200 "notification"
                                                    (alert-body rasta-card [(raw-recipient address)]))
                    own       (-> own-alert :handlers first :id)]
                (testing "premise: Rasta cannot read the alert"
                  (mt/user-http-request :rasta :get 403 (str "notification/" (:id victim))))
                (testing "premise: the alert's email handler holds no recipient with the address"
                  (is (pos-int? handler))
                  (is (not (contains? (raw-addresses handler) address))))
                (testing "control: the undo refuses a token for the alert's handler and the address that the server did not sign"
                  (is (= "Invalid undo token."
                         (mt/client :post 400 "notification/unsubscribe/undo"
                                    {:undo_token (forged-undo-token handler address)})))
                  (is (not (contains? (raw-addresses handler) address))))
                (testing "control: an unsubscribe of a stored address returns a token, and the undo with it restores that address"
                  (is (= #{address} (raw-addresses own)))
                  (let [token (unsubscribe! [own (messages/generate-notification-unsubscribe-hash own address)] address)]
                    (is (string? token))
                    (is (= #{} (raw-addresses own)))
                    (is (=? {:status "success"}
                            (mt/client :post 200 "notification/unsubscribe/undo" {:undo_token token})))
                    (is (= #{address} (raw-addresses own)))))
                (testing "control: a test send of Rasta's own draft emails the address, with no unsubscribe link"
                  (let [[response link recipients] (test-send! :rasta (alert-body rasta-card [(raw-recipient address)]))]
                    (is (=? {:status 200 :body {:status "sent"}} response))
                    (is (= [[address]] recipients))
                    (is (nil? link))))
                (let [[_response [link-handler hash]]
                      (test-send! :rasta (alert-body rasta-card [(assoc (raw-recipient address)
                                                                        :notification_handler_id handler)]))]
                  (testing "the test email holds no unsubscribe link signed for the alert's handler and the address"
                    (is (not= (messages/generate-notification-unsubscribe-hash handler address) hash)))
                  (testing "the unsubscribe and undo with the link of the test email leave the alert's recipients as they were"
                    (when (and hash link-handler)
                      (when-let [token (unsubscribe! [link-handler hash] address)]
                        (mt/client :post "notification/unsubscribe/undo" {:undo_token token})))
                    (is (not (contains? (raw-addresses handler) address)))))))))))))
