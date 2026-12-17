(ns metabase-enterprise.advanced-permissions.api.subscription-test
  "Permissions tests for API that needs to be enforced by Application Permissions to create and edit alerts/subscriptions."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.advanced-permissions.api.subscription-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.test :as mt]
   [metabase.users.models.user :as user]
   [metabase.util :as u]))

(defmacro ^:private with-subscription-disabled-for-all-users!
  "Temporarily remove `subscription` permission for group `All Users`, execute `body` then re-grant it.
  Use it when we need to isolate a user's permissions during tests."
  [& body]
  `(try
     (perms/revoke-application-permissions! (perms/all-users-group) :subscription)
     ~@body
     (finally
       (perms/grant-application-permissions! (perms/all-users-group) :subscription))))

(deftest pulse-permissions-test
  (testing "/api/pulse/*"
    (with-subscription-disabled-for-all-users!
      (mt/with-user-in-groups [group {:name "New Group"}
                               user [group]]
        (mt/with-temp [:model/Card card {:dataset_query (mt/mbql-query products
                                                          {:aggregation [[:sum $price]
                                                                         [:avg $price]]
                                                           :breakout    [$category
                                                                         !year.created_at]})}
                       :model/Pulse pulse {:creator_id (u/the-id user)}]
          (let [pulse-default {:name     "A Pulse"
                               :cards    [{:id          (:id card)
                                           :include_csv true
                                           :include_xls false}]
                               :channels [{:enabled       true
                                           :channel_type  "email"
                                           :schedule_type "daily"
                                           :schedule_hour 12
                                           :recipients    []}]}
                create-pulse (fn [status]
                               (testing "create pulse"
                                 (mt/user-http-request user :post status "pulse"
                                                       pulse-default)))
                update-pulse (fn [status]
                               (testing "update pulse"
                                 (mt/user-http-request user :put status (format "pulse/%d" (:id pulse))
                                                       (merge pulse-default {:name "New Name"}))))
                get-form     (fn [status]
                               (testing "get form input"
                                 (mt/user-http-request user :get status "pulse/form_input")))
                get-channel-form (fn [status]
                                   (testing "get channel form input"
                                     (mt/user-http-request user :get status "channel/form-input")))]
            (testing "user's group has no subscription permissions"
              (perms/revoke-application-permissions! group :subscription)
              (testing "should succeed if `advanced-permissions` is disabled"
                (mt/with-premium-features #{}
                  (create-pulse 200)
                  (update-pulse 200)
                  (get-form 200)
                  (get-channel-form 200)))
              (testing "should fail if `advanced-permissions` is enabled"
                (mt/with-premium-features #{:advanced-permissions}
                  (create-pulse 403)
                  (update-pulse 403)
                  (get-form 403)
                  (get-channel-form 403))))
            (testing "User's group with subscription permission"
              (perms/grant-application-permissions! group :subscription)
              (mt/with-premium-features #{:advanced-permissions}
                (testing "should succeed if `advanced-permissions` is enabled"
                  (create-pulse 200)
                  (update-pulse 200)
                  (get-form 200)
                  (get-channel-form 200))))))))))

(deftest pulse-raw-email-recipient-diff-test
  (testing "PUT /api/pulse/:id — adding a raw-email recipient requires subscription permissions, also when the
            channel already has other raw-email recipients"
    (with-subscription-disabled-for-all-users!
      (mt/with-user-in-groups [group {:name "New Group"}
                               user  [group]]
        (mt/with-temp [:model/Pulse        pulse {:creator_id (u/the-id user)}
                       :model/PulseChannel _     {:pulse_id      (:id pulse)
                                                  :channel_type  :email
                                                  :schedule_type :daily
                                                  :schedule_hour 12
                                                  :enabled       true
                                                  :details       {:emails ["old@external.com"]}}]
          ;; :monitoring passes the endpoint's top-level gate; without :subscription the user may update the
          ;; pulse but must not be able to add recipients
          (perms/grant-application-permissions! group :monitoring)
          (mt/with-premium-features #{:advanced-permissions}
            (let [update-recipients (fn [status recipients]
                                      (mt/user-http-request user :put status (format "pulse/%d" (:id pulse))
                                                            {:channels [{:enabled       true
                                                                         :channel_type  "email"
                                                                         :schedule_type "daily"
                                                                         :schedule_hour 12
                                                                         :recipients    recipients}]}))]
              (testing "keeping the existing raw-email recipient is allowed"
                (update-recipients 200 [{:email "old@external.com"}]))
              (testing "adding a new raw-email recipient is rejected"
                (update-recipients 403 [{:email "old@external.com"}
                                        {:email "new@external.com"}])))))))))

(deftest send-time-attachment-perm-drift-test
  (testing "Subscription attachments are gated by the subscription creator's send-time download perms (GH #71696)"
    ;; Regression test for PR #66827. The bug: result-attachment used (:creator_id card) — the card author —
    ;; instead of the subscription creator. The check must use the subscription creator at send time so that
    ;; perm drift between save time and send time is honored, and so the card author's perms (which are
    ;; unrelated to the subscription) don't accidentally gate every subscription using their cards.
    ;;
    ;; with-restored-data-perms! is required because this test mutates the All Users group perms,
    ;; which would otherwise leak into subsequent tests in the same namespace.
    (mt/with-premium-features #{:advanced-permissions}
      (perms.test-util/with-restored-data-perms!
        (notification.tu/with-notification-testing-setup!
          (notification.tu/with-channel-fixtures [:channel/email]
            (mt/with-model-cleanup [:model/User]
              (let [[{sub-creator-id :id}] (user/create-users! [{:email "drift@example.com"}])]
                (mt/with-temp [:model/PermissionsGroup           {group-id :id}       {}
                               :model/PermissionsGroupMembership _                    {:user_id sub-creator-id :group_id group-id}]
                  ;; Subscription creator initially has full download perms on the products table.
                  ;; The card is authored by crowberto (admin) — never the subscription creator.
                  (perms/set-database-permission! group-id (mt/id) :perms/view-data :unrestricted)
                  (perms/set-table-permission! group-id (mt/id :products) :perms/create-queries :query-builder)
                  (perms/set-table-permission! group-id (mt/id :products) :perms/download-results :one-million-rows)
                  (notification.tu/with-dashboard-notification
                    [notification {:dashboard     {:name "drift-test-dashboard"}
                                   :dashcards     [{:card        {:creator_id    (mt/user->id :crowberto)
                                                                  :dataset_query (mt/mbql-query products {:limit 5})}
                                                    :dashcard    {:row 0 :col 0}
                                                    :include_csv true}]
                                   :notification  {:creator_id sub-creator-id}
                                   :subscriptions [notification.tu/default-cron-subscription]
                                   :handlers      [(notification.tu/email-handler [sub-creator-id])]}]
                    (letfn [(csv-attachments-of [captured]
                              (->> (get captured :channel/email)
                                   (mapcat :message)
                                   (filter #(= "text/csv" (:content-type %)))))]
                      (testing "subscription creator with full download perms → CSV attachment included"
                        (let [captured (notification.tu/send-dashboard-notification! notification)]
                          (is (seq (csv-attachments-of captured))
                              "expected at least one CSV attachment when subscription creator has full perms")))
                      (testing "after subscription creator's perms drift to :no → CSV attachment is dropped"
                        ;; Must revoke from BOTH the user's group AND the All Users group, since the user
                        ;; is implicitly in All Users and download-perms-level takes the max across groups.
                        (perms/set-table-permission! group-id (mt/id :products) :perms/download-results :no)
                        (perms/set-table-permission! (perms/all-users-group) (mt/id :products) :perms/download-results :no)
                        (let [captured (notification.tu/send-dashboard-notification! notification)]
                          (is (empty? (csv-attachments-of captured))
                              "expected CSV attachment to be dropped after subscription creator's perms drift to :no"))))))))))))))

(deftest dashboard-notification-permissions-test
  (testing "/api/notification with a dashboard payload"
    (with-subscription-disabled-for-all-users!
      (mt/with-model-cleanup [:model/Notification]
        (mt/with-user-in-groups [group {:name "New Group"}
                                 user [group]]
          (notification.tu/with-channel-fixtures [:channel/email]
            (notification.tu/with-dashboard-notification
              [notification {:notification {:creator_id (u/the-id user)}
                             :subscriptions [{:type          :notification-subscription/cron
                                              :cron_schedule "0 0 8 * * ?"}]
                             :handlers      [{:channel_type :channel/email
                                              :recipients   [{:type    :notification-recipient/user
                                                              :user_id (u/the-id user)}]}]}]
              (let [body          (-> (mt/user-http-request :crowberto :get 200 (format "notification/%d" (:id notification)))
                                      (dissoc :creator_id))
                    create-body   {:payload_type  "notification/dashboard"
                                   :payload       (select-keys (:payload body) [:dashboard_id :dashboard_subscription_dashcards])
                                   :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 8 * * ?"}]
                                   :handlers      [{:channel_type "channel/email"
                                                    :recipients   [{:type "notification-recipient/user" :user_id (u/the-id user)}]}]}
                    create!       (fn [status]
                                    (testing "create"
                                      (mt/user-http-request user :post status "notification" create-body)))
                    update!       (fn [status]
                                    (testing "update"
                                      (mt/user-http-request user :put status (format "notification/%d" (:id notification)) body)))
                    send!         (fn [status url & request-body]
                                    (let [result (volatile! nil)
                                          sent   (notification.tu/with-captured-channel-send!
                                                   (vreset! result (apply mt/user-http-request user :post status url request-body)))]
                                      (if (= 200 status)
                                        (do (is (= {:status "sent"} @result))
                                            (is (=? {:channel/email [{:recipients [(:email user)]}]} sent)))
                                        (is (empty? sent)))))
                    send-unsaved! (fn [status]
                                    (testing "test send of an unsaved notification"
                                      (send! status "notification/send" create-body)))
                    send-saved!   (fn [status]
                                    (testing "test send of a saved notification"
                                      (send! status (format "notification/%d/send" (:id notification)))))]
                (testing "user's group has no subscription permissions"
                  (perms/revoke-application-permissions! group :subscription)
                  (testing "should succeed if `advanced-permissions` is disabled"
                    (mt/with-premium-features #{}
                      (create! 200)
                      (update! 200)
                      (send-unsaved! 200)
                      (send-saved! 200)))
                  (testing "should fail if `advanced-permissions` is enabled"
                    (mt/with-premium-features #{:advanced-permissions}
                      (create! 403)
                      (update! 403)
                      (send-unsaved! 403)
                      (send-saved! 403)
                      (testing "update that changes the payload type"
                        (mt/user-http-request user :put 403 (format "notification/%d" (:id notification))
                                              (assoc body :payload_type "notification/system-event"))))))
                (testing "user's group with subscription permission"
                  (perms/grant-application-permissions! group :subscription)
                  (mt/with-premium-features #{:advanced-permissions}
                    (create! 200)
                    (update! 200)
                    (send-unsaved! 200)
                    (send-saved! 200)))))))))))
