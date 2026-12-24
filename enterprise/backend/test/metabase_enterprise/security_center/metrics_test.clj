(ns metabase-enterprise.security-center.metrics-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.security-center.health-check.checks :as health-checks]
   [metabase-enterprise.security-center.health-check.util :as health-check.util]
   [metabase-enterprise.security-center.metrics :as metrics]
   [metabase.analytics.core :as analytics.core]
   [metabase.config.core :as config]
   [metabase.initialization-status.core :as init-status]
   [metabase.premium-features.core :as premium-features]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.i18n :refer [deferred-tru]]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :test-users))

(defn- advisory
  [overrides]
  (merge {:title             "x"
          :description       "x"
          :remediation       "x"
          :affected_versions []
          :published_at      #t "2026-04-01T00:00:00Z"
          :updated_at        #t "2026-04-01T00:00:00Z"}
         overrides))

(deftest refresh-metrics!-vulnerable-advisories-test
  (testing "vulnerable-advisories gauge counts active+error advisories grouped by severity and acknowledgement"
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-prometheus-system! [_ system]
        (mt/with-temp [:model/SecurityAdvisory _ (advisory {:advisory_id  "SC-METRIC-CRIT-UNACK"
                                                            :severity     "critical"
                                                            :match_status "active"})
                       :model/SecurityAdvisory _ (advisory {:advisory_id     "SC-METRIC-CRIT-ACK"
                                                            :severity        "critical"
                                                            :match_status    "active"
                                                            :acknowledged_at #t "2026-04-02T00:00:00Z"
                                                            :acknowledged_by (mt/user->id :crowberto)})
                       ;; :error is treated as a vulnerability (matching query couldn't verify)
                       :model/SecurityAdvisory _ (advisory {:advisory_id  "SC-METRIC-HIGH-ERR"
                                                            :severity     "high"
                                                            :match_status "error"})
                       :model/SecurityAdvisory _ (advisory {:advisory_id  "SC-METRIC-MED-RESOLVED"
                                                            :severity     "medium"
                                                            :match_status "resolved"})
                       :model/SecurityAdvisory _ (advisory {:advisory_id  "SC-METRIC-LOW-NOT-AFFECTED"
                                                            :severity     "low"
                                                            :match_status "not_affected"})]
          (metrics/refresh-metrics!)
          (testing "critical: 1 unacked active"
            (is (= 1.0 (mt/metric-value system :metabase-security-center/vulnerable-advisories
                                        {:severity "critical" :acknowledged "false"}))))
          (testing "critical: 1 acked active"
            (is (= 1.0 (mt/metric-value system :metabase-security-center/vulnerable-advisories
                                        {:severity "critical" :acknowledged "true"}))))
          (testing "high: 1 unacked error"
            (is (= 1.0 (mt/metric-value system :metabase-security-center/vulnerable-advisories
                                        {:severity "high" :acknowledged "false"}))))
          (testing "high: 0 acked"
            (is (= 0.0 (mt/metric-value system :metabase-security-center/vulnerable-advisories
                                        {:severity "high" :acknowledged "true"}))))
          (testing "resolved/not_affected do not count as vulnerable"
            (is (= 0.0 (mt/metric-value system :metabase-security-center/vulnerable-advisories
                                        {:severity "medium" :acknowledged "false"})))
            (is (= 0.0 (mt/metric-value system :metabase-security-center/vulnerable-advisories
                                        {:severity "low" :acknowledged "false"})))))))))

(deftest refresh-metrics!-reads-status-for-running-version-test
  (testing "a stored active or error status outside the running version's ranges is not vulnerable (GDGT-3584)"
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-prometheus-system! [_ system]
        (let [ranges [{:min "1.52.0" :fixed "1.58.42"} {:min "1.59.0" :fixed "1.64.8"} {:min "1.65.0" :fixed "1.65.6"}]
              count-of (fn [severity] (mt/metric-value system :metabase-security-center/vulnerable-advisories
                                                       {:severity severity :acknowledged "false"}))]
          (mt/with-temp [:model/SecurityAdvisory _ (advisory {:advisory_id       "SC-3584-ACTIVE"
                                                              :severity          "critical"
                                                              :affected_versions ranges
                                                              :match_status      "active"})
                         :model/SecurityAdvisory _ (advisory {:advisory_id       "SC-3584-ERROR"
                                                              :severity          "high"
                                                              :affected_versions ranges
                                                              :match_status      "error"})]
            (with-redefs [config/mb-version-info {:tag "v1.65.8"}]
              (metrics/refresh-metrics!))
            (is (= [0.0 0.0] [(count-of "critical") (count-of "high")]))
            (testing "in range, both count"
              (with-redefs [config/mb-version-info {:tag "v1.65.5"}]
                (metrics/refresh-metrics!))
              (is (= [1.0 1.0] [(count-of "critical") (count-of "high")])))))))))

