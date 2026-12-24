(ns metabase.mcp.v2.tools.proof-alert-update-test
  "The creator of an alert who is not an admin can update it through MCP `alert_write`."
  (:require
   [clojure.test :refer :all]
   [metabase.mcp.v2.registry :as registry]
   [metabase.mcp.v2.test-util :as v2.tu]
   [metabase.mcp.v2.tools.alert :as tools.alert]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [toucan2.core :as t2]))

(comment tools.alert/keep-me)

(use-fixtures :once (fixtures/initialize :test-users-personal-collections :notifications))

(defn- alert-write!
  "Call MCP `alert_write` as `user` with `args` sent through JSON. Returns `{:error? .. :text ..}`."
  [user args]
  (let [{:keys [result error]} (mt/with-current-user (mt/user->id user)
                                 (registry/call-tool v2.tu/all-scopes nil "alert_write"
                                                     (-> args json/encode json/decode+kw)))]
    {:error? (boolean (or error (:isError result)))
     :text   (or (some-> error :message str) (-> result :content first :text))}))

(defn- send-once
  [notification-id]
  (t2/select-one-fn :send_once :model/NotificationCard
                    :id (t2/select-one-fn :payload_id :model/Notification :id notification-id)))

(deftest non-admin-creator-updates-test
  (testing "the creator of an alert who is not an admin can update it through MCP"
    (mt/with-model-cleanup [:model/Notification]
      (mt/with-temp [:model/Card {card-id :id} {:collection_id (t2/select-one-pk :model/Collection
                                                                                 :personal_owner_id (mt/user->id :rasta))}]
        (let [created (alert-write! :rasta {:method   "create"
                                            :card_id  card-id
                                            :schedule {:schedule_type "daily" :schedule_hour 9}})
              id      (t2/select-one-fn :id :model/Notification
                                        :payload_id [:in (t2/select-pks-set :model/NotificationCard :card_id card-id)])]
          (testing "premise: the creator created the alert"
            (is (not (:error? created)) (:text created))
            (is (pos-int? id)))
          (testing "control: an admin's update is written"
            (let [result (alert-write! :crowberto {:method "update" :id id :condition {:send_once true}})]
              (is (not (:error? result)) (:text result))
              (is (true? (send-once id)))))
          (testing "an update by the creator is written"
            (let [result (alert-write! :rasta {:method "update" :id id :condition {:send_once false}})]
              (is (not (:error? result)) (:text result))
              (is (false? (send-once id))))))))))
