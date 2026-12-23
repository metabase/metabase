(ns metabase.notification.api.proof-later-findings-test
  "Mistakes in the update of an alert or a dashboard subscription that a later review found. Each test asserts the
  correct behavior."
  (:require
   [clojure.test :refer :all]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.subscription :as tools.subscription]
   [metabase.notification.api.notification :as api.notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(comment tools.subscription/keep-me)

(use-fixtures :once (fixtures/initialize :test-users :notifications))

(defn- put!
  "The `[status body]` of `user`'s `PUT` of the notification `id` as the user reads it, changed by `f`."
  [user id f]
  (let [url (str "notification/" id)]
    ((juxt :status :body)
     (mt/user-http-request-full-response
      user :put url (f (dissoc (mt/user-http-request user :get 200 url) :creator :creator_id))))))

(deftest update-of-only-the-question-is-stored-test
  (testing "PUT /api/notification/:id with another card_id stores the new question"
    (mt/with-temp [:model/Card {new-id :id} {}]
      (doseq [[label changes] {"control: when send_once changes too" {:card_id new-id :send_once true}
                               "when nothing else changes"           {:card_id new-id}}]
        (testing label
          (notification.tu/with-card-notification [{id :id payload-id :payload_id} {}]
            (let [[status] (put! :crowberto id #(update % :payload (fn [payload] (-> payload (dissoc :card) (merge changes)))))]
              (is (= 200 status))
              (is (= new-id (t2/select-one-fn :card_id :model/NotificationCard :id payload-id))))))))))

(deftest alert-with-a-stored-mismatched-handler-can-be-turned-off-test
  (testing "An alert whose stored email handler names a webhook, which an earlier version accepted, takes the update that
            turns it off"
    (mt/with-temp [:model/Channel {webhook-id :id} {:type    :channel/http
                                                    :details {:url "https://example.com/webhook" :auth-method "none"}}]
      (doseq [[label stored] {"control: a handler in the present shape" {}
                              "an email handler that names a webhook"   {:channel_id webhook-id}}]
        (testing label
          (notification.tu/with-card-notification
            [{id :id} {:notification {:creator_id (mt/user->id :rasta)}
                       :handlers     [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
            (when (seq stored)
              (t2/update! (t2/table-name :model/NotificationHandler) {:notification_id id} stored))
            (let [[status answer] (put! :rasta id #(assoc % :active false))]
              (is (= 200 status) (pr-str answer))
              (is (false? (t2/select-one-fn :active :model/Notification :id id))))))))))

(defn- mcp-archive!
  "Archive the subscription `id` through MCP as `user`. Returns nil, or the error."
  [user id]
  (let [{:keys [result error]} (mt/with-current-user (mt/user->id user)
                                 (registry/call-tool v2.tu/all-scopes nil "subscription_write"
                                                     {:method "update" :id id :archived true}))]
    (or error (when (:isError result) (:content result)))))

(deftest mcp-archive-keeps-an-unsubscribe-of-another-user-test
  (testing "An archive of a subscription through MCP does not put back a recipient who unsubscribed after the archive
            read the subscription"
    (let [recipients (fn [id]
                       (into #{} (map :user_id)
                             (t2/select :model/NotificationRecipient
                                        :notification_handler_id [:in (t2/select-pks-vec :model/NotificationHandler :notification_id id)])))
          rasta      (mt/user->id :rasta)
          lucky      (mt/user->id :lucky)
          leave!     #(mt/user-http-request :lucky :post 204 (format "notification/%d/unsubscribe" %))
          attempt!   (fn [f]
                       (notification.tu/with-dashboard-notification
                         [{id :id} {:notification  {:creator_id rasta}
                                    :subscriptions [{:type          :notification-subscription/cron
                                                     :cron_schedule "0 0 9 * * ? *"}]
                                    :handlers      [(notification.tu/email-handler [rasta lucky])]}]
                         (f id)
                         (recipients id)))]
      (testing "control: the archive alone keeps both recipients"
        (is (= #{rasta lucky} (attempt! #(is (nil? (mcp-archive! :rasta %)))))))
      (testing "control: the unsubscribe alone removes Lucky"
        (is (= #{rasta} (attempt! leave!))))
      (testing "the unsubscribe after the archive's first read of the whole subscription, and before its write"
        (is (= #{rasta}
               (attempt! (fn [id]
                           (let [fetch   (mt/original-fn #'api.notification/fetch-notification)
                                 pending (atom true)]
                             (mt/with-dynamic-fn-redefs
                               [api.notification/fetch-notification
                                (fn [fetched-id]
                                  (u/prog1 (fetch fetched-id)
                                    (when (compare-and-set! pending true false)
                                      (leave! id))))]
                               (is (nil? (mcp-archive! :rasta id))))
                             (testing "premise: the unsubscribe ran"
                               (is (false? @pending))))))))))))
