(ns metabase.channel.impl.email-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.channel.core :as channel]
   [metabase.channel.email :as email]
   [metabase.channel.email.result-attachment :as email.result-attachment]
   [metabase.channel.impl.email :as email.impl]
   [metabase.channel.render.util :as render.util]
   [metabase.channel.urls :as urls]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.notification.models :as models.notification]
   [metabase.notification.send :as notification.send]
   [metabase.notification.test-util :as notification.tu]
   [metabase.task-history.core :as task-history]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest bcc-enabled-test
  (testing "When bcc is not enabled, return an email that uses to:"
    (let [sent-message (atom nil)]
      (mt/with-dynamic-fn-redefs [email/send-email! (fn [_ message]
                                                      (reset! sent-message message))]
        (mt/with-temporary-setting-values [email-from-address "metamailman@metabase.com"
                                           email-smtp-host    "fake_smtp_host"
                                           email-smtp-port    587
                                           bcc-enabled?       false]
          (channel/send! {:type :channel/email} {:subject      "Test"
                                                 :recipients   ["ngoc@metabase.com"]
                                                 :message-type :html
                                                 :message      "Test message"})
          (is (=? {:to ["ngoc@metabase.com"]}
                  @sent-message)))))))

(deftest email-channel-respects-recipient-cap-test
  (testing "channel/send! :channel/email splits oversized recipient lists into batches of at most `email-max-recipients-per-message`"
    (let [sent (atom [])]
      (mt/with-dynamic-fn-redefs [email/send-email! (fn [_ details]
                                                      (swap! sent conj (or (:bcc details) (:to details)))
                                                      details)]
        (mt/with-temporary-setting-values [email-from-address               "metamailman@metabase.com"
                                           email-smtp-host                  "fake_smtp_host"
                                           email-smtp-port                  587
                                           email-max-recipients-per-message 10]
          (let [recipients (mapv #(format "user-%03d@metabase.test" %) (range 25))]
            (channel/send! {:type :channel/email}
                           {:subject        "Job failed"
                            :recipients     recipients
                            :message-type   :html
                            :message        "<p>uh oh</p>"
                            :recipient-type :bcc})
            (testing "one SMTP call per batch — 25 recipients capped at 10 → 3 batches"
              (is (= 3 (count @sent))))
            (testing "no batch exceeds the cap"
              (is (every? #(<= (count %) 10) @sent)))
            (testing "every recipient appears exactly once, in order"
              (is (= recipients (vec (mapcat identity @sent))))
              (is (apply distinct? (mapcat identity @sent))))))))))

(deftest assoc-attachment-booleans-test
  (testing "assoc-attachment-booleans function"
    (testing "handles visualizer dashcards by matching on both card_id and dashboard_card_id"
      (let [visualizer-dashcard {:id 100
                                 :visualization_settings {:visualization {}}}
            visualizer-part {:card {:id 1 :name "Visualizer Card"}
                             :dashcard visualizer-dashcard}
            matching-part-config {:card_id 1
                                  :dashboard_card_id 100
                                  :include_csv true
                                  :include_xls true}
            result (mt/with-dynamic-fn-redefs [render.util/is-visualizer-dashcard? (constantly true)]
                     (email.result-attachment/assoc-attachment-booleans [matching-part-config] [visualizer-part]))]
        (is (true? (-> result first :card :include_csv))
            "Should include CSV attachment setting from matching part config")
        (is (true? (-> result first :card :include_xls))
            "Should include XLS attachment setting from matching part config")))
    (testing "falls back to matching on card_id only when no perfect visualizer match is found"
      (let [regular-dashcard {:id 200}
            regular-part {:card {:id 2 :name "Regular Card"}
                          :dashcard regular-dashcard}
            matching-part-config {:card_id 2
                                  :dashboard_card_id 999 ;; Different from the dashcard.id
                                  :include_csv true
                                  :format_rows true}
            result (email.result-attachment/assoc-attachment-booleans [matching-part-config] [regular-part])]
        (is (true? (-> result first :card :include_csv))
            "Should include CSV attachment setting using the fallback match")
        (is (true? (-> result first :card :format_rows))
            "Should include format_rows setting using the fallback match")))))

(defn- test-dashcard
  "A DashboardCard row for card `card-id` on dashboard `dashboard-id`, as a Dashboard Subscription part carries it."
  [id dashboard-id card-id]
  {:id                     id
   :dashboard_id           dashboard-id
   :card_id                card-id
   :created_at             (t/offset-date-time)
   :updated_at             (t/offset-date-time)
   :size_x                 4
   :size_y                 4
   :row                    0
   :col                    0
   :parameter_mappings     []
   :visualization_settings {}
   :entity_id              "test-dashcard-entityy"
   :action_id              nil
   :dashboard_tab_id       nil
   :inline_parameters      nil})

(defn- render-email!
  "The email messages of `notification` for `handler`, rendered with an attachment directory that is deleted afterwards."
  [notification handler]
  (let [dir (channel/attachment-dir)]
    (try
      (doall (channel/render-notification :channel/email notification (assoc handler :attachment_dir dir)))
      (finally
        (channel/delete-attachment-dir! dir)))))

(def ^:private empty-result
  "A QP result with no rows."
  {:data {:cols [] :rows []} :row_count 0})

(deftest dashboard-notification-dashcard-links-test
  (testing "Dashboard notification renders dashcard links with parameters like Slack implementation"
    (let [dashboard-id 42
          card-id 123
          dashcard-id 456
          dashboard-params [{:name "State"
                             :slug "state"
                             :id "63e719d0"
                             :default ["CA" "NY" "NJ"]
                             :type "string/="
                             :sectionId "location"}]
          notification {:payload_type :notification/dashboard
                        :payload {:dashboard {:id dashboard-id
                                              :name "Test Dashboard"}
                                  :parameters dashboard-params
                                  :top_level_parameters dashboard-params
                                  :dashboard_parts [{:type :card
                                                     :card {:id card-id
                                                            :name "Test Card"}
                                                     :dashcard (test-dashcard dashcard-id dashboard-id card-id)
                                                     :result empty-result}]
                                  :dashboard_subscription {:id 789
                                                           :dashboard_subscription_dashcards []}}}
          recipients [{:type :notification-recipient/user
                       :user {:email "test@example.com"}}]]
      (mt/with-temporary-setting-values [site-url "http://example.com"]
        (binding [urls/*dashcard-parameters* dashboard-params]
          (let [result (render-email! notification {:recipients recipients})
                rendered-content (-> result first :message first :content)]
            (testing "Dashboard parameters are bound during rendering"
              (is (some? result))
              (is (= 1 (count result)))
              (is (string? rendered-content))
              (is (str/includes? rendered-content "http://example.com/dashboard/42?state=CA&amp;state=NY&amp;state=NJ#scrollTo=456")))))))))

(deftest dashboard-email-unsubscribe-link-needs-a-handler-test
  (testing "an external recipient gets an unsubscribe link only when it names its notification handler"
    (let [notification {:payload_type :notification/dashboard
                        :payload      {:dashboard              {:id 1 :name "Test Dashboard"}
                                       :parameters             []
                                       :dashboard_parts        []
                                       :dashboard_subscription {:id 9 :dashboard_subscription_dashcards []}}}
          recipient    {:type    :notification-recipient/raw-value
                        :details {:value "external@example.com"}}
          content      (fn [recipient]
                         (-> (render-email! notification {:recipients [recipient]}) first :message first :content))]
      (mt/with-temporary-setting-values [site-url "http://example.com"]
        (testing "with a handler: a notification unsubscribe link"
          (let [body (content (assoc recipient :notification_handler_id 5))]
            (is (str/includes? body "Unsubscribe"))
            (is (str/includes? body "notification-handler-id"))))
        (testing "without one: no link, and no pulse link from the subscription's id"
          (let [body (content recipient)]
            (is (not (str/includes? body "Unsubscribe")))
            (is (not (str/includes? body "pulse-id")))))
        (testing "on an unsaved notification: no link, even when the recipient names a handler"
          (let [body (-> (render-email! (update-in notification [:payload :dashboard_subscription] dissoc :id)
                                        {:recipients [(assoc recipient :notification_handler_id 5)]})
                         first :message first :content)]
            (is (not (str/includes? body "Unsubscribe")))
            (is (not (str/includes? body "notification-handler-id")))))))))

(deftest dashboard-subscription-part-error-isolation-test
  (testing "One card failing to render does not break the whole dashboard subscription; the failed
            card degrades to an error placeholder and the remaining cards still render (#74007)"
    (let [notification {:payload_type :notification/dashboard
                        :payload {:dashboard       {:id 1 :name "Test Dashboard"}
                                  :parameters      []
                                  :dashboard_parts [{:type :card :card {:id 1 :name "Good Card"} :dashcard {:id 10 :dashboard_id 1}}
                                                    {:type :card :card {:id 2 :name "Bad Card"}  :dashcard {:id 20 :dashboard_id 1}}]
                                  :dashboard_subscription {:id 9 :dashboard_subscription_dashcards []}}}
          recipients   [{:type :notification-recipient/user :user {:email "test@example.com"}}]]
      (mt/with-temporary-setting-values [site-url "http://example.com"]
        ;; The bad card returns lazy Hiccup that throws only when realized by `html` - the exact failure
        ;; mode where a render error escapes the per-card try/catch and would otherwise abort delivery.
        (mt/with-dynamic-fn-redefs [email.impl/render-part (fn [_timezone part _options]
                                                             (if (= 2 (-> part :card :id))
                                                               {:content [:div (lazy-seq (throw (ex-info "boom while realizing" {})))]}
                                                               {:content [:div "GOOD-CARD-BODY"]}))]
          (let [result  (render-email! notification {:recipients recipients})
                content (-> result first :message first :content)]
            (is (string? content))
            (testing "the healthy card still renders"
              (is (str/includes? content "GOOD-CARD-BODY")))
            (testing "the failed card degrades to the error placeholder"
              (is (str/includes? content "An error occurred while displaying this card.")))))))))

(deftest render-body-prometheus-metric-test
  (testing "rendering a user-provided template increments the template-render counter"
    (mt/with-prometheus-system! [_ system]
      (let [template {:details {:type :email/handlebars-text
                                :subject "Test"
                                :body "Hello {{name}}"}}]
        (#'email.impl/render-body template {:name "World"})
        (is (= 1.0 (mt/metric-value system :metabase-notification/template-render
                                    {:template-type :email/handlebars-text
                                     :channel-type  :channel/email}))))))
  (testing "rendering a resource template also increments the counter with the correct label"
    (mt/with-prometheus-system! [_ system]
      (let [template {:details {:type :email/handlebars-resource
                                :subject "Test"
                                :path "notification_card"}}]
        ;; render-body will throw if the payload doesn't match the template, but the metric
        ;; fires before the render, so we just need to not blow up
        (try (#'email.impl/render-body template {})
             (catch Exception _))
        (is (= 1.0 (mt/metric-value system :metabase-notification/template-render
                                    {:template-type :email/handlebars-resource
                                     :channel-type  :channel/email})))))))

(deftest notification-recipients-skips-api-key-users-test
  (testing "API-key users are filtered out of notification recipients (GDGT-2402)"
    (let [recipients [{:type :notification-recipient/group
                       :permissions_group {:members [{:email "alice@metabase.com"   :type :personal}
                                                     {:email "api-key-user-abc@api-key.invalid" :type :api-key}]}}
                      {:type :notification-recipient/user
                       :user {:email "api-key-user-def@api-key.invalid" :type :api-key}}
                      {:type :notification-recipient/raw-value
                       :details {:value "ops@metabase.com"}}]]
      (is (= ["alice@metabase.com" "ops@metabase.com"]
             (email/notification-recipients->emails recipients {}))))))

(deftest render-body-logging-test
  (testing "rendering a user-provided template logs a debug message, without leaking the template body"
    (mt/with-log-messages-for-level [messages :debug]
      (let [template {:details {:type :email/handlebars-text
                                :subject "Test"
                                :body "Hello {{name}}"}}]
        (#'email.impl/render-body template {:name "World"})
        (is (some (fn [{:keys [message]}]
                    (re-find #"Rendering user-provided template" message))
                  (messages)))
        (testing "the template body itself is not logged"
          (is (not (some (fn [{:keys [message]}]
                           (re-find #"Hello" message))
                         (messages)))))))))

(deftest email-branding-hidden-when-whitelabel-test
  (testing "the 'Made with Metabase' footer respects the :whitelabel premium feature"
    (notification.tu/with-notification-testing-setup!
      (notification.tu/with-card-notification
        [notification {:card         {:name          "Orders question"
                                      :dataset_query (let [mp (mt/metadata-provider)]
                                                       (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                           (lib/limit 1)))}
                       :subscriptions [{:type          :notification-subscription/cron
                                        :cron_schedule "0 0 0 * * ? *"}]
                       :handlers      [{:channel_type :channel/email
                                        :recipients   [{:type    :notification-recipient/user
                                                        :user_id (mt/user->id :crowberto)}]}]}]
        (let [render! (fn []
                        (-> (notification.tu/with-captured-channel-send!
                              (#'notification.send/send-notification-sync! notification))
                            :channel/email first :message first :content))]
          (testing "branding link is present without whitelabel"
            (mt/with-premium-features #{}
              (is (str/includes? (render!) "Made with"))))
          ;; Whitelabeling is only wired up in EE builds (`enable-whitelabeling?` is gated on
          ;; `config/ee-available?`), so `:whitelabel` can never hide the footer on OSS builds.
          ;; The EE app-db jobs run this same file with EE on the classpath and cover the hidden case.
          (mt/when-ee-evailable
           (testing "branding link is hidden with whitelabel"
             (mt/with-premium-features #{:whitelabel}
               (is (not (str/includes? (render!) "Made with")))))))))))

(defn- statements-of-alert-send!
  "The number of app DB statements of sending an alert created by `creator-id` to `n-handlers` email handlers."
  [creator-id n-handlers]
  (notification.tu/with-notification-testing-setup!
    (notification.tu/with-card-notification
      [notification {:card         {:name          "Orders question"
                                    :dataset_query (let [mp (mt/metadata-provider)]
                                                     (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                                                         (lib/limit 1)))}
                     :notification {:creator_id creator-id}
                     :subscriptions [{:type          :notification-subscription/cron
                                      :cron_schedule "0 0 0 * * ? *"}]
                     :handlers      (vec (repeat n-handlers
                                                 {:channel_type :channel/email
                                                  :recipients   [{:type    :notification-recipient/user
                                                                  :user_id (mt/user->id :crowberto)}]}))}]
      (t2/with-call-count [call-count]
        (notification.tu/with-captured-channel-send!
          (#'notification.send/send-notification-sync! notification))
        (call-count)))))

(defn- statements-of-task-histories!
  "The number of app DB statements of recording `n` task histories, the accepted cost of `n` email handlers."
  [n]
  (t2/with-call-count [call-count]
    (dotimes [_ n]
      (task-history/with-task-history {:task "channel-send"} nil))
    (call-count)))

(deftest alert-send-statements-per-email-handler-test
  (testing "an extra email handler of an alert costs no more than its task history"
    (statements-of-alert-send! (mt/user->id :crowberto) 2)
    (let [two (statements-of-alert-send! (mt/user->id :crowberto) 2)
          six (statements-of-alert-send! (mt/user->id :crowberto) 6)]
      (is (<= (- six two) (- (statements-of-task-histories! 6) (statements-of-task-histories! 2)))))))

(deftest alert-send-statements-per-email-handler-download-levels-test
  (mt/when-ee-evailable
   (testing "an extra email handler of an alert sent for a non-admin creator costs no more than its task history"
     (mt/with-premium-features #{:advanced-permissions}
       (let [creator-id (mt/user->id :rasta)]
         (statements-of-alert-send! creator-id 2)
         (let [two (statements-of-alert-send! creator-id 2)
               six (statements-of-alert-send! creator-id 6)]
           (is (<= (- six two) (- (statements-of-task-histories! 6) (statements-of-task-histories! 2))))))))))

(defn- statements-of-dashboard-email!
  "The number of app DB statements of rendering a dashboard email with `n` csv attachments of one Database."
  [n]
  (let [mp        (mt/metadata-provider)
        query     (lib/query mp (lib.metadata/table mp (mt/id :venues)))
        result    (assoc (mt/process-query query) :database_id (mt/id))
        dashcards (mapv #(test-dashcard (+ 1000 %) 1 (+ 2000 %)) (range n))
        parts     (mapv (fn [dashcard]
                          {:type      :card
                           :card      {:id (:card_id dashcard) :name "Venues" :dataset_query query}
                           :dashcard  dashcard
                           :result    result})
                        dashcards)
        notification {:payload_type :notification/dashboard
                      :payload      {:dashboard              {:id 1 :name "Test Dashboard"}
                                     :parameters             []
                                     :dashboard_parts        parts
                                     :dashboard_subscription {:id 9
                                                              :dashboard_subscription_dashcards
                                                              (mapv #(assoc (select-keys % [:id :card_id]) :dashboard_card_id (:id %) :include_csv true)
                                                                    dashcards)}}
                      :creator_id   (mt/user->id :crowberto)}
        recipients   [{:type :notification-recipient/user :user {:email "test@example.com"}}]]
    (mt/with-dynamic-fn-redefs [email.impl/render-part (fn [_timezone _part _options] {:content [:div "BODY"]})]
      (t2/with-call-count [call-count]
        (let [messages (render-email! notification {:recipients recipients})]
          [(call-count) (count (filter #(= :attachment (:type %)) (-> messages first :message)))])))))

(deftest dashboard-email-statements-per-csv-attachment-test
  (testing "csv attachments of one Database read the Database once"
    (statements-of-dashboard-email! 2)
    (let [[two two-attachments] (statements-of-dashboard-email! 2)
          [six six-attachments] (statements-of-dashboard-email! 6)]
      (is (< two-attachments six-attachments))
      (is (= two six)))))

(deftest dashboard-email-reads-handler-options-test
  (let [notification {:payload_type :notification/dashboard
                      :creator_id   (mt/user->id :rasta)
                      :payload      {:dashboard              {:id 1 :name "Test Dashboard"}
                                     :parameters             []
                                     :dashboard_parts        [{:type :card :card {:id 1 :name "Card"} :dashcard {:id 10 :dashboard_id 1}}]
                                     :dashboard_subscription {:id 9 :dashboard_subscription_dashcards []}}}
        recipients   [{:type :notification-recipient/user :user {:email "test@example.com"}}]
        ;; handlers as a stored NotificationHandler hydrates, not hand-built maps
        handler-of   (fn [details]
                       (mt/with-model-cleanup [:model/Notification]
                         (let [[noti] (models.notification/create-notifications!
                                       [{:payload_type :notification/testing
                                         :active       true
                                         :subscriptions []
                                         :handlers     [(cond-> {:channel_type :channel/email :recipients []}
                                                          details (assoc :details details))]}])]
                           (-> (t2/select-one :model/NotificationHandler :notification_id (:id noti))
                               (assoc :recipients recipients)))))
        render!      (fn [details]
                       (mt/with-dynamic-fn-redefs [email.impl/render-part (fn [_timezone _part _options] {:content [:div "CARD-BODY"]})
                                                   email.impl/dashboard-pdf-attachment (fn [& _] {:type :attachment :content-type "application/pdf"
                                                                                                  :file-name "d.pdf" :content (java.net.URI. "file:///tmp/d.pdf")
                                                                                                  :description "PDF"})]
                         (mt/with-temporary-setting-values [site-url "http://example.com"]
                           (first (render-email! notification (handler-of details))))))
        pdf?         (fn [message] (boolean (some #(= "application/pdf" (:content-type %)) (:message message))))]
    (testing "no options: the dashboard name is the subject, the content is inline, there is no PDF"
      (let [message (render! nil)]
        (is (= "Test Dashboard" (:subject message)))
        (is (str/includes? (-> message :message first :content) "CARD-BODY"))
        (is (not (pdf? message)))))
    (testing "subject"
      (is (= "Weekly KPIs" (:subject (render! {:subject "Weekly KPIs"})))))
    (testing "attachment_only leaves the card content out of the body"
      (let [message (render! {:attachment_only true})]
        (is (not (str/includes? (-> message :message first :content) "CARD-BODY")))))
    (testing "include_pdf attaches the dashboard PDF"
      (is (pdf? (render! {:include_pdf true}))))))
