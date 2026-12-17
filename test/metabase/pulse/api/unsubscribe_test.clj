(ns metabase.pulse.api.unsubscribe-test
  (:require
   [clojure.test :refer :all]
   [metabase.channel.email.messages :as messages]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest unsubscribe-test
  (testing "POST /api/pulse/unsubscribe"
    (let [email "test@metabase.com"]
      (testing "Invalid hash"
        (is (= "Invalid hash."
               (mt/client :post 400 "pulse/unsubscribe" {:pulse-id 1
                                                         :email    email
                                                         :hash     "fake-hash"}))))
      (testing "Valid hash but not email"
        (mt/with-temp [:model/Pulse        {pulse-id :id} {}
                       :model/PulseChannel _              {:pulse_id pulse-id}]
          (is (= "Email for pulse-id doesn't exist."
                 (mt/client :post 400 "pulse/unsubscribe" {:pulse-id pulse-id
                                                           :email    email
                                                           :hash     (messages/generate-pulse-unsubscribe-hash pulse-id email)})))))
      (testing "Valid hash and email"
        (mt/with-temp [:model/Pulse        {pulse-id :id} {:name "title"}
                       :model/PulseChannel _              {:pulse_id     pulse-id
                                                           :channel_type "email"
                                                           :details      {:emails [email]}}]
          (is (=? {:status "success" :title "title" :undo_token (mt/malli=? string?)}
                  (mt/client :post 200 "pulse/unsubscribe" {:pulse-id pulse-id
                                                            :email    email
                                                            :hash     (messages/generate-pulse-unsubscribe-hash pulse-id email)}))))))))

(deftest unsubscribe-event-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-model-cleanup [:model/User]
      (testing "Valid hash and email returns event."
        (mt/with-temp [:model/Pulse        {pulse-id :id} {}
                       :model/PulseChannel _              {:pulse_id     pulse-id
                                                           :channel_type "email"
                                                           :details      {:emails ["test@metabase.com"]}}]
          (mt/client :post 200 "pulse/unsubscribe" {:pulse-id pulse-id
                                                    :email    "test@metabase.com"
                                                    :hash     (messages/generate-pulse-unsubscribe-hash pulse-id "test@metabase.com")})
          (is (= {:topic    :subscription-unsubscribe
                  :user_id  nil
                  :model    "Pulse"
                  :model_id nil
                  :details  {:email "test@metabase.com"}}
                 (mt/latest-audit-log-entry :subscription-unsubscribe))))))))

(deftest unsubscribe-undo-rejects-email-hash-test
  (let [email "test@metabase.com"]
    (mt/with-temp [:model/Pulse        {pulse-id :id} {}
                   :model/PulseChannel {channel-id :id} {:pulse_id pulse-id}]
      (let [hash (messages/generate-pulse-unsubscribe-hash pulse-id email)]
        (mt/client :post 400 "pulse/unsubscribe/undo" {:pulse-id pulse-id :email email :hash hash})
        (is (= "Invalid undo token."
               (mt/client :post 400 "pulse/unsubscribe/undo" {:undo_token hash})))
        (is (empty? (:emails (t2/select-one-fn :details :model/PulseChannel :id channel-id))))))))

(deftest unsubscribe-undo-test
  (mt/with-premium-features #{:audit-app}
    (mt/with-model-cleanup [:model/User]
      (let [email "test@metabase.com"]
        (mt/with-temp [:model/Pulse        {pulse-id :id} {:name "title"}
                       :model/PulseChannel {channel-id :id} {:pulse_id     pulse-id
                                                             :channel_type "email"
                                                             :details      {:emails [email]}}]
          (let [token  (:undo_token (mt/client :post 200 "pulse/unsubscribe"
                                               {:pulse-id pulse-id
                                                :email    email
                                                :hash     (messages/generate-pulse-unsubscribe-hash pulse-id email)}))
                undo   (fn [status] (mt/client :post status "pulse/unsubscribe/undo" {:undo_token token}))
                emails (fn [] (:emails (t2/select-one-fn :details :model/PulseChannel :id channel-id)))]
            (is (empty? (emails)))
            (is (= {:status "success" :title "title"} (undo 200)))
            (is (= [email] (emails)))
            (is (= {:topic    :subscription-unsubscribe-undo
                    :user_id  nil
                    :model    "Pulse"
                    :model_id nil
                    :details  {:email email}}
                   (mt/latest-audit-log-entry :subscription-unsubscribe-undo)))
            (is (= "Email for pulse-id already exists." (undo 400)))
            (is (= [email] (emails)))))))))
