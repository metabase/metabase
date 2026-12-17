(ns metabase-enterprise.sandbox.pulse-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase-enterprise.sandbox.pulse-test]}}}}}}
  (:require
   [clojure.data.csv :as csv]
   [clojure.java.io :as io]
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.send :as notification.send]
   [metabase.notification.task.send :as notification.task.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(use-fixtures :each (fn [thunk]
                      (notification.tu/with-send-notification-sync
                        (thunk))))

(set! *warn-on-reflection* true)

(defn- latest-run-id
  [dashboard-id]
  (or (t2/select-one-pk :model/TaskRun :entity_type "dashboard" :entity_id dashboard-id {:order-by [[:id :desc]]})
      (throw (ex-info "No task run found" {:dashboard-id dashboard-id}))))

(defn- send-as-job!
  "Send the stored dashboard `notification` as the SendNotification job does for its first subscription."
  [notification]
  (#'notification.task.send/send-notification* (-> notification :subscriptions first :id)))

(defn- subscription-send-rows
  "The details of the subscription-send audit events of the stored `notification`, oldest first."
  [notification]
  (t2/select-fn-vec :details :model/AuditLog
                    :topic "subscription-send" :model "Notification" :model_id (:id notification)
                    {:order-by [[:id :asc]]}))

(defn- venues-limit-1-query []
  (let [mp (mt/metadata-provider)]
    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        (lib/limit 1))))

(deftest dashboard-subscription-send-event-test
  (testing "When we send a dashboard subscription, we also log the event:"
    (mt/with-premium-features #{:audit-app}
      (notification.tu/with-dashboard-notification
        [notification {:dashboard     {:name "Test Dashboard"}
                       :card          {:dataset_query (mt/mbql-query venues {:limit 1})}
                       :notification  {:creator_id (mt/user->id :crowberto)}
                       :subscriptions [notification.tu/default-cron-subscription]
                       :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
        (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
          (mt/with-fake-inbox
            (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying!  (fn [_ _ _ _] nil)]
              (mt/with-test-user :lucky
                (send-as-job! notification)))
            (is (= {:topic    :subscription-send
                    :user_id  (mt/user->id :crowberto)
                    :model    "Notification"
                    :model_id (:id notification)
                    :details  {:recipients [(select-keys (mt/fetch-user :rasta) [:id :email :first_name :last_name])]
                               :filters    []
                               :status     "delivered"
                               :run_id     (latest-run-id (-> notification :payload :dashboard_id))}}
                   (mt/latest-audit-log-entry :subscription-send (:id notification))))))))))

(deftest dashboard-subscription-send-event-failed-test
  (testing "When no message of a dashboard subscription went out, the subscription-send event has status failed"
    (mt/with-premium-features #{:audit-app}
      (notification.tu/with-dashboard-notification
        [notification {:dashboard     {:name "Egret Dashboard"}
                       :card          {:dataset_query (venues-limit-1-query)}
                       :notification  {:creator_id (mt/user->id :crowberto)}
                       :subscriptions [notification.tu/default-cron-subscription]
                       :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
        (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
          (mt/with-fake-inbox
            (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! (fn [_ _ _ _]
                                                                                   {:message "SMTP is down"})]
              (mt/with-test-user :lucky
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                      (send-as-job! notification)))))
            (let [entry (mt/latest-audit-log-entry :subscription-send (:id notification))]
              (is (=? {:topic   :subscription-send
                       :model   "Notification"
                       :details {:status "failed"
                                 :run_id (latest-run-id (-> notification :payload :dashboard_id))}}
                      entry))
              (testing "the delivery errors stay out of the event"
                (is (= #{:recipients :filters :status :run_id}
                       (set (keys (:details entry)))))))))))))

(deftest dashboard-subscription-send-event-across-handlers-test
  (testing "When one handler of a dashboard subscription fails and another delivers, the send logs one event, status partial, with the recipients of both"
    (mt/with-premium-features #{:audit-app}
      (notification.tu/with-dashboard-notification
        [notification {:dashboard     {:name "Heron Dashboard"}
                       :card          {:dataset_query (venues-limit-1-query)}
                       :notification  {:creator_id (mt/user->id :crowberto)}
                       :subscriptions [notification.tu/default-cron-subscription]
                       :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])
                                       (notification.tu/email-handler [(mt/user->id :lucky)])]}]
        (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
          (let [rasta?   (fn [handler]
                           (some #(= (mt/user->id :rasta) (get-in % [:user :id] (:user_id %))) (:recipients handler)))
                refusal  (fn [_ _ handler _] (when (rasta? handler) {:message "SMTP is down"}))]
            (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! refusal]
              (mt/with-test-user :lucky
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                      (send-as-job! notification))))))
          (let [rows (subscription-send-rows notification)]
            (testing "premise: the send logged one event"
              (is (= 1 (count rows))))
            (is (=? {:status "partial"
                     :run_id (latest-run-id (-> notification :payload :dashboard_id))}
                    (first rows)))
            (testing "the event lists the recipients of both handlers"
              (is (= #{(mt/user->id :rasta) (mt/user->id :lucky)}
                     (set (map :id (:recipients (first rows)))))))))))))

