(ns metabase-enterprise.advanced-permissions.api.subscription-test
  "Permissions tests for API that needs to be enforced by Application Permissions to create and edit alerts/subscriptions."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.advanced-permissions.api.subscription-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.core :as notification]
   [metabase.notification.test-util :as notification.tu]
   [metabase.permissions.core :as perms]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.pulse.send :as pulse.send]
   [metabase.test :as mt]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [toucan2.core :as t2]))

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
                test-pulse   (fn [status]
                               (testing "test send pulse"
                                 (mt/user-http-request user :post status "pulse/test"
                                                       pulse-default)))]
            (testing "user's group has no subscription permissions"
              (perms/revoke-application-permissions! group :subscription)
              (testing "should succeed if `advanced-permissions` is disabled"
                (mt/with-premium-features #{}
                  (create-pulse 200)
                  (update-pulse 200)
                  (get-form 200)
                  (test-pulse 200)))
              (testing "should fail if `advanced-permissions` is enabled"
                (mt/with-premium-features #{:advanced-permissions}
                  (create-pulse 403)
                  (update-pulse 403)
                  (get-form 403)
                  (test-pulse 403))))
            (testing "User's group with subscription permission"
              (perms/grant-application-permissions! group :subscription)
              (mt/with-premium-features #{:advanced-permissions}
                (testing "should succeed if `advanced-permissions` is enabled"
                  (create-pulse 200)
                  (update-pulse 200)
                  (get-form 200)
                  (test-pulse 200))))))))))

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
                  (mt/with-temp [:model/Dashboard    {dash-id :id}              {:name "drift-test-dashboard"}
                                 :model/Card         {card-id :id}              {:creator_id    (mt/user->id :crowberto)
                                                                                 :dataset_query (mt/mbql-query products {:limit 5})}
                                 :model/DashboardCard {dashcard-id :id}         {:dashboard_id dash-id
                                                                                 :card_id      card-id
                                                                                 :row          0
                                                                                 :col          0}
                                 :model/Pulse        {pulse-id :id, :as pulse}  {:creator_id   sub-creator-id
                                                                                 :name         "drift-test-pulse"
                                                                                 :dashboard_id dash-id}
                                 :model/PulseCard    _                          {:pulse_id          pulse-id
                                                                                 :card_id           card-id
                                                                                 :dashboard_card_id dashcard-id
                                                                                 :position          0
                                                                                 :include_csv       true}
                                 :model/PulseChannel {pc-id :id}                {:pulse_id     pulse-id
                                                                                 :channel_type "email"
                                                                                 :details      {}}
                                 :model/PulseChannelRecipient _                 {:user_id          sub-creator-id
                                                                                 :pulse_channel_id pc-id}]
                    (letfn [(csv-attachments-of [captured]
                              (->> (get captured :channel/email)
                                   (mapcat :message)
                                   (filter #(= "text/csv" (:content-type %)))))]
                      (testing "subscription creator with full download perms → CSV attachment included"
                        (let [captured (notification.tu/with-captured-channel-send!
                                         (pulse.send/send-pulse! pulse))]
                          (is (seq (csv-attachments-of captured))
                              "expected at least one CSV attachment when subscription creator has full perms")))
                      (testing "after subscription creator's perms drift to :no → CSV attachment is dropped"
                        ;; Must revoke from BOTH the user's group AND the All Users group, since the user
                        ;; is implicitly in All Users and download-perms-level takes the max across groups.
                        (perms/set-table-permission! group-id (mt/id :products) :perms/download-results :no)
                        (perms/set-table-permission! (perms/all-users-group) (mt/id :products) :perms/download-results :no)
                        (let [captured (notification.tu/with-captured-channel-send!
                                         (pulse.send/send-pulse! pulse))]
                          (is (empty? (csv-attachments-of captured))
                              "expected CSV attachment to be dropped after subscription creator's perms drift to :no"))))))))))))))

(def ^:private attached-text "Results have been included as a file attachment")

(def ^:private withheld-text
  "Results were not attached because the sender does not have permission to download them.")

(defn- withheld-text-for [card-name]
  (format "Results of %s were not attached because the sender does not have permission to download them." card-name))

