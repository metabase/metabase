(ns metabase.analytics.stats-test
  (:require
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.analytics.stats :as stats :refer [legacy-anonymous-usage-stats]]
   [metabase.app-db.core :as mdb]
   [metabase.channel.settings :as channel.settings]
   [metabase.config.core :as config]
   [metabase.core.core :as mbc]
   [metabase.lib.core :as lib]
   [metabase.notification.test-util :as notification.tu]
   [metabase.premium-features.settings :as premium-features.settings]
   [metabase.query-processor.util :as qp.util]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(deftest ^:parallel merge-count-maps-test
  (testing "Merging maps with various scenarios"
    (are [expected input-maps _description]
         (= expected (#'stats/merge-count-maps input-maps))

      {:a 1, :b 2}
      [{:a 1} {:b 2}]
      "Merging two maps with non-overlapping keys"

      {:a 3, :b 2}
      [{:a 1, :b 2} {:a 2}]
      "Merging two maps with overlapping keys"

      {:a 1, :b 22, :c 30}
      [{:a 1, :b 2} {:b 20, :c 30} {}]
      "Merging more than two maps"

      {:a 1, :b 1}
      [{:a 1} {:b "other values, like strings, are considered to be 1"}]
      "Handling string values"

      {:a 1, :b 22, :c 30, :d 1}
      [{:a 1, :b 2} {:b 20, :c 30} {:d "strings count as one"}]
      "Comprehensive test with all scenarios"

      {}
      [{} {} {}]
      "Merging empty maps"

      {:a 1, :b 2}
      [{:a 1, :b 2}]
      "Merging a single map")))

(deftest ^:parallel bin-small-number-test
  (are [expected n] (= expected
                       (#'stats/bin-small-number n))
    "0"     0
    "1-5"   1
    "1-5"   5
    "6-10"  6
    "6-10"  10
    "11-25" 11
    "11-25" 25
    "25+"   26
    "25+"   500))

(deftest ^:parallel bin-medium-number-test
  (are [expected n] (= expected
                       (#'stats/bin-medium-number n))
    "0"       0
    "1-5"     1
    "1-5"     5
    "6-10"    6
    "6-10"    10
    "11-25"   11
    "11-25"   25
    "26-50"   26
    "26-50"   50
    "51-100"  51
    "51-100"  100
    "101-250" 101
    "101-250" 250
    "250+"    251
    "250+"    5000))

(deftest anonymous-usage-stats-test
  (mt/with-dynamic-fn-redefs [channel.settings/email-configured? (constantly false)
                              channel.settings/slack-configured? (constantly false)]
    (mt/with-temporary-setting-values [site-name          "Metabase"
                                       startup-time-millis 1234.0
                                       google-auth-enabled false
                                       enable-embedding    false]
      (mt/with-temp [:model/Database _ {:is_sample true}]
        (let [stats (legacy-anonymous-usage-stats)]
          (is (partial= {:running_on                           :unknown
                         :check_for_updates                    true
                         :startup_time_millis                  1234
                         :friendly_names                       false
                         :email_configured                     false
                         :slack_configured                     false
                         :sso_configured                       false
                         :has_sample_data                      true
                         :enable_embedding                     false
                         :embedding_app_origin_set             false
                         :appearance_site_name                 false
                         :appearance_help_link                 :metabase
                         :appearance_logo                      false
                         :appearance_favicon                   false
                         :appearance_loading_message           false
                         :appearance_metabot_greeting          false
                         :appearance_login_page_illustration   "default"
                         :appearance_landing_page_illustration "default"
                         :appearance_no_data_illustration      "default"
                         :appearance_no_object_illustration    "default"
                         :appearance_ui_colors                 false
                         :appearance_chart_colors              false
                         :appearance_show_mb_links             false}
                        stats))
          (is (malli= [:map-of :string ms/IntGreaterThanOrEqualToZero]
                      (-> stats :stats :database :dbms_versions))))))))

(deftest anonymous-usage-stats-test-ee-with-values-changed
  ; some settings are behind the whitelabel feature flag
  (mt/with-premium-features #{:whitelabel}
    (mt/with-dynamic-fn-redefs [channel.settings/email-configured? (constantly false)
                                channel.settings/slack-configured? (constantly false)]
      (mt/with-temporary-setting-values [site-name                   "My Company Analytics"
                                         startup-time-millis          1234.0
                                         google-auth-enabled          false
                                         enable-embedding             true
                                         embedding-app-origin         "localhost:8888"
                                         help-link                    :hidden
                                         application-logo-url         "http://example.com/logo.png"
                                         application-favicon-url      "http://example.com/favicon.ico"
                                         loading-message              :running-query
                                         show-metabot                 false
                                         login-page-illustration      "default"
                                         landing-page-illustration    "custom"
                                         no-data-illustration         "none"
                                         no-object-illustration       "custom"
                                         application-colors           {:brand "#123456"}
                                         show-metabase-links          false]
        (mt/with-temp [:model/Database _ {:is_sample true}]
          (let [stats (legacy-anonymous-usage-stats)]
            (is (partial= {:running_on                           :unknown
                           :check_for_updates                    true
                           :startup_time_millis                  1234
                           :friendly_names                       false
                           :email_configured                     false
                           :slack_configured                     false
                           :sso_configured                       false
                           :has_sample_data                      true
                           :enable_embedding                     true
                           :embedding_app_origin_set             false
                           :appearance_site_name                 true
                           :appearance_help_link                 :hidden
                           :appearance_logo                      true
                           :appearance_favicon                   true
                           :appearance_loading_message           true
                           :appearance_metabot_greeting          true
                           :appearance_login_page_illustration   "default"
                           :appearance_landing_page_illustration "custom"
                           :appearance_no_data_illustration      "none"
                           :appearance_no_object_illustration    "custom"
                           :appearance_ui_colors                 true
                           :appearance_chart_colors              false
                           :appearance_show_mb_links             true}
                          stats))
            (is (malli= [:map-of :string ms/IntGreaterThanOrEqualToZero]
                        (-> stats :stats :database :dbms_versions)))))))))

(deftest ^:parallel conversion-test
  (is (= #{true}
         (let [system-stats (get-in (legacy-anonymous-usage-stats) [:stats :system])]
           (into #{} (map #(contains? system-stats %) [:java_version :java_runtime_name :max_memory]))))
      "Spot checking a few system stats to ensure conversion from property names and presence in the anonymous-usage-stats"))

(deftest metrics-anonymous-usage-stats-test
  (testing "should report the metric count"
    (mt/with-temp [:model/Card _ {:type :metric}
                   :model/Card _ {:type :metric :archived true}]
      (is (=?
           {:stats {:metric {:metrics 1}}}
           (legacy-anonymous-usage-stats)))))
  (testing "should correctly check for the card type"
    (mt/with-temp [:model/Card _ {:type :question}
                   :model/Card _ {:type :model}]
      (is (=?
           {:stats {:metric {:metrics 0}}}
           (legacy-anonymous-usage-stats))))))

(defn- bin-large-number
  "Return large bin number. Assumes positive inputs."
  [x]
  (cond
    (= 0 x)           "0"
    (< x 1)           "< 1"
    (<= 1 x 10)       "1-10"
    (<= 11 x 50)      "11-50"
    (<= 51 x 250)     "51-250"
    (<= 251 x 1000)   "251-1000"
    (<= 1001 x 10000) "1001-10000"
    (> x 10000)       "10000+"))

(def ^:private large-histogram (partial #'stats/histogram bin-large-number))

(defn- old-execution-metrics []
  (let [executions (t2/select [:model/QueryExecution :executor_id :running_time :error])]
    {:executions     (count executions)
     :by_status      (frequencies (for [{error :error} executions]
                                    (if error
                                      "failed"
                                      "completed")))
     :num_per_user   (large-histogram executions :executor_id)
     :num_by_latency (frequencies (for [{latency :running_time} executions]
                                    (bin-large-number (/ latency 1000))))}))

(def ^:private query-execution-defaults
  {:hash         (qp.util/query-hash {})
   :running_time 1
   :result_rows  1
   :native       false
   :executor_id  nil
   :card_id      nil
   :context      :ad-hoc
   :started_at   (t/offset-date-time)})

(deftest new-impl-test
  (mt/with-temp [:model/QueryExecution {id1 :id} (merge query-execution-defaults
                                                        {:error "some error"})
                 :model/QueryExecution {id2 :id} (merge query-execution-defaults
                                                        {:error "some error"})
                 :model/QueryExecution {id3 :id} query-execution-defaults]
    (t2/delete! :model/QueryExecution :id [:not-in [id1 id2 id3]])
    (is (= (old-execution-metrics)
           (#'stats/execution-metrics))
        "the new version of the executions metrics works the same way the old one did")))

(deftest execution-metrics-started-at-test
  (testing "execution metrics should not be sensitive to the app db time zone\n"
    (doseq [tz ["Pacific/Auckland" "Europe/Helsinki"]]
      (testing tz
        (mt/with-app-db-timezone-id! tz
          (mt/with-temp [:model/QueryExecution {inside :id} (merge query-execution-defaults
                                                                   {:started_at (-> (t/offset-date-time (t/zone-id "UTC"))
                                                                                    (t/minus (t/days 30))
                                                                                    (t/plus (t/minutes 10)))})
                         :model/QueryExecution {outside :id} (merge query-execution-defaults
                                                                    {:started_at (-> (t/offset-date-time (t/zone-id "UTC"))
                                                                                     (t/minus (t/days 30))
                                                                                     (t/minus (t/minutes 10)))})]
            ;; QueryExecutions are written asynchronously in batches, so rows queued by other tests can commit at any
            ;; moment. Count against a table holding only the two rows under test instead of against a delta.
            (t2/delete! :model/QueryExecution :id [:not-in [inside outside]])
            (is (= 1 (:executions (#'stats/execution-metrics)))
                "the 30 day cutoff includes the execution 10 minutes after it and excludes the one 10 minutes before")))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                Pulses & Alerts                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

;; Pulses are subscriptions, counted from the pulse tables; alerts are card notifications, counted from the
;; notification tables. A leftover alert row in pulse (from before alerts moved to notifications) counts as neither.
(deftest pulses-and-alerts-test
  (mt/with-empty-h2-app-db!
    (mt/with-temp [:model/User         u1 {}
                   :model/User         u2 {}
                   :model/Card         c1 {:creator_id (u/the-id u1)}
                   :model/Card         c2 {:creator_id (u/the-id u1)}
                   :model/Dashboard    d  {}
                   ;; ---------- Pulses ----------
                   :model/Pulse        p1 {:creator_id (u/the-id u1), :dashboard_id (u/the-id d)}
                   :model/Pulse        p2 {:creator_id (u/the-id u2), :dashboard_id (u/the-id d)}
                   :model/PulseChannel _  {:pulse_id (u/the-id p1), :schedule_type "daily", :channel_type "email"}
                   :model/PulseChannel _  {:pulse_id (u/the-id p1), :schedule_type "weekly" :schedule_day "sun", :channel_type "email"}
                   :model/PulseChannel _  {:pulse_id (u/the-id p2), :schedule_type "daily", :channel_type "slack"}
                   :model/PulseCard    _  {:pulse_id (u/the-id p1), :card_id (u/the-id c1)}
                   :model/PulseCard    _  {:pulse_id (u/the-id p1), :card_id (u/the-id c2), :include_csv true}
                   :model/PulseCard    _  {:pulse_id (u/the-id p2), :card_id (u/the-id c1)}
                   ;; ---------- A leftover alert row in pulse ----------
                   :model/Pulse        a  {:creator_id (u/the-id u1), :alert_condition "goal", :alert_first_only true, :alert_above_goal true}
                   :model/PulseChannel _  {:pulse_id (u/the-id a), :schedule_type "hourly", :channel_type "http"}
                   :model/PulseCard    _  {:pulse_id (u/the-id a), :card_id (u/the-id c1), :include_xls true}
                   ;; ---------- A legacy collection pulse, with no dashboard ----------
                   :model/Pulse        cp {:creator_id (u/the-id u1)}
                   :model/PulseChannel _  {:pulse_id (u/the-id cp), :schedule_type "hourly", :channel_type "email"}
                   :model/PulseCard    _  {:pulse_id (u/the-id cp), :card_id (u/the-id c2), :include_xls true}]
      (let [alert (fn [creator card notification-card channel-types & {:as notification}]
                    {:notification (merge {:payload_type :notification/card
                                           :payload      (assoc notification-card :card_id (u/the-id card))
                                           :creator_id   (u/the-id creator)}
                                          notification)
                     :handlers     (for [channel-type channel-types]
                                     {:channel_type channel-type, :recipients []})})]
        (notification.tu/with-temp-notification
          [_ (alert u1 c1 {:send_once true} [:channel/email])]
          (notification.tu/with-temp-notification
            [_ (alert u1 c1 {:send_condition :goal_above} [:channel/email :channel/slack])]
            (notification.tu/with-temp-notification
              [_ (alert u2 c2 {:send_condition :goal_below} [:channel/slack])]
              ;; not counted: inactive
              (notification.tu/with-temp-notification
                [_ (alert u2 c2 {:send_once true, :send_condition :goal_above} [:channel/email :channel/http] :active false)]
                ;; not counted: not a card alert
                (notification.tu/with-temp-notification
                  [_ {:notification {:payload_type :notification/system-event, :creator_id (u/the-id u1)}
                      :handlers     [{:channel_type :channel/http, :recipients []}]}]
                  (is (= {:pulses               2
                          :with_table_cards     1
                          :pulse_types          {"email" 2, "slack" 1}
                          :pulse_schedules      {"daily" 2, "weekly" 1}
                          :num_pulses_per_user  {"1-5" 2}
                          :num_pulses_per_card  {"1-5" 2}
                          :num_cards_per_pulses {"1-5" 2}}
                         (#'stats/pulse-metrics)))
                  (is (= {:alerts               3
                          :with_table_cards     3
                          :first_time_only      1
                          :above_goal           1
                          :alert_types          {"email" 2, "slack" 2}
                          :num_alerts_per_user  {"1-5" 2}
                          :num_alerts_per_card  {"1-5" 2}
                          :num_cards_per_alerts {"1-5" 3}}
                         (#'stats/alert-metrics))))))))))))

(defn- do-with-dashboard-notifications
  "Create the notifications of `specs` (as for [[notification.tu/with-temp-notification]]) and call `thunk` with
  them; a spec's `:legacy-pulse-id` is set on its NotificationDashboard."
  [specs thunk]
  (if-let [[spec & more] (seq specs)]
    (notification.tu/do-with-temp-notification
     (dissoc spec :legacy-pulse-id)
     (fn [notification]
       (when-let [pulse-id (:legacy-pulse-id spec)]
         (t2/update! :model/NotificationDashboard :id (:payload_id notification) {:legacy_pulse_id pulse-id}))
       (do-with-dashboard-notifications more #(thunk (cons notification %)))))
    (thunk [])))

(def ^:private daily-cron  "0 0 8 * * ? *")
(def ^:private weekly-cron "0 0 8 ? * 2 *")

(defn- dashboard-notification
  "The spec of a dashboard notification by `creator` on `dashboard` sending `dashcards`."
  [creator dashboard dashcards & {:keys [cron channel-types active parameters legacy-pulse-id]
                                  :or   {cron daily-cron, channel-types [:channel/email]}}]
  {:notification    (cond-> {:payload_type :notification/dashboard
                             :payload      {:dashboard_id                     (u/the-id dashboard)
                                            :dashboard_subscription_dashcards (vec dashcards)}
                             :creator_id   (u/the-id creator)}
                      (some? active) (assoc :active active)
                      parameters     (assoc-in [:payload :parameters] parameters))
   :subscriptions   [{:type :notification-subscription/cron, :cron_schedule cron}]
   :handlers        (for [channel-type channel-types]
                      {:channel_type channel-type, :recipients []})
   :legacy-pulse-id legacy-pulse-id})

(defn- dashcard-payload
  [dashcard & {:as more}]
  (merge {:card_id (:card_id dashcard), :dashboard_card_id (u/the-id dashcard)} more))

(deftest dashboard-notification-metrics-test
  (testing "dashboard notifications count, active or not, and other notifications don't"
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/User          u1  {}
                     :model/Card          c1  {:creator_id (u/the-id u1)}
                     :model/Card          c2  {:creator_id (u/the-id u1)}
                     :model/Dashboard     d   {}
                     :model/DashboardCard dc1 {:dashboard_id (u/the-id d), :card_id (u/the-id c1)}
                     :model/DashboardCard dc2 {:dashboard_id (u/the-id d), :card_id (u/the-id c2)}]
        (do-with-dashboard-notifications
         [(dashboard-notification u1 d [(dashcard-payload dc1 :include_csv true) (dashcard-payload dc2)]
                                  :channel-types [:channel/email :channel/slack])
          (dashboard-notification u1 d [(dashcard-payload dc1)] :cron weekly-cron :active false)
          {:notification {:payload_type :notification/system-event, :creator_id (u/the-id u1)}
           :handlers     [{:channel_type :channel/email, :recipients []}]}
          {:notification {:payload_type :notification/card
                          :payload      {:card_id (u/the-id c1)}
                          :creator_id   (u/the-id u1)}
           :handlers     [{:channel_type :channel/slack, :recipients []}]}]
         (fn [_]
           (is (= {:pulses               2
                   :with_table_cards     1
                   :pulse_types          {"email" 2, "slack" 1}
                   :pulse_schedules      {"daily" 2, "weekly" 1}
                   :num_pulses_per_user  {"1-5" 1}
                   :num_pulses_per_card  {"1-5" 2}
                   :num_cards_per_pulses {"1-5" 2}}
                  (#'stats/pulse-metrics)))))))))

(deftest migrated-pulse-counted-once-test
  (testing "a pulse with a dashboard notification of that legacy_pulse_id is counted once, from the notification"
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/User          u1  {}
                     :model/Card          c1  {:creator_id (u/the-id u1)}
                     :model/Card          c2  {:creator_id (u/the-id u1)}
                     :model/Dashboard     d   {}
                     :model/DashboardCard dc1 {:dashboard_id (u/the-id d), :card_id (u/the-id c1)}
                     :model/DashboardCard dc2 {:dashboard_id (u/the-id d), :card_id (u/the-id c2)}
                     :model/Pulse         p   {:creator_id (u/the-id u1), :dashboard_id (u/the-id d)}
                     :model/PulseChannel  _   {:pulse_id (u/the-id p), :schedule_type "daily", :channel_type "email"}
                     :model/PulseChannel  _   {:pulse_id (u/the-id p), :schedule_type "daily", :channel_type "slack"}
                     :model/PulseCard     _   {:pulse_id (u/the-id p), :card_id (u/the-id c1)}]
        (do-with-dashboard-notifications
         [(dashboard-notification u1 d [(dashcard-payload dc1) (dashcard-payload dc2 :include_csv true)]
                                  :channel-types [:channel/email :channel/slack]
                                  :legacy-pulse-id (u/the-id p))]
         (fn [_]
           (is (= {:pulses               1
                   :with_table_cards     1
                   :pulse_types          {"email" 1, "slack" 1}
                   :pulse_schedules      {"daily" 2}
                   :num_pulses_per_user  {"1-5" 1}
                   :num_pulses_per_card  {"1-5" 2}
                   :num_cards_per_pulses {"1-5" 1}}
                  (#'stats/pulse-metrics))))))))
  (testing "a pulse split into one notification per schedule counts as that many subscriptions"
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/User          u1  {}
                     :model/Card          c1  {:creator_id (u/the-id u1)}
                     :model/Dashboard     d   {}
                     :model/DashboardCard dc1 {:dashboard_id (u/the-id d), :card_id (u/the-id c1)}
                     :model/Pulse         p   {:creator_id (u/the-id u1), :dashboard_id (u/the-id d)}
                     :model/PulseChannel  _   {:pulse_id (u/the-id p), :schedule_type "daily", :channel_type "email"}
                     :model/PulseChannel  _   {:pulse_id (u/the-id p), :schedule_type "weekly", :schedule_day "mon", :channel_type "slack"}
                     :model/PulseCard     _   {:pulse_id (u/the-id p), :card_id (u/the-id c1)}]
        (do-with-dashboard-notifications
         [(dashboard-notification u1 d [(dashcard-payload dc1)]
                                  :legacy-pulse-id (u/the-id p))
          (dashboard-notification u1 d [(dashcard-payload dc1)]
                                  :cron weekly-cron, :channel-types [:channel/slack], :legacy-pulse-id (u/the-id p))]
         (fn [_]
           (is (= {:pulses               2
                   :with_table_cards     0
                   :pulse_types          {"email" 1, "slack" 1}
                   :pulse_schedules      {"daily" 1, "weekly" 1}
                   :num_pulses_per_user  {"1-5" 1}
                   :num_pulses_per_card  {"1-5" 1}
                   :num_cards_per_pulses {"1-5" 2}}
                  (#'stats/pulse-metrics)))))))))

(deftest pulses-and-dashboard-notifications-merged-per-user-and-card-test
  (testing "a user or card with both pulses and dashboard notifications is one entry of the histogram"
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/User          u1  {}
                     :model/Card          c1  {:creator_id (u/the-id u1)}
                     :model/Dashboard     d   {}
                     :model/DashboardCard dc1 {:dashboard_id (u/the-id d), :card_id (u/the-id c1)}
                     :model/Pulse         p1  {:creator_id (u/the-id u1), :dashboard_id (u/the-id d)}
                     :model/Pulse         p2  {:creator_id (u/the-id u1), :dashboard_id (u/the-id d)}
                     :model/Pulse         p3  {:creator_id (u/the-id u1), :dashboard_id (u/the-id d)}
                     :model/PulseCard     _   {:pulse_id (u/the-id p1), :card_id (u/the-id c1)}
                     :model/PulseCard     _   {:pulse_id (u/the-id p2), :card_id (u/the-id c1)}
                     :model/PulseCard     _   {:pulse_id (u/the-id p3), :card_id (u/the-id c1)}]
        (do-with-dashboard-notifications
         (repeat 3 (dashboard-notification u1 d [(dashcard-payload dc1)]))
         (fn [_]
           (is (= {:num_pulses_per_user  {"6-10" 1}
                   :num_pulses_per_card  {"6-10" 1}
                   :num_cards_per_pulses {"1-5" 6}}
                  (select-keys (#'stats/pulse-metrics)
                               [:num_pulses_per_user :num_pulses_per_card :num_cards_per_pulses])))))))))

(deftest dashboard-subscription-filters-feature-test
  (let [enabled?   #(:enabled (m/find-first (comp #{:dashboard-subscription-filters} :name)
                                            (#'stats/snowplow-features-data)))
        parameters [{:id "p1", :name "Category", :slug "category", :type :category, :value ["Widget"]}]]
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/User          u1  {}
                     :model/Card          c1  {:creator_id (u/the-id u1)}
                     :model/Dashboard     d   {}
                     :model/DashboardCard dc1 {:dashboard_id (u/the-id d), :card_id (u/the-id c1)}]
        (testing "a legacy collection pulse with parameters doesn't enable it"
          (mt/with-temp [:model/Pulse _ {:creator_id (u/the-id u1), :parameters parameters}]
            (is (false? (enabled?)))))
        (testing "a dashboard notification with parameters enables it"
          (do-with-dashboard-notifications
           [(dashboard-notification u1 d [(dashcard-payload dc1)] :parameters parameters)]
           (fn [_]
             (is (true? (enabled?))))))))))

(deftest question-metrics-test
  (testing "Returns metrics for cards using a single sql query"
    (mt/with-empty-h2-app-db!
      (mt/with-temp [:model/User      u {}
                     :model/Dashboard d {:creator_id (u/the-id u)}
                     :model/Card      _ {}
                     :model/Card      _ {:query_type "native"}
                     :model/Card      _ {:query_type "gui"}
                     :model/Card      _ {:public_uuid (str (random-uuid))}
                     :model/Card      _ {:dashboard_id (u/the-id d)}
                     :model/Card      _ {:enable_embedding true}
                     :model/Card      _ {:enable_embedding true :public_uuid (str (random-uuid))
                                         :dataset_query    {:database (mt/id)
                                                            :type     :native
                                                            :native   {:query         "SELECT *"
                                                                       :template-tags {:param {:name "param" :display-name "Param" :type :number}}}}
                                         :embedding_params {:category_name "locked" :name_category "disabled"}}
                     :model/Card      _ {:enable_embedding true :public_uuid (str (random-uuid))
                                         :dataset_query    {:database (mt/id)
                                                            :type     :native
                                                            :native   {:query         "SELECT *"
                                                                       :template-tags {:param {:name "param" :display-name "Param" :type :text}}}}
                                         :embedding_params {:category_name "enabled" :name_category "enabled"}}]
        (testing "reported metrics for all app db types"
          (is (=? {:questions {:total                 8
                               :native                3
                               :gui                   1
                               :is_dashboard_question 1}
                   :public    {:total 3}
                   :embedded  {:total 3}}
                  (#'stats/question-metrics))))
        (when (contains? #{:mysql :postgres} (mdb/db-type))
          (testing "reports json column derived-metrics"
            (let [reported (#'stats/question-metrics)]
              (is (= 2 (get-in reported [:questions :with_params])))
              (is (= 2 (get-in reported [:public :with_params])))
              (is (= 2 (get-in reported [:embedded :with_params])))
              (is (= 1 (get-in reported [:embedded :with_enabled_params])))
              (is (= 1 (get-in reported [:embedded :with_locked_params])))
              (is (= 1 (get-in reported [:embedded :with_disabled_params]))))))))))

(deftest internal-content-metrics-test
  (testing "Internal content doesn't contribute to stats"
    (mt/with-sample-h2-app-db!
      (mbc/ensure-audit-db-installed!)
      (testing "sense check: internal content exists"
        (is (true? (t2/exists? :model/User)))
        (is (true? (t2/exists? :model/Database)))
        (is (true? (t2/exists? :model/Table)))
        (is (true? (t2/exists? :model/Field)))
        (is (true? (t2/exists? :model/Collection)))
        (is (true? (t2/exists? :model/Dashboard)))
        (is (true? (t2/exists? :model/Card))))
      (testing "All metrics should be empty"
        (is (= {:users {}}
               (#'stats/user-metrics)))
        (is (= {:databases {}, :dbms_versions {}}
               (#'stats/database-metrics)))
        (is (= {:tables 0, :num_per_database {}, :num_per_schema {}}
               (#'stats/table-metrics)))
        (is (= {:num_per_table {}, :fields 0}
               (#'stats/field-metrics)))
        (is (= {:collections 0, :cards_in_collections 0, :cards_not_in_collections 0, :num_cards_per_collection {}}
               (#'stats/collection-metrics)))
        (is (= {:questions {}, :public {}, :embedded {}}
               (#'stats/question-metrics)))
        (is (= {:dashboards         0
                :with_params        0
                :num_dashs_per_user {}
                :num_cards_per_dash {}
                :num_dashs_per_card {}
                :public             {}
                :embedded           {}}
               (#'stats/dashboard-metrics)))))))

(deftest activation-signals-test
  (mt/with-sample-h2-app-db!
    (testing "sufficient-users? correctly counts the number of users within three days of instance creation"
      (is (false? (@#'stats/sufficient-users? 1)))
      (mt/with-temp [:model/User _ {:date_joined
                                    (t/plus (t/offset-date-time) (t/days 4))}]
        (is (false? (@#'stats/sufficient-users? 1))))
      (mt/with-temp [:model/User _ {:date_joined (t/offset-date-time)}]
        (is (true? (@#'stats/sufficient-users? 1)))))
    (testing "sufficient-queries? correctly counts the number of queries"
      (is (false? (@#'stats/sufficient-queries? 1)))
      (mt/with-temp [:model/QueryExecution _ query-execution-defaults]
        (is (true? (@#'stats/sufficient-queries? 1)))))))

(deftest csv-upload-available-test
  (mt/with-sample-h2-app-db!
    (testing "csv-upload-available? currently detects upload availability based on the current MB version"
      (mt/with-temp [:model/Database _ {:engine :postgres}]
        (mt/with-dynamic-fn-redefs [config/current-major-version (constantly 46)
                                    config/current-minor-version (constantly 0)]
          (is (false? (@#'stats/csv-upload-available?))))
        (mt/with-dynamic-fn-redefs [config/current-major-version (constantly 47)
                                    config/current-minor-version (constantly 1)]
          (is (true? (@#'stats/csv-upload-available?))))))
    (mt/with-temp [:model/Database _ {:engine :redshift}]
      (mt/with-dynamic-fn-redefs [config/current-major-version (constantly 49)
                                  config/current-minor-version (constantly 5)]
        (is (false? (@#'stats/csv-upload-available?))))
      (mt/with-dynamic-fn-redefs [config/current-major-version (constantly 49)
                                  config/current-minor-version (constantly 6)]
        (is (true? (@#'stats/csv-upload-available?))))))
  ;; If we can't detect the MB version, return nil
  (mt/with-dynamic-fn-redefs [config/current-major-version (constantly nil)
                              config/current-minor-version (constantly nil)]
    (is (false? (@#'stats/csv-upload-available?)))))

(deftest starburst-legacy-test
  (testing "starburst with impersonation"
    (mt/with-temp [(t2/table-name :model/Database) _ {:engine "starburst"
                                                      :name "starburst-legacy-test"
                                                      :created_at (t/instant)
                                                      :updated_at (t/instant)
                                                      :details (json/encode {:impersonation true})}]
      (is (= {:name :starburst-legacy-impersonation,
              :available true,
              :enabled true}
             (m/find-first (fn [{key-name :name}]
                             (= key-name :starburst-legacy-impersonation))
                           (#'stats/snowplow-features-data))))))
  (testing "starburst without impersonation"
    (is (= {:name :starburst-legacy-impersonation,
            :available true,
            :enabled false}
           (m/find-first (fn [{key-name :name}]
                           (= key-name :starburst-legacy-impersonation))
                         (#'stats/snowplow-features-data))))
    (mt/with-temp [(t2/table-name :model/Database) _ {:engine "starburst"
                                                      :name "starburst-legacy-test"
                                                      :created_at (t/instant)
                                                      :updated_at (t/instant)
                                                      :details (json/encode {:impersonation false})}]
      (is (= {:name :starburst-legacy-impersonation,
              :available true,
              :enabled false}
             (m/find-first (fn [{key-name :name}]
                             (= key-name :starburst-legacy-impersonation))
                           (#'stats/snowplow-features-data)))))
    (mt/with-temp [(t2/table-name :model/Database) _ {:engine "starburst"
                                                      :name "starburst-legacy-test"
                                                      :created_at (t/instant)
                                                      :updated_at (t/instant)
                                                      :details "{}"}]
      (is (= {:name :starburst-legacy-impersonation,
              :available true,
              :enabled false}
             (m/find-first (fn [{key-name :name}]
                             (= key-name :starburst-legacy-impersonation))
                           (#'stats/snowplow-features-data)))))))

(deftest deployment-model-test
  (testing "deployment model correctly reports cloud/docker/jar"
    (mt/with-dynamic-fn-redefs [premium-features.settings/is-hosted? (constantly true)]
      (is (= "cloud" (@#'stats/deployment-model))))
    ;; Lets just mock io/file to always return an existing (temp) file, to validate that we're doing a filesystem check
    ;; to determine whether we're in a Docker container
    (mt/with-temp-file [mock-file]
      (spit mock-file "Temp file!")
      (mt/with-dynamic-fn-redefs [premium-features.settings/is-hosted? (constantly false)
                                  io/file                              (constantly (java.io.File. mock-file))]
        (is (= "docker" (@#'stats/deployment-model)))))
    (mt/with-dynamic-fn-redefs [premium-features.settings/is-hosted? (constantly false)
                                stats/in-docker?                     (constantly false)]
      (is (= "jar" (@#'stats/deployment-model))))))

(deftest no-features-enabled-but-not-available-test
  (testing "Ensure that a feature cannot be reported as enabled if it is not also available"
    ;; Clear premium features so (most of) the features are considered unavailable
    (mt/with-premium-features #{}
      ;; Temporarily create an official collection so that the stats code detects at least one feature as "enabled"
      (mt/with-temp [:model/Collection {} {:name "Temp Official Collection" :authority_level "official"}]
        (let [features (@#'stats/snowplow-features)
              enabled-not-available (filter
                                     (fn [feature]
                                       (and (get feature "enabled")
                                            (not (get feature "available"))))
                                     features)]
          ;; No features should be considered enabled which are not also considered available
          (is (= [] enabled-not-available)))))))

(def ^:private excluded-features
  "Set of features intentionally excluded from the daily stats ping. If you add a new feature, either add it to the stats ping
  or to this set, so that [[every-feature-is-accounted-for-test]] passes."
  #{:audit-app ;; tracked under :mb-analytics
    :change-log
    :collection-cleanup
    :content-diagnostics
    :data-apps
    :data-complexity-score
    :development-mode
    :library
    :library-retrieval
    :embedding
    :embedding-sdk
    :embedding-simple
    :embedding-hub
    :enhancements
    :etl-connections
    :etl-connections-pg
    :offer-metabase-ai-managed
    :query-reference-validation
    :metabase-ai-managed
    :metabot-v3
    :cloud-custom-smtp
    :session-management
    :session-timeout-config
    :sso-oidc
    :admin-security-center})

(deftest every-feature-is-accounted-for-test
  (testing "Is every premium feature either tracked under the :features key, or intentionally excluded?"
    (let [included-features     (->> (concat (@#'stats/snowplow-features-data) (@#'stats/ee-snowplow-features-data))
                                     (map :name))
          included-features-set (set included-features)
          all-features      @@#'premium-features.settings/premium-features]
      ;; make sure features are not missing
      (is (empty? (set/difference all-features included-features-set excluded-features)))
      ;; make sure features are not duplicated
      (is (= (count included-features) (count included-features-set))))))

(deftest snowplow-grouped-metric-info-test
  (testing "query_executions"
    (let [{:keys [query_executions query_executions_24h]} (#'stats/->snowplow-grouped-metric-info)]
      (doseq [k (keys query_executions)]
        (testing (str "> key " k)
          (is (contains? query_executions_24h k))
          (is (not (< (get query_executions k)
                      (get query_executions_24h k)))
              "There are never more query executions in the 24h version than all-of-time."))))))

(deftest snowplow-anonymous-usage-stats-test
  (testing "the stats ping sends every metric it collects"
    (let [{:strs [metrics]} (#'stats/snowplow-anonymous-usage-stats (legacy-anonymous-usage-stats))]
      (is (empty? (set/difference (set (map name (keys (#'stats/->snowplow-metric-info))))
                                  (set (map #(get % "name") metrics))))))))

(deftest snowplow-setting-tests
  (testing "snowplow formated settings"
    (let [instance-stats (#'stats/instance-settings)
          snowplow-settings (#'stats/snowplow-settings instance-stats)]
      (testing "matches expected schema"
        (is (malli= [:map
                     [:is_embedding_app_origin_sdk_set :boolean]
                     [:is_embedding_app_origin_interactive_set :boolean]
                     [:application_name [:enum "default" "changed"]]
                     [:help_link [:enum "hidden" "custom" "metabase"]]
                     [:logo [:enum "default" "changed"]]
                     [:favicon [:enum "default" "changed"]]
                     [:loading_message [:enum "default" "changed"]]
                     [:show_metabot_greeting :boolean]
                     [:show_login_page_illustration [:enum "default" "changed" "none"]]
                     [:show_landing_page_illustration [:enum "default" "changed" "none"]]
                     [:show_no_data_illustration [:enum "default" "changed" "none"]]
                     [:show_no_object_illustration [:enum "default" "changed" "none"]]
                     [:ui_color [:enum "default" "changed"]]
                     [:chart_colors [:enum "default" "changed"]]
                     [:show_mb_links :boolean]
                     [:font :string]
                     [:samesite :string]
                     [:site_locale :string]
                     [:report_timezone :string]
                     [:start_of_week :string]]
                    (zipmap (map (comp keyword :key) snowplow-settings) (map :value snowplow-settings)))))
      (testing "is_embedding_app_origin_sdk_set"
        (is (= false (get-in snowplow-settings [0 :value]))))
      (testing "stringifies help link"
        (is (= "metabase" (get-in snowplow-settings [3 :value]))))
      (testing "converts boolean changed? to string"
        (is (= "default" (get-in snowplow-settings [4 :value])))))))

(deftest document-metrics-test
  (mt/with-empty-h2-app-db!
    (testing "with no documents"
      (is (=? {:documents {}}
              (#'stats/document-metrics))))
    (testing "with documents"
      (mt/with-temp [:model/Document _ {}
                     :model/Document _ {:archived true}]
        (is (=? {:documents {:total 2
                             :archived 1}}
                (#'stats/document-metrics)))))))

(deftest library-stats-test
  (mt/with-empty-h2-app-db!
    (testing "with no library collections"
      (is (= {:library_data 0
              :library_metrics 0}
             (#'stats/library-stats))))
    (testing "with library collections and data"
      (mt/with-temp [:model/User       {user-id :id}         {:email      "test@example.com"
                                                              :first_name "Test"
                                                              :last_name  "User"}
                     :model/Database   {db-id :id}           {:name   "Test DB"
                                                              :engine :h2}
                     :model/Collection {library-id :id}      {:name     "Library"
                                                              :type     "library"
                                                              :location "/"}
                     :model/Collection {data-coll-id :id}    {:name     "Data"
                                                              :type     "library-data"
                                                              :location (format "/%d/" library-id)}
                     :model/Collection {metrics-coll-id :id} {:name     "Metrics"
                                                              :type     "library-metrics"
                                                              :location (format "/%d/" library-id)}
                     :model/Collection {sub-coll-id :id}     {:name     "Sub folder"
                                                              :location (format "/%d/%d/" library-id metrics-coll-id)}
                     ;; Published table in library-data collection
                     :model/Table      {table-id :id}        {:db_id  db-id
                                                              :name   "published_table"
                                                              :active true}
                     :model/TableUserSettings _              {:table_id      table-id
                                                              :is_published  true
                                                              :collection_id data-coll-id}
                     ;; Unpublished table (should not count)
                     :model/Table      _                     {:db_id  db-id
                                                              :name   "unpublished_table"
                                                              :active true}
                     ;; Metric in library-metrics collection
                     :model/Card       _                     {:name                   "Metric 1"
                                                              :type                   :metric
                                                              :collection_id          metrics-coll-id
                                                              :creator_id             user-id
                                                              :database_id            db-id
                                                              :dataset_query          {}
                                                              :display                :table
                                                              :visualization_settings {}}
                     ;; Metric in sub-collection of library-metrics (should count)
                     :model/Card       _                     {:name                   "Metric 2"
                                                              :type                   :metric
                                                              :collection_id          sub-coll-id
                                                              :creator_id             user-id
                                                              :database_id            db-id
                                                              :dataset_query          {}
                                                              :display                :table
                                                              :visualization_settings {}}
                     ;; Metric outside library (should not count)
                     :model/Card       _                     {:name                   "Metric 3"
                                                              :type                   :metric
                                                              :collection_id          nil
                                                              :creator_id             user-id
                                                              :database_id            db-id
                                                              :dataset_query          {}
                                                              :display                :table
                                                              :visualization_settings {}}]
        (is (= {:library_data 1
                :library_metrics 2}
               (#'stats/library-stats)))))))

(deftest transform-metrics-test
  (mt/with-empty-h2-app-db!
    (testing "with no transforms"
      (is (=? {:transforms 0 :transform_runs_last_24h 0}
              (#'stats/transform-metrics))))
    (testing "with transforms and recent runs"
      (mt/with-temp [:model/Transform transform {:target {:database (mt/id)
                                                          :type     "table"
                                                          :name     "test_table"}
                                                 :name "Test SQL transform"
                                                 :source {:type :query
                                                          :query (lib/native-query (mt/metadata-provider) "SELECT 1")}}
                     :model/TransformRun _ {:start_time (t/minus (t/offset-date-time) (t/hours 1))
                                            :transform_id (:id transform)}]
        (is (=? {:transforms 1 :transform_runs_last_24h 1}
                (#'stats/transform-metrics)))))
    (testing "with old transform runs"
      (mt/with-temp [:model/Transform transform {:target {:database (mt/id)
                                                          :type     "table"
                                                          :name     "test_table"}
                                                 :name "Test SQL transform"
                                                 :source {:type :query
                                                          :query (lib/native-query (mt/metadata-provider) "SELECT 1")}}
                     :model/TransformRun _ {:start_time (t/minus (t/offset-date-time) (t/hours 25))
                                            :transform_id (:id transform)}]
        (is (zero? (:transform_runs_last_24h (#'stats/transform-metrics))))))))