(deftest refresh-metrics!-clears-stale-counts-test
  (testing "set-gauge! is called for every (severity, acknowledged) pair so counts that drop to 0 are observable"
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-prometheus-system! [_ system]
        (mt/with-temp [:model/SecurityAdvisory _ (advisory {:advisory_id  "SC-METRIC-STALE"
                                                            :severity     "critical"
                                                            :match_status "active"})]
          (metrics/refresh-metrics!)
          (is (= 1.0 (mt/metric-value system :metabase-security-center/vulnerable-advisories
                                      {:severity "critical" :acknowledged "false"}))))
        ;; advisory is gone now (with-temp cleaned up) — refresh should set the gauge back to 0
        (metrics/refresh-metrics!)
        (is (= 0.0 (mt/metric-value system :metabase-security-center/vulnerable-advisories
                                    {:severity "critical" :acknowledged "false"})))))))

(deftest refresh-metrics!-last-sync-timestamp-test
  (testing "last-sync-timestamp-seconds gauge reflects the security-center-last-synced-at setting"
    (mt/with-premium-features #{:admin-security-center}
      (mt/with-prometheus-system! [_ system]
        (testing "no sync yet → gauge stays at 0 (initial value)"
          (mt/with-temporary-setting-values [security-center-last-synced-at nil]
            (metrics/refresh-metrics!)
            (is (= 0.0 (mt/metric-value system :metabase-security-center/last-sync-timestamp-seconds)))))
        (testing "after a sync → gauge is the unix epoch seconds of the setting"
          (let [ts (t/offset-date-time 2026 5 6 12 0 0 0 (t/zone-offset 0))]
            (mt/with-temporary-setting-values [security-center-last-synced-at ts]
              (metrics/refresh-metrics!)
              (is (= (double (.toEpochSecond ts))
                     (mt/metric-value system :metabase-security-center/last-sync-timestamp-seconds))))))))))

