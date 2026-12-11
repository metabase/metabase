(ns metabase.pulse.send-test
  "Tests of [[pulse.send/send-pulse!]]; more dashboard subscription tests are in
  [[metabase.pulse.dashboard-subscription-test]]."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.pulse.send-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.channel.core :as channel]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.send :as notification.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.send :as pulse.send]
   [metabase.pulse.test-util :as pulse.test-util]
   [metabase.test :as mt]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :each
  (fn warn-possible-rebuild
    [thunk]
    (testing "[PRO TIP] If this test fails, you may need to rebuild the bundle with `bun run build-static-viz`\n\n"
      (thunk))))

(deftest channel-recipients-includes-channel-id-test
  (testing "Slack channel-recipients includes channel_id when present in pulse_channel details"
    (is (= [{:type    :notification-recipient/raw-value
             :details {:value "#my-channel" :channel_id "C0ABC123"}}]
           (#'pulse.send/channel-recipients
            {:channel_type "slack"
             :details      {:channel "#my-channel" :channel_id "C0ABC123"}}))))
  (testing "Slack channel-recipients omits channel_id when absent from pulse_channel details"
    (is (= [{:type    :notification-recipient/raw-value
             :details {:value "#my-channel"}}]
           (#'pulse.send/channel-recipients
            {:channel_type "slack"
             :details      {:channel "#my-channel"}}))))
  (testing "Email recipients are unaffected"
    (is (= [{:type    :notification-recipient/raw-value
             :details {:value "test@example.com"}}]
           (#'pulse.send/channel-recipients
            {:channel_type "email"
             :recipients   [{:email "test@example.com"}]})))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                               Util Fns & Macros                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn do-with-pulse-for-card
  "Creates a Pulse and other relevant rows for a `card` (using `pulse` and `pulse-card` properties if specified), then
  invokes

    (f pulse)"
  [{:keys [pulse pulse-card channel pulse-channel card]
    :or   {pulse-channel :email}}
   f]
  (mt/with-temp [:model/Pulse        {pulse-id :id, :as pulse} (merge {:name "Pulse Name"} pulse)
                 :model/PulseCard    _ (merge {:pulse_id        pulse-id
                                               :card_id         (u/the-id card)
                                               :position        0}
                                              pulse-card)
                 ;; channel is currently only used for http
                 :model/Channel      {chn-id :id} (merge {:type    :channel/http
                                                          :details {:url         "https://metabase.com/testhttp"
                                                                    :auth-method "none"}}
                                                         channel)
                 :model/PulseChannel {pc-id :id} (case pulse-channel
                                                   :email
                                                   {:pulse_id pulse-id
                                                    :channel_type "email"}

                                                   :slack
                                                   {:pulse_id     pulse-id
                                                    :channel_type "slack"
                                                    :details      {:channel "#general"}}

                                                   :http
                                                   {:pulse_id     pulse-id
                                                    :channel_type "http"
                                                    :channel_id   chn-id})]
    (if (= pulse-channel :email)
      (mt/with-temp [:model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                     :pulse_channel_id pc-id}]
        (f pulse))
      (f pulse))))