(deftest dashboard-subscription-send-event-partial-test
  (testing "A subscription channel with one failed and one delivered message logs status partial"
    (mt/with-premium-features #{:audit-app}
      (notification.tu/with-dashboard-notification
        [notification {:dashboard     {:name "Ibis Dashboard"}
                       :card          {:dataset_query (venues-limit-1-query)}
                       :notification  {:creator_id (mt/user->id :crowberto)}
                       :subscriptions [notification.tu/default-cron-subscription]
                       :handlers      [(notification.tu/email-handler [(mt/user->id :rasta) "outsider@metabase.com"])]}]
        (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
          ;; the email channel builds one message for the users and one for each raw address
          (let [messages (atom [])
                refusal  (fn [_ _ _ message]
                           (swap! messages conj (:recipients message))
                           (when (some #{"outsider@metabase.com"} (:recipients message))
                             {:message "SMTP is down"}))]
            (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! refusal]
              (mt/with-test-user :lucky
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Failed to deliver"
                                      (send-as-job! notification)))))
            (testing "premise: the channel built two messages"
              (is (= #{["rasta@metabase.com"] ["outsider@metabase.com"]}
                     (set @messages))))))
        (let [rows (subscription-send-rows notification)]
          (testing "premise: the channel logged one event"
            (is (= 1 (count rows))))
          (is (=? {:status "partial"
                   :run_id (latest-run-id (-> notification :payload :dashboard_id))}
                  (first rows)))
          (testing "the event lists the recipients of both messages"
            (is (= #{"outsider@metabase.com" (mt/user->id :rasta)}
                   (set (map #(if (map? %) (:id %) %) (:recipients (first rows))))))))))))

(deftest dashboard-subscription-send-event-no-recipients-test
  (testing "A subscription channel with no recipients logs no event, and a channel that delivers logs one"
    (mt/with-premium-features #{:audit-app}
      (notification.tu/with-dashboard-notification
        [notification {:dashboard     {:name "Kite Dashboard"}
                       :card          {:dataset_query (venues-limit-1-query)}
                       :notification  {:creator_id (mt/user->id :crowberto)}
                       :subscriptions [notification.tu/default-cron-subscription]
                       :handlers      [(notification.tu/email-handler [])
                                       (notification.tu/email-handler [(mt/user->id :lucky)])]}]
        (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"]
          (let [sent (atom 0)]
            (mt/with-dynamic-fn-redefs [notification.send/channel-send-retrying! (fn [& _] (swap! sent inc) nil)]
              (mt/with-test-user :lucky
                (send-as-job! notification)))
            (testing "premise: only the channel with a recipient sent a message"
              (is (= 1 @sent)))))
        (let [rows (subscription-send-rows notification)]
          (testing "premise: one event for two channels"
            (is (= 1 (count rows))))
          (is (=? {:recipients [{:id (mt/user->id :lucky)}]
                   :status     "delivered"
                   :run_id     (latest-run-id (-> notification :payload :dashboard_id))}
                  (first rows))))))))

(defn- html->row-count [html]
  (or (some->> html (re-find #"of <strong.+>(\d+)</strong> rows") second Integer/parseUnsignedInt)
      html))

(defn- csv->row-count [attachment-url]
  (when attachment-url
    (with-open [reader (io/reader attachment-url)]
      (count (csv/read-csv reader)))))

(deftest notification-send-endpoint-sandboxed-test
  (testing "POST /api/notification/send of a dashboard subscription should be sandboxed"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:price [:dimension [:field (mt/id :venues :price) nil]]}}}
                      :attributes {"price" "1"}}
      (let [query (mt/mbql-query venues)]
        (mt/with-test-user :rasta
          (mt/with-temp [:model/Card card {:dataset_query query}
                         :model/Dashboard {dashboard-id :id} {}
                         :model/DashboardCard {dashcard-id :id} {:dashboard_id dashboard-id
                                                                 :card_id      (u/the-id card)}]
            (mt/with-fake-inbox
              (mt/user-http-request :rasta :post 200 "notification/send"
                                    {:payload_type  :notification/dashboard
                                     :payload       {:dashboard_id dashboard-id
                                                     :dashboard_subscription_dashcards
                                                     [{:card_id           (u/the-id card)
                                                       :dashboard_card_id dashcard-id
                                                       :include_csv       true
                                                       :include_xls       false}]}
                                     :handlers      [(notification.tu/email-handler [(mt/user->id :rasta)])]
                                     :subscriptions [{:type          :notification-subscription/cron
                                                      :cron_schedule "0 0 8 * * ? *"}]})
              (let [[{html :content} {_icon :content} {attachment :content}] (get-in @mt/inbox ["rasta@metabase.com" 0 :body])]
                (testing "email"
                  (is (= 22
                         (html->row-count html))))
                (testing "CSV attachment"
                  ;; one extra row because first row is column names
                  (is (= 23
                         (csv->row-count attachment))))))))))))

(deftest csv-downloads-test
  (testing "CSV/XLSX downloads attached to an email should be sandboxed"
    (met/with-gtaps! {:gtaps      {:venues {:remappings {:price [:dimension [:field (mt/id :venues :price) nil]]}}}
                      :attributes {"price" "1"}}
      (let [query (mt/mbql-query venues)]
        (mt/with-test-user :rasta
          (notification.tu/with-dashboard-notification
            [notification {:dashcards              [{:card        {:dataset_query query}
                                                     :include_csv true}]
                           :notification-dashboard {:skip_if_empty false}
                           :notification           {:creator_id (mt/user->id :rasta)}
                           :subscriptions          [notification.tu/default-cron-subscription]
                           :handlers               [(notification.tu/email-handler [(mt/user->id :rasta)])]}]
            (mt/with-fake-inbox
              (mt/with-test-user nil
                (send-as-job! notification))
              (let [email-results                           @mt/inbox
                    [{html :content} {_icon :attachment} {attachment :content}] (get-in email-results ["rasta@metabase.com" 0 :body])]
                (testing "email"
                  (is (= 22
                         (html->row-count html))))
                (testing "CSV attachment"
                  (is (= 23
                         (csv->row-count attachment))))))))))))
