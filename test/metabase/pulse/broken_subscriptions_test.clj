(ns metabase.pulse.broken-subscriptions-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.dashboard :as tools.dashboard]
   [metabase.pulse.broken-subscriptions :as pulse.broken-subscriptions]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(comment tools.dashboard/keep-me)

(deftest broken-subscription-data-logic-test
  (testing "Ensure underlying logic of fixing broken pulses works (#30100)"
    (let [{param-id :id :as param} {:name "Source"
                                    :slug "source"
                                    :id   "_SOURCE_PARAM_ID_"
                                    :type :string/=}]
      (mt/dataset test-data
        (mt/with-temp
          [:model/Card {card-id :id} {:name          "Native card"
                                      :database_id   (mt/id)
                                      :dataset_query {:database (mt/id)
                                                      :type     :query
                                                      :query    {:source-table (mt/id :people)}}
                                      :type          :model}
           :model/Dashboard {dash-id :id} {:name "My Awesome Dashboard"}
           :model/DashboardCard {dash-card-id :id} {:dashboard_id dash-id
                                                    :card_id      card-id}
           ;; Broken pulse
           :model/Pulse {bad-pulse-id :id
                         :as          bad-pulse} {:name         "Bad Pulse"
                                                  :dashboard_id dash-id
                                                  :creator_id   (mt/user->id :trashbird)
                                                  :parameters   [(assoc param :value ["Twitter", "Facebook"])]}
           :model/PulseCard _ {:pulse_id          bad-pulse-id
                               :card_id           card-id
                               :dashboard_card_id dash-card-id}
           :model/PulseChannel {pulse-channel-id :id} {:channel_type :email
                                                       :pulse_id     bad-pulse-id
                                                       :details      {:emails ["outside@example.com"]}
                                                       :enabled      true}
           :model/PulseChannelRecipient _ {:pulse_channel_id pulse-channel-id
                                           :user_id          (mt/user->id :rasta)}
           :model/PulseChannelRecipient _ {:pulse_channel_id pulse-channel-id
                                           :user_id          (mt/user->id :crowberto)}
           ;; Broken slack pulse
           :model/Pulse {bad-slack-pulse-id :id} {:name         "Bad Slack Pulse"
                                                  :dashboard_id dash-id
                                                  :creator_id   (mt/user->id :trashbird)
                                                  :parameters   [(assoc param :value ["LinkedIn"])]}
           :model/PulseCard _ {:pulse_id          bad-slack-pulse-id
                               :card_id           card-id
                               :dashboard_card_id dash-card-id}
           :model/PulseChannel _ {:channel_type :slack
                                  :pulse_id     bad-slack-pulse-id
                                  :details      {:channel "#my-channel"}
                                  :enabled      true}
           ;; Non broken pulse
           :model/Pulse {good-pulse-id :id} {:name         "Good Pulse"
                                             :dashboard_id dash-id
                                             :creator_id   (mt/user->id :trashbird)}
           :model/PulseCard _ {:pulse_id          good-pulse-id
                               :card_id           card-id
                               :dashboard_card_id dash-card-id}
           :model/PulseChannel {good-pulse-channel-id :id} {:channel_type :email
                                                            :pulse_id     good-pulse-id
                                                            :enabled      true}
           :model/PulseChannelRecipient _ {:pulse_channel_id good-pulse-channel-id
                                           :user_id          (mt/user->id :rasta)}
           :model/PulseChannelRecipient _ {:pulse_channel_id good-pulse-channel-id
                                           :user_id          (mt/user->id :crowberto)}]
          (testing "We can identify the broken parameter ids"
            (is (=? [{:archived     false
                      :name         "Bad Pulse"
                      :creator_id   (mt/user->id :trashbird)
                      :id           bad-pulse-id
                      :parameters
                      [{:name "Source" :slug "source" :id "_SOURCE_PARAM_ID_" :type :string/= :value ["Twitter" "Facebook"]}]
                      :dashboard_id dash-id}
                     {:archived     false
                      :name         "Bad Slack Pulse"
                      :creator_id   (mt/user->id :trashbird)
                      :id           bad-slack-pulse-id
                      :parameters   [{:name  "Source"
                                      :slug  "source"
                                      :id    "_SOURCE_PARAM_ID_"
                                      :type  :string/=
                                      :value ["LinkedIn"]}],
                      :dashboard_id dash-id}]
                    ;; `broken-pulses` doesn't order its results, so sort them for a stable comparison
                    (sort-by :id (#'pulse.broken-subscriptions/broken-pulses dash-id {param-id param})))))
          (testing "We can gather all needed data regarding broken params"
            (let [bad-pulses    (sort-by :pulse-id (#'pulse.broken-subscriptions/broken-subscription-data dash-id {param-id param}))
                  bad-pulse-ids (set (map :pulse-id bad-pulses))]
              (testing "We only detect the bad pulse and not the good one"
                (is (true? (contains? bad-pulse-ids bad-pulse-id)))
                (is (false? (contains? bad-pulse-ids good-pulse-id))))
              (is (=? [{:pulse-creator     {:email "trashbird@metabase.com"}
                        :dashboard-creator {:email "rasta@metabase.com"}
                        :pulse-id          bad-pulse-id
                        :pulse-name        "Bad Pulse"
                        :dashboard-id      dash-id
                        :bad-parameters    [{:name "Source" :value ["Twitter" "Facebook"]}]
                        :dashboard-name    "My Awesome Dashboard"
                        :destinations      [{:notification-type :email
                                             :subscriber-count  3}]}
                       {:pulse-creator     {:email "trashbird@metabase.com"}
                        :destinations      [{:notification-type :slack
                                             :recipient         "#my-channel"}]
                        :dashboard-creator {:email "rasta@metabase.com"}
                        :pulse-id          bad-slack-pulse-id
                        :pulse-name        "Bad Slack Pulse"
                        :dashboard-id      dash-id
                        :bad-parameters    [{:name  "Source"
                                             :slug  "source"
                                             :id    "_SOURCE_PARAM_ID_"
                                             :type  :string/=
                                             :value ["LinkedIn"]}]
                        :dashboard-name    "My Awesome Dashboard"}]
                      bad-pulses))))
          (testing "Pulse can be archived"
            (testing "Pulse starts as unarchived"
              (is (false? (:archived bad-pulse))))
            (testing "Pulse is now archived"
              (is (true? (:archived (models.pulse/archive-pulse! bad-pulse-id)))))))))))

(defn- removal-email-body
  "The body of the email \"Subscription to `dashboard-name` removed\" that reached `email`, or nil."
  [email dashboard-name]
  (some (fn [message]
          (when (= (format "Subscription to %s removed" dashboard-name) (:subject message))
            (get-in message [:body 0 :content])))
        (get @mt/inbox email)))

(deftest removal-email-gives-the-number-of-subscribers-test
  (testing "The email about a removed subscription gives the number of subscribers and names none of them"
    (let [param {:name "Source" :slug "source" :id "_SOURCE_PARAM_ID_" :type :string/=}]
      (doseq [[trigger remove-filter!]
              {"PUT /api/dashboard/:id"
               (fn [dash-id]
                 (mt/user-http-request :crowberto :put 200 (str "dashboard/" dash-id) {:parameters []}))

               "MCP dashboard_write update"
               (fn [dash-id]
                 (let [response (mt/with-current-user (mt/user->id :crowberto)
                                  (registry/call-tool v2.tu/all-scopes nil "dashboard_write"
                                                      {:method "update"
                                                       :id     dash-id
                                                       :ops    [{:op "remove_parameter" :parameter_id (:id param)}]}))]
                   (is (not (or (:error response) (get-in response [:result :isError]))))))}]
        (testing trigger
          (mt/with-temp [:model/Dashboard           {dash-id :id}    {:name       "Removal Dashboard"
                                                                      :creator_id (mt/user->id :crowberto)
                                                                      :parameters [param]}
                         :model/Pulse               {pulse-id :id}   {:name         "Removal Subscription"
                                                                      :dashboard_id dash-id
                                                                      :creator_id   (mt/user->id :rasta)
                                                                      :parameters   [(assoc param :value ["Twitter"])]}
                         :model/PulseChannel        {channel-id :id} {:channel_type :email
                                                                      :pulse_id     pulse-id
                                                                      :details      {:emails ["outside@example.com"]}
                                                                      :enabled      true}
                         :model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id (mt/user->id :rasta)}
                         :model/PulseChannelRecipient _ {:pulse_channel_id channel-id :user_id (mt/user->id :lucky)}]
            (mt/with-fake-inbox
              (remove-filter! dash-id)
              (testing "premise: the subscription is archived"
                (is (true? (t2/select-one-fn :archived :model/Pulse :id pulse-id))))
              (doseq [email ["rasta@metabase.com" "crowberto@metabase.com"]
                      :let  [body (str (removal-email-body email "Removal Dashboard"))]]
                (testing (str "the email to " email)
                  (testing "control: names the creators"
                    (is (str/includes? body "Rasta Toucan"))
                    (is (str/includes? body "Crowberto Corv")))
                  (testing "gives the number of subscribers: two users and one raw address"
                    (is (str/includes? body "3 subscribers")))
                  (testing "names no subscriber"
                    (is (not (str/includes? body "Lucky Pigeon")))
                    (is (not (str/includes? body "outside@example.com")))))))))))))