(defmacro with-pulse-for-card
  "e.g.

    (with-pulse-for-card [pulse {:card my-card, :pulse pulse-properties, ...}]
      ...)"
  [[pulse-binding properties] & body]
  `(do-with-pulse-for-card ~properties (fn [~pulse-binding] ~@body)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                     Tests                                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(deftest ^:parallel goal-met-test
  (let [alert-above-pulse {:send_condition "goal_above"}
        alert-below-pulse {:send_condition "goal_below"}
        progress-result   (fn [val] {:card   {:display                :progress
                                              :visualization_settings {:progress.goal    5}}
                                     :result {:data {:rows [[val]]}}})
        timeseries-result (fn [val] {:card   {:display                :bar
                                              :visualization_settings {:graph.goal_value 5}}
                                     :result {:data {:cols [{:source :breakout}
                                                            {:name           "avg"
                                                             :source         :aggregation
                                                             :base_type      :type/Integer
                                                             :effective-type :type/Integer
                                                             :semantic_type  :type/Quantity}]
                                                     :rows [["2021-01-01T00:00:00Z" val]]}}})
        goal-met?           (requiring-resolve 'metabase.notification.payload.impl.card/goal-met?)]
    (testing "Progress bar"
      (testing "alert above"
        (testing "value below goal"  (is (false? (goal-met? alert-above-pulse (progress-result 4)))))
        (testing "value equals goal" (is (true? (goal-met? alert-above-pulse (progress-result 5)))))
        (testing "value above goal"  (is (true? (goal-met? alert-above-pulse (progress-result 6))))))
      (testing "alert below"
        (testing "value below goal"  (is (true? (goal-met? alert-below-pulse (progress-result 4)))))
        (testing "value equals goal (#10899)" (is (false? (goal-met? alert-below-pulse (progress-result 5)))))
        (testing "value above goal"  (is (false? (goal-met? alert-below-pulse (progress-result 6)))))))
    (testing "Timeseries"
      (testing "alert above"
        (testing "value below goal"  (is (false? (goal-met? alert-above-pulse (timeseries-result 4)))))
        (testing "value equals goal" (is (true? (goal-met? alert-above-pulse (timeseries-result 5)))))
        (testing "value above goal"  (is (true? (goal-met? alert-above-pulse (timeseries-result 6))))))
      (testing "alert below"
        (testing "value below goal"  (is (true? (goal-met? alert-below-pulse (timeseries-result 4)))))
        (testing "value equals goal" (is (false? (goal-met? alert-below-pulse (timeseries-result 5)))))
        (testing "value above goal"  (is (false? (goal-met? alert-below-pulse (timeseries-result 6)))))))))

(deftest nonuser-email-test
  (testing "A saved dashboard subscription includes an unsubscribe link for external recipients"
    (notification.tu/with-send-notification-sync
      (mt/with-temp [:model/Card                  {card-id :id} {:name          "Test card"
                                                                 :dataset_query {:database (mt/id)
                                                                                 :type     :native
                                                                                 :native   {:query "select * from checkins"}}
                                                                 :display       :table}
                     :model/Dashboard             {dashboard-id :id} {}
                     :model/DashboardCard         {dashcard-id :id} {:dashboard_id dashboard-id :card_id card-id}
                     :model/Pulse                 {pulse-id :id} {:name "Pulse Name" :dashboard_id dashboard-id}
                     :model/PulseCard             _ {:pulse_id pulse-id
                                                     :card_id  card-id
                                                     :dashboard_card_id dashcard-id}
                     :model/PulseChannel          {pc-id :id} {:pulse_id pulse-id
                                                               :details  {:emails ["nonuser@metabase.com"]}}
                     :model/PulseChannelRecipient _ {:user_id          (pulse.test-util/rasta-id)
                                                     :pulse_channel_id pc-id}]
        (pulse.test-util/email-test-setup!
         (pulse.send/send-pulse! (models.pulse/retrieve-notification pulse-id))
         (is (mt/received-email-body? :rasta #"Manage your subscriptions"))
         (is (mt/received-email-body? "nonuser@metabase.com" #"Unsubscribe"))
         (is (mt/received-email-body? "nonuser@metabase.com" (re-pattern (str "pulse-id(?:&#x3D;|=)" pulse-id)))))))))

(deftest partial-channel-failure-will-deliver-all-that-success-test
  (testing "if a pulse is set to send to multiple channels and one of them fail, the other channels should still receive the message"
    (notification.tu/with-send-notification-sync
      (mt/with-temp
        [:model/Dashboard    {dashboard-id :id} {}
         :model/Pulse        {pulse-id :id} {:name         "Test Pulse"
                                             :dashboard_id dashboard-id}
         :model/PulseChannel _              {:pulse_id pulse-id
                                             :channel_type "email"
                                             :details      {:emails ["foo@metabase.com"]}}
         :model/PulseChannel _              {:pulse_id     pulse-id
                                             :channel_type "slack"
                                             :details      {:channel "#general"}}]
        (let [original-render-noti (mt/original-fn #'channel/render-notification)]
          (with-redefs [channel/render-notification (fn [& args]
                                                      (if (= :channel/slack (first args))
                                                        (throw (ex-info "Slack failed" {}))
                                                        (apply original-render-noti args)))]
            ;; slack failed but email should still be sent; the synchronous caller then learns that slack
            ;; failed (GDGT-3144)
            (is (= {:channel/email 1}
                   (update-vals
                    (pulse.test-util/with-captured-channel-send-messages!
                      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                            #"Failed to deliver to channel/slack$"
                                            (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id)))))
                    count)))))))))

(deftest failure-on-several-channels-names-each-channel-test
  (testing "a synchronous send that fails on several channels names each channel in one exception (GDGT-3144)"
    (notification.tu/with-send-notification-sync
      (mt/with-temp
        [:model/Dashboard    {dashboard-id :id} {}
         :model/Pulse        {pulse-id :id} {:name         "Test Pulse"
                                             :dashboard_id dashboard-id}
         :model/PulseChannel _              {:pulse_id     pulse-id
                                             :channel_type "email"
                                             :details      {:emails ["foo@metabase.com"]}}
         :model/PulseChannel _              {:pulse_id     pulse-id
                                             :channel_type "slack"
                                             :details      {:channel "#general"}}]
        (with-redefs [channel/render-notification (fn [channel-type & _]
                                                    (throw (ex-info (str (name channel-type) " failed") {})))]
          (let [e (is (thrown? clojure.lang.ExceptionInfo
                               (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))))]
            ;; the channels come in the pulse's channel order, which the test does not fix
            (is (re-matches #"Failed to deliver to (channel/email, channel/slack|channel/slack, channel/email)"
                            (ex-message e)))
            (is (=? {:status-code     502
                     :error-code      :notification/delivery-failed
                     :notification-id pulse-id}
                    (ex-data e)))
            (is (= #{:channel/email :channel/slack}
                   (set (map :channel_type (:failed-handlers (ex-data e))))))))))))

(deftest channels-of-one-pulse-are-queued-separately-test
  (testing "each channel of a dashboard subscription is its own queue entry, so one channel does not replace another (GDGT-3400)"
    (mt/with-temp
      [:model/Dashboard    {dashboard-id :id} {}
       :model/Pulse        {pulse-id :id}     {:name         "Test Pulse"
                                               :dashboard_id dashboard-id}
       :model/PulseChannel _                  {:pulse_id     pulse-id
                                               :channel_type "email"
                                               :details      {:emails ["foo@metabase.com"]}}
       :model/PulseChannel _                  {:pulse_id     pulse-id
                                               :channel_type "slack"
                                               :details      {:channel "#general"}}]
      ;; no worker takes from this queue, so every channel is still in it when the send ends
      (let [queue (#'notification.send/create-dedup-priority-queue)]
        (mt/with-dynamic-fn-redefs [notification.send/send-notification-async!
                                    (fn [notification]
                                      (#'notification.send/put-notification! queue notification))]
          (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id) :async? true))
        (is (= #{:channel/email :channel/slack}
               (set (for [notification (repeatedly #(#'notification.send/take-notification-with-timeout! queue 0))
                          :while       notification]
                      (-> notification :handlers first :channel_type)))))))))

(deftest webhook-failure-names-the-channel-test
  (testing "a pulse webhook handler carries its channel under :channel; the failure still names the channel (GDGT-3144)"
    (notification.tu/with-send-notification-sync
      (mt/with-temp
        [:model/Dashboard    {dashboard-id :id} {}
         :model/Channel      {channel-id :id} {:type    :channel/http
                                               :details {:url         "https://example.com/test"
                                                         :auth-method :none}}
         :model/Pulse        {pulse-id :id}   {:name         "Test Pulse"
                                               :dashboard_id dashboard-id}
         :model/PulseChannel _                {:pulse_id     pulse-id
                                               :channel_type "http"
                                               :channel_id   channel-id}]
        (with-redefs [channel/render-notification (fn [& _] (throw (ex-info "http failed" {})))]
          (let [e (is (thrown? clojure.lang.ExceptionInfo
                               (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))))]
            (is (= (str "Failed to deliver to channel/http " channel-id) (ex-message e)))
            (is (=? {:failed-handlers [{:channel_type :channel/http
                                        :channel_id   channel-id}]}
                    (ex-data e)))))))))

(deftest send-pulse-with-no-self-service-creator-test
  (testing "A dashboard subscription still sends successfully when its creator has no data permissions on the underlying table (#18009)"
    (let [mp (mt/metadata-provider)]
      (mt/with-temp [:model/Dashboard {dash-id :id} {}
                     :model/Card      {card-id :id} {:dataset_query (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                                        (lib/aggregate (lib/count)))}
                     :model/DashboardCard {dc-id :id} {:dashboard_id dash-id :card_id card-id}]
        (mt/with-no-data-perms-for-all-users!
          (with-pulse-for-card [{pulse-id :id}
                                {:card       card-id
                                 :pulse      {:dashboard_id dash-id :creator_id (mt/user->id :rasta)}
                                 :pulse-card {:dashboard_card_id dc-id}}]
            (mt/with-fake-inbox
              (let [results (pulse.test-util/with-captured-channel-send-messages!
                              (mt/with-temporary-setting-values [site-url "https://testmb.com"]
                                (pulse.send/send-pulse! (t2/select-one :model/Pulse :id pulse-id))))]
                (is (seq (:channel/email results)))))))))))

(deftest send-pulse-without-dashboard-is-skipped-test
  (testing "a pulse without a dashboard is not a dashboard subscription, so nothing is sent"
    (mt/with-temp [:model/Card         {card-id :id}  (pulse.test-util/checkins-query-card {:limit 1})
                   :model/Pulse        {pulse-id :id} {:name (mt/random-name)}
                   :model/PulseCard    _              {:pulse_id pulse-id
                                                       :card_id  card-id}
                   :model/PulseChannel _              {:pulse_id     pulse-id
                                                       :channel_type "email"
                                                       :details      {:emails ["foo@metabase.com"]}}]
      (notification.tu/with-send-notification-sync
        (is (empty? (pulse.test-util/with-captured-channel-send-messages!
                      (pulse.send/send-pulse! (models.pulse/retrieve-notification pulse-id)))))))))