(deftest known-labels-test
  (testing "all 4×2 severity × acknowledged combinations are enumerated for initial-value seeding"
    (let [labels (set @#'metrics/vulnerable-advisory-labels)]
      (is (= 8 (count labels)))
      (doseq [severity ["critical" "high" "medium" "low"]
              ack      ["true" "false"]]
        (is (contains? labels {:severity severity :acknowledged ack}))))))

(deftest health-checks-known-labels-test
  (testing "every registered check has a label set per status, so the gauges start at 0"
    (let [labels (analytics.core/known-labels :metabase-security-center/health-checks)]
      (is (= (* 3 (count (health-checks/all-checks))) (count labels)))
      (is (contains? (set labels) {:check_id "https-redirect", :severity "medium", :status "pass"})))))

(def ^:private two-checks
  "A registry of two entries, enough for the gauge labels."
  {:https-redirect {:id :https-redirect, :severity :medium}
   :sso-login      {:id :sso-login, :severity :medium}})

(deftest set-health-check-gauges!-test
  (testing "the gauge is 1 for the status of each check and 0 for the other two"
    (with-redefs [health-checks/checks two-checks]
      (mt/with-prometheus-system! [_ system]
        (metrics/set-health-check-gauges! [{:id :https-redirect, :severity :medium, :status :fail}
                                           {:id :sso-login, :severity :medium, :status :pass}])
        (are [check-id status value] (= value (mt/metric-value system :metabase-security-center/health-checks
                                                               {:check_id check-id, :severity "medium", :status status}))
          "https-redirect" "fail"    1.0
          "https-redirect" "pass"    0.0
          "https-redirect" "unknown" 0.0
          "sso-login"      "pass"    1.0
          "sso-login"      "fail"    0.0)))))

(deftest set-health-check-gauges!-clears-a-check-that-did-not-run-test
  (testing "a registered check that is not in the run reads 0 on every status"
    (with-redefs [health-checks/checks two-checks]
      (mt/with-prometheus-system! [_ system]
        (metrics/set-health-check-gauges! [{:id :https-redirect, :severity :medium, :status :fail}
                                           {:id :sso-login, :severity :medium, :status :fail}])
        (metrics/set-health-check-gauges! [{:id :https-redirect, :severity :medium, :status :fail}])
        (are [check-id status value] (= value (mt/metric-value system :metabase-security-center/health-checks
                                                               {:check_id check-id, :severity "medium", :status status}))
          "https-redirect" "fail"    1.0
          "sso-login"      "pass"    0.0
          "sso-login"      "fail"    0.0
          "sso-login"      "unknown" 0.0)))))

(def ^:private two-background-checks
  "A registry of two background checks, enough for the last-run gauge."
  {:supported-version {:id :supported-version, :severity :high, :refresh (constantly {})}
   :https-redirect    {:id :https-redirect, :severity :medium, :refresh (constantly {})}})

(deftest set-health-checks-last-run!-test
  (mt/with-premium-features #{:admin-security-center}
    (with-redefs [health-checks/checks two-background-checks]
      (testing "sets nothing while no refresh has stored a result"
        (mt/with-temporary-setting-values [security-center-health-check-results nil]
          (mt/with-prometheus-system! [_ system]
            (metrics/set-health-checks-last-run!)
            (is (= 0.0 (mt/metric-value system :metabase-security-center/health-checks-last-run-timestamp-seconds))))))
      (testing "sets the time of the newest stored refresh"
        (mt/with-temporary-setting-values [security-center-health-check-results
                                           {:supported-version {:result {}, :checked_at "2026-11-06T10:00:00Z"}
                                            :https-redirect    {:result {}, :checked_at "2026-11-06T12:00:00Z"}}]
          (mt/with-prometheus-system! [_ system]
            (metrics/set-health-checks-last-run!)
            (is (= 1793966400.0
                   (mt/metric-value system :metabase-security-center/health-checks-last-run-timestamp-seconds)))))))))

(def ^:private stored-results
  {:supported-version {:result {:status "pass"}, :checked_at "2026-11-06T10:00:00Z"}})

(defn- background-check
  "A background check for the tests, whose refresh counts its calls in `refreshes`."
  [refreshes]
  {:id                :supported-version
   :severity          :high
   :title             (deferred-tru "Metabase version should be supported")
   :description       (deferred-tru "Versions past end of life get no security fixes.")
   :remediation       (deferred-tru "Upgrade to a supported version.")
   :docs-page         "installation-and-operation/upgrading-metabase"
   :requires-restart? false
   :applicable?       (constantly true)
   :refresh           #(do (swap! refreshes inc) {:status "pass"})
   :run               #(if-let [{:keys [status]} (health-check.util/stored-result :supported-version)]
                         [{:status (keyword status)}]
                         [{:status :unknown}])})

(defn- run-health-check-collector!
  [& {:keys [complete? enabled?]}]
  (mt/with-dynamic-fn-redefs [init-status/complete?                     (constantly complete?)
                              premium-features/security-center-enabled? (constantly enabled?)]
    ((:f (analytics.core/pull-collector ::metrics/health-check-gauges)))))

(deftest health-check-gauges-pull-collector-test
  (testing "runs at most once every 5 minutes"
    (is (= 300 (:min-interval-s (analytics.core/pull-collector ::metrics/health-check-gauges)))))
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results stored-results]
      (let [status-gauge   #(mt/metric-value % :metabase-security-center/health-checks
                                             {:check_id "supported-version", :severity "high", :status "pass"})
            last-run-gauge #(mt/metric-value % :metabase-security-center/health-checks-last-run-timestamp-seconds)]
        (testing "sets the status gauge and the last-run gauge from the stored result, and refreshes nothing"
          (let [refreshes (atom 0)]
            (with-redefs [health-checks/checks {:supported-version (background-check refreshes)}]
              (mt/with-prometheus-system! [_ system]
                (run-health-check-collector! :complete? true, :enabled? true)
                (is (= 1.0 (status-gauge system)))
                (is (= 1793959200.0 (last-run-gauge system)))
                (is (zero? @refreshes))))))
        (testing "sets nothing before the initialization is complete"
          (mt/with-prometheus-system! [_ system]
            (run-health-check-collector! :complete? false, :enabled? true)
            (is (= 0.0 (status-gauge system)))
            (is (= 0.0 (last-run-gauge system)))))
        (testing "sets nothing when Security Center is off"
          (mt/with-prometheus-system! [_ system]
            (run-health-check-collector! :complete? true, :enabled? false)
            (is (= 0.0 (status-gauge system)))
            (is (= 0.0 (last-run-gauge system)))))))))
