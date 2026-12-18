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
        (mt/with-temp [:model/User {user-id :id} {}]
          (notification.tu/with-card-notification [alert {:notification {:creator_id user-id}
                                                          :handlers    [{:channel_type :channel/email
                                                                         :recipients [{:type :notification-recipient/user
                                                                                       :user_id user-id}]}]}]
            ;; DashboardSubscription, created by this User; multiple recipients
            (notification.tu/with-dashboard-notification
              [dash-sub {:notification {:creator_id user-id}
                         :handlers     [{:channel_type :channel/email
                                         :recipients   [{:type :notification-recipient/user :user_id user-id}
                                                        {:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}]
              ;; DashboardSubscription created by someone else; this User is only a recipient
              (notification.tu/with-dashboard-notification
                [received-sub {:notification {:creator_id (mt/user->id :crowberto)}
                               :handlers     [{:channel_type :channel/email
                                               :recipients   [{:type :notification-recipient/user :user_id user-id}
                                                              {:type :notification-recipient/user :user_id (mt/user->id :rasta)}]}]}]
                (letfn [(archived? [notification]
                          (t2/select-one-fn (comp not :active) :model/Notification :id (:id notification)))
                        (describe-objects []
                          {:num-subscriptions                         (t2/count :model/NotificationRecipient :user_id user-id)
                           :alert-archived?                           (archived? alert)
                           :dashboard-subscription-archived?          (archived? dash-sub)
                           :received-dashboard-subscription-archived? (archived? received-sub)})
                        (api-delete-subscriptions! [request-user-name-or-id expected-status-code]
                          (mt/user-http-request request-user-name-or-id
                                                :delete expected-status-code
                                                (format "ee/audit-app/user/%d/subscriptions" user-id)))]
                  (testing "Sanity check: User should have 3 subscriptions (1 Alert, 2 DashboardSubscriptions)"
                    (is (= {:num-subscriptions                         3
                            :alert-archived?                           false
                            :dashboard-subscription-archived?          false
                            :received-dashboard-subscription-archived? false}
                           (describe-objects))))
                  (case run-type
                    :non-admin
                    (testing "Non-admin"
                      (testing "should not be allowed to delete all subscriptions for another User"
                        (is (= "You don't have permissions to do that."
                               (api-delete-subscriptions! :rasta 403)))
                        (is (= {:num-subscriptions                         3
                                :alert-archived?                           false
                                :dashboard-subscription-archived?          false
                                :received-dashboard-subscription-archived? false}
                               (describe-objects))))
                      (testing "should be allowed to delete all subscriptions for themselves."
                        (is (nil? (api-delete-subscriptions! user-id 204)))
                        (testing (str "\nAlert should get archived because this User created it."
                                      "\nDashboardSubscription should get archived because this User created it."
                                      "\nThe DashboardSubscription this User only received stays active.")
                          (is (= {:num-subscriptions                         0
                                  :alert-archived?                           true
                                  :dashboard-subscription-archived?          true
                                  :received-dashboard-subscription-archived? false}
                                 (describe-objects))))))

                    :admin
                    (testing "Admin should be allowed to delete all subscriptions for another User"
                      (is (nil? (api-delete-subscriptions! :crowberto 204)))
                      (testing "\nAlert and DashboardSubscription should have gotten archived as well"
                        (is (= {:num-subscriptions                         0
                                :alert-archived?                           true
                                :dashboard-subscription-archived?          true
                                :received-dashboard-subscription-archived? false}
                               (describe-objects)))))))))))))))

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
