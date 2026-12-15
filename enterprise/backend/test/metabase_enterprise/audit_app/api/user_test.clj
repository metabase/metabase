(ns metabase-enterprise.audit-app.api.user-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.audit-app.permissions-test :as ee-perms-test]
   [metabase.audit-app.core :as audit]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.models.permissions :as perms]
   [metabase.permissions.models.permissions-group :as perms-group]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(deftest delete-subscriptions-test
  (testing "DELETE /api/ee/audit-app/user/:id/subscriptions"
    (testing "Should require a token with `:audit-app`"
      (mt/with-premium-features #{}
        (mt/with-temp [:model/User {user-id :id}]
          (mt/assert-has-premium-feature-error "Audit app" (mt/user-http-request user-id
                                                                                 :delete 402
                                                                                 (format "ee/audit-app/user/%d/subscriptions" user-id))))))
    (mt/with-premium-features #{:audit-app}
      (doseq [run-type [:admin :non-admin]]
        (mt/with-temp [:model/User                  {user-id :id} {}
                       :model/Card                  {card-id :id} {}
                       ;; DashboardSubscription, created by this User; multiple recipients
                       :model/Dashboard             {dashboard-id :id}      {}
                       :model/DashboardCard         {dashcard-id :id}      {:dashboard_id dashboard-id
                                                                            :card_id      card-id}
                       :model/Pulse                 {dash-sub-id :id}      {:dashboard_id dashboard-id
                                                                            :creator_id   user-id}
                       :model/PulseCard             _                      {:pulse_id          dash-sub-id
                                                                            :card_id           card-id
                                                                            :dashboard_card_id dashcard-id}
                       :model/PulseChannel          {dash-sub-chan-id :id} {:pulse_id dash-sub-id}
                       :model/PulseChannelRecipient _                      {:user_id          user-id
                                                                            :pulse_channel_id dash-sub-chan-id}
                       :model/PulseChannelRecipient _                      {:user_id          (mt/user->id :rasta)
                                                                            :pulse_channel_id dash-sub-chan-id}]
          (notification.tu/with-card-notification [alert {:notification {:creator_id user-id}
                                                          :handlers    [{:channel_type :channel/email
                                                                         :recipients [{:type :notification-recipient/user
                                                                                       :user_id user-id}]}]}]
            (letfn [(describe-objects []
                      {:num-subscriptions                (+ (t2/count :model/PulseChannelRecipient :user_id user-id)
                                                            (t2/count :model/NotificationRecipient :user_id user-id))
                       :alert-archived?                  (t2/select-one-fn (comp not :active) :model/Notification :id (:id alert))
                       :dashboard-subscription-archived? (t2/select-one-fn :archived :model/Pulse :id dash-sub-id)})
                    (api-delete-subscriptions! [request-user-name-or-id expected-status-code]
                      (mt/user-http-request request-user-name-or-id
                                            :delete expected-status-code
                                            (format "ee/audit-app/user/%d/subscriptions" user-id)))]
              (testing "Sanity check: User should have 2 subscriptions (1 Alert, 1 DashboardSubscription)"
                (is (= {:num-subscriptions                2
                        :alert-archived?                  false
                        :dashboard-subscription-archived? false}
                       (describe-objects))))
              (case run-type
                :non-admin
                (testing "Non-admin"
                  (testing "should not be allowed to delete all subscriptions for another User"
                    (is (= "You don't have permissions to do that."
                           (api-delete-subscriptions! :rasta 403)))
                    (is (= {:num-subscriptions                2
                            :alert-archived?                  false
                            :dashboard-subscription-archived? false}
                           (describe-objects))))
                  (testing "should be allowed to delete all subscriptions for themselves."
                    (is (nil? (api-delete-subscriptions! user-id 204)))
                    (testing (str "\nAlert should get archived because this User was the last subscriber."
                                  "\nDashboardSubscription should get archived because this User created it.")
                      (is (= {:num-subscriptions                0
                              :alert-archived?                  true
                              :dashboard-subscription-archived? true}
                             (describe-objects))))))

                :admin
                (testing "Admin should be allowed to delete all subscriptions for another User"
                  (is (nil? (api-delete-subscriptions! :crowberto 204)))
                  (testing "\nAlert and DashboardSubscription should have gotten archived as well"
                    (is (= {:num-subscriptions                0
                            :alert-archived?                  true
                            :dashboard-subscription-archived? true}
                           (describe-objects)))))))))))))

(deftest delete-subscriptions-dashboard-notifications-test
  (testing "DELETE /api/ee/audit-app/user/:id/subscriptions on dashboard notifications (GDGT-3651)"
    (mt/with-premium-features #{:audit-app}
      (mt/with-temp [:model/User {user-id :id} {}]
        (notification.tu/with-dashboard-notification
          [created {:notification {:creator_id user-id}
                    :handlers     [{:channel_type :channel/email
                                    :recipients   [{:type :notification-recipient/user :user_id user-id}]}]}]
          (notification.tu/with-dashboard-notification
            [subscribed {:notification {:creator_id (mt/user->id :crowberto)}
                         :handlers     [{:channel_type :channel/email
                                         :recipients   [{:type :notification-recipient/user :user_id user-id}
                                                        {:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}]
            (letfn [(active? [notification]
                      (t2/select-one-fn :active :model/Notification :id (:id notification)))
                    (recipient-count []
                      (t2/count :model/NotificationRecipient :user_id user-id))]
              (testing "Sanity check: both notifications are active and the User is a recipient of both"
                (is (true? (active? created)))
                (is (true? (active? subscribed)))
                (is (= 2 (recipient-count))))
              (is (nil? (mt/user-http-request :crowberto :delete 204
                                              (format "ee/audit-app/user/%d/subscriptions" user-id))))
              (testing "the User's recipient rows are gone"
                (is (= 0 (recipient-count))))
              (testing "the notification the User created is deactivated"
                (is (false? (active? created))))
              (testing "the notification the User only received stays active, with its other recipient"
                (is (true? (active? subscribed)))
                (is (= #{(mt/user->id :rasta)}
                       (t2/select-fn-set :user_id :model/NotificationRecipient
                                         :type :notification-recipient/user
                                         :notification_handler_id [:in (t2/select-pks-vec :model/NotificationHandler
                                                                                          :notification_id (:id subscribed))])))))))))))

(deftest get-audit-info-test
  (testing "GET /api/ee/audit-app/user/audit-info"
    (mt/with-premium-features #{:audit-app}
      (ee-perms-test/install-audit-db-if-needed!)
      (testing "None of the ids show up when perms aren't given"
        (perms/revoke-collection-permissions! (perms-group/all-users) (audit/default-custom-reports-collection))
        (perms/revoke-collection-permissions! (perms-group/all-users) (audit/default-audit-collection))
        (is (= #{}
               (->>
                (mt/user-http-request :rasta :get 200 "/ee/audit-app/user/audit-info")
                keys
                (into #{})))))
      (testing "Custom reports collection shows up when perms are given"
        (perms/grant-collection-read-permissions! (perms-group/all-users) (audit/default-custom-reports-collection))
        (is (= #{:custom_reports}
               (->>
                (mt/user-http-request :rasta :get 200 "/ee/audit-app/user/audit-info")
                keys
                (into #{})))))
      (testing "Everything shows up when all perms are given"
        (perms/grant-collection-read-permissions! (perms-group/all-users) (audit/default-audit-collection))
        (is (= #{:question_overview :dashboard_overview :custom_reports}
               (->>
                (mt/user-http-request :rasta :get 200 "/ee/audit-app/user/audit-info")
                keys
                (into #{}))))))))