(defn- email-summary
  "The HTML body of the one email in `captured` and the card names of its CSV attachments."
  [captured]
  (let [[{:keys [message]} :as emails] (:channel/email captured)]
    (assert (= 1 (count emails)))
    {:html (:content (first message))
     :csvs (sort (keep #(when (= "text/csv" (:content-type %))
                          (first (str/split (:file-name %) #"_")))
                       message))}))

(defn- occurrences [html text]
  (count (re-seq (re-pattern (str "\\Q" text "\\E")) html)))

(deftest subscription-email-explains-withheld-attachment-test
  (mt/with-premium-features #{:advanced-permissions}
    (perms.test-util/with-restored-data-perms!
      (notification.tu/with-notification-testing-setup!
        (notification.tu/with-channel-fixtures [:channel/email]
          (let [mp (mt/metadata-provider)]
            (mt/with-temp [:model/Card          {products-id :id}  {:name          "Products card"
                                                                    :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                                                                       (lib/limit 2))}
                           :model/Card          {venues-id :id}    {:name          "Venues card"
                                                                    :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                                                                       (lib/limit 2))}
                           :model/Dashboard     {dashboard-id :id} {:name "Attachment dashboard"}
                           :model/DashboardCard {products-dc :id}  {:dashboard_id dashboard-id :card_id products-id :row 0 :col 0}
                           :model/DashboardCard {venues-dc :id}    {:dashboard_id dashboard-id :card_id venues-id :row 1 :col 0}
                           :model/Pulse         {pulse-id :id}     {:creator_id   (mt/user->id :rasta)
                                                                    :name         "Attachment subscription"
                                                                    :dashboard_id dashboard-id}
                           :model/PulseCard     _                  {:pulse_id          pulse-id
                                                                    :card_id           products-id
                                                                    :dashboard_card_id products-dc
                                                                    :position          0
                                                                    :include_csv       true}
                           :model/PulseCard     _                  {:pulse_id          pulse-id
                                                                    :card_id           venues-id
                                                                    :dashboard_card_id venues-dc
                                                                    :position          1
                                                                    :include_csv       true}]
              (let [send!     (fn [products-level venues-level details]
                                (perms/set-table-permission! (perms/all-users-group) (mt/id :products) :perms/download-results products-level)
                                (perms/set-table-permission! (perms/all-users-group) (mt/id :venues) :perms/download-results venues-level)
                                (mt/with-temp [:model/PulseChannel          {pc-id :id} {:pulse_id     pulse-id
                                                                                         :channel_type "email"
                                                                                         :details      details}
                                               :model/PulseChannelRecipient _           {:user_id          (mt/user->id :rasta)
                                                                                         :pulse_channel_id pc-id}]
                                  (email-summary (notification.tu/with-captured-channel-send!
                                                   (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))))))
                    available "Dashboard content available in attached files"]
                (testing "a creator who may download every result gets every attachment and no note"
                  (let [{:keys [html csvs]} (send! :one-million-rows :one-million-rows {})]
                    (is (= ["Products card" "Venues card"] csvs))
                    (is (= 2 (occurrences html attached-text)))
                    (is (zero? (occurrences html withheld-text))))
                  (let [{:keys [html csvs]} (send! :one-million-rows :one-million-rows {:attachment_only true})]
                    (is (= ["Products card" "Venues card"] csvs))
                    (is (= 1 (occurrences html available)))
                    (is (zero? (occurrences html (withheld-text-for "Products card"))))))
                (testing "a creator limited to 10,000 rows still gets the attachment"
                  (let [{:keys [html csvs]} (send! :ten-thousand-rows :one-million-rows {})]
                    (is (= ["Products card" "Venues card"] csvs))
                    (is (zero? (occurrences html withheld-text)))))
                (testing "a creator who may not download one result gets a note in place of that attachment"
                  (let [{:keys [html csvs]} (send! :no :one-million-rows {})]
                    (is (= ["Venues card"] csvs))
                    (is (= 1 (occurrences html attached-text)))
                    (is (= 1 (occurrences html withheld-text))))
                  (let [{:keys [html csvs]} (send! :no :one-million-rows {:attachment_only true})]
                    (is (= ["Venues card"] csvs))
                    (is (= 1 (occurrences html available)))
                    (is (= 1 (occurrences html (withheld-text-for "Products card"))))
                    (is (zero? (occurrences html (withheld-text-for "Venues card"))))))
                (testing "an attachment-only email with every attachment withheld does not say that files are attached"
                  (let [{:keys [html csvs]} (send! :no :no {:attachment_only true})]
                    (is (= [] csvs))
                    (is (zero? (occurrences html available)))
                    (is (= 1 (occurrences html (withheld-text-for "Products card"))))
                    (is (= 1 (occurrences html (withheld-text-for "Venues card"))))))))))))))

(deftest alert-email-explains-withheld-attachment-test
  (mt/with-premium-features #{:advanced-permissions}
    (perms.test-util/with-restored-data-perms!
      (notification.tu/with-notification-testing-setup!
        (notification.tu/with-channel-fixtures [:channel/email]
          (let [mp (mt/metadata-provider)]
            (notification.tu/with-card-notification
              [notification {:card              {:name          "Products card"
                                                 :dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :products)))
                                                                    (lib/limit 2))}
                             :notification      {:creator_id (mt/user->id :rasta)}
                             :notification-card {:send_condition :has_result}
                             :handlers          [@notification.tu/default-email-handler]}]
              (let [send! (fn [level]
                            (perms/set-table-permission! (perms/all-users-group) (mt/id :products) :perms/download-results level)
                            (email-summary (notification.tu/with-captured-channel-send!
                                             (notification/send-notification! notification))))]
                (testing "a creator who may download the result gets the attachment and no note"
                  (let [{:keys [html csvs]} (send! :one-million-rows)]
                    (is (= ["Products card"] csvs))
                    (is (zero? (occurrences html withheld-text)))))
                (testing "a creator who may not download the result gets a note in place of the attachment"
                  (let [{:keys [html csvs]} (send! :no)]
                    (is (= [] csvs))
                    (is (= 1 (occurrences html withheld-text)))))))))))))
