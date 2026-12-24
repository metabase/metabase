(ns metabase.notification.proof-revoked-creator-send-test
  "The scheduled send of a dashboard subscription emails nothing of the dashboard that its creator can no longer read."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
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

(def ^:private words
  "A word of the dashboard's that only its email would carry, for each part of the dashboard."
  {:name        "Quokkadashname"
   :description "Quokkadashdescription"
   :heading     "Quokkaheading"
   :text        "Quokkatextcard"
   :card        "Quokkareadablecard"
   :hidden-card "Quokkahiddencard"})

(defn- scheduled-send!
  "Run the job's send of `subscription`, and return the text of each email sent."
  [subscription]
  (mapv pr-str (:channel/email (notification.tu/with-channel-fixtures [:channel/email]
                                 (notification.tu/send-dashboard-notification! subscription)))))

(defn- words-in
  "The keys of [[words]] whose word one of `emails` holds."
  [emails]
  (into #{} (keep (fn [[k word]] (when (some #(str/includes? % word) emails) k))) words))

(deftest scheduled-send-emails-nothing-of-a-dashboard-the-creator-cannot-read-test
  (testing "The scheduled send of a subscription whose creator lost read access to the dashboard's collection holds
            none of the dashboard's name, description, headings, text and cards"
    (mt/with-non-admin-groups-no-root-collection-perms
      (notification.tu/with-notification-testing-setup!
        (mt/with-temp [:model/Collection    coll          {}
                       :model/Collection    hidden-coll   {}
                       :model/Dashboard     {dash :id}    {:collection_id (:id coll)
                                                           :name          (:name words)
                                                           :description   (:description words)}
                       :model/Card          {card :id}    {:collection_id (:id coll)
                                                           :name          (:card words)
                                                           :dataset_query (venues-count-query)}
                       :model/Card          {hidden :id}  {:collection_id (:id hidden-coll)
                                                           :name          (:hidden-card words)
                                                           :dataset_query (venues-count-query)}
                       :model/DashboardCard {card-dc :id} {:dashboard_id dash :card_id card :row 1 :col 0}
                       :model/DashboardCard _             {:dashboard_id dash :card_id hidden :row 2 :col 0}
                       :model/DashboardCard _             {:dashboard_id dash :row 0 :col 0
                                                           :visualization_settings {:virtual_card {:display "heading"}
                                                                                    :text         (:heading words)}}
                       :model/DashboardCard _             {:dashboard_id dash :row 3 :col 0
                                                           :visualization_settings {:virtual_card {:display "text"}
                                                                                    :text         (:text words)}}]
          (perms/grant-collection-read-permissions! (perms/all-users-group) coll)
          (let [subscription (mt/user-http-request
                              :rasta :post 200 "notification"
                              {:payload_type  "notification/dashboard"
                               :active        true
                               :payload       {:dashboard_id                     dash
                                               :parameters                       []
                                               :skip_if_empty                    false
                                               :dashboard_subscription_dashcards [{:card_id card :dashboard_card_id card-dc}]}
                               :subscriptions [{:type "notification-subscription/cron" :cron_schedule "0 0 9 * * ? *"}]
                               :handlers      [{:channel_type "channel/email"
                                                :recipients   [{:type    "notification-recipient/user"
                                                                :user_id (mt/user->id :rasta)}]}]})]
            (testing "premise: Rasta created the subscription and cannot read the hidden card"
              (is (= (mt/user->id :rasta) (t2/select-one-fn :creator_id :model/Notification :id (:id subscription))))
              (mt/user-http-request :rasta :get 403 (str "card/" hidden)))
            (testing "control: while Rasta can read the dashboard, its email holds every part but the hidden card"
              (let [emails (scheduled-send! subscription)]
                (is (= 1 (count emails)))
                (is (= #{:name :description :heading :text :card} (words-in emails)))))
            (perms/revoke-collection-permissions! (perms/all-users-group) coll)
            (testing "premise: Rasta can no longer read the dashboard"
              (mt/user-http-request :rasta :get 403 (str "dashboard/" dash)))
            (testing "the email holds no part of the dashboard"
              (is (= #{} (words-in (scheduled-send! subscription)))))))))))
