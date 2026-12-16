(ns metabase-enterprise.security-center.task.sync-advisories-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.security-center.fetch :as fetch]
   [metabase-enterprise.security-center.matching :as matching]
   [metabase-enterprise.security-center.metrics :as metrics]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase-enterprise.security-center.task.sync-advisories :as sync-advisories]
   [metabase.config.core :as config]
   [metabase.premium-features.core :as premium-features]
   [metabase.task.core :as task]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defmacro ^:private with-sync-settings-restored
  "Run `body`, restoring the settings that `sync-and-evaluate!` writes afterwards."
  [& body]
  `(mt/with-temporary-setting-values [~'security-center-last-synced-at         nil
                                      ~'security-center-last-sync-attempted-at nil
                                      ~'security-center-last-sync-error        nil
                                      ~'security-center-last-evaluated-version nil
                                      ~'security-center-fetched-engine-version nil]
     ~@body))

(deftest sync-and-evaluate-test
  (testing "skips when disabled"
    (let [called (atom [])]
      (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly false)
                                  fetch/sync-advisories!                    #(swap! called conj :fetch)
                                  matching/evaluate-all-advisories!         #(swap! called conj :evaluate)]
        (#'sync-advisories/sync-and-evaluate!)
        (is (empty? @called)))))
  (testing "runs fetch then evaluate"
    (let [called (atom [])]
      (mt/with-premium-features #{:admin-security-center}
        (with-sync-settings-restored
          (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                      fetch/sync-advisories!                    #(swap! called conj :fetch)
                                      matching/evaluate-all-advisories!         #(swap! called conj :evaluate)]
            (#'sync-advisories/sync-and-evaluate!)
            (is (= [:fetch :evaluate] @called)))))))
  (testing "evaluate still runs when fetch throws"
    (let [called (atom [])]
      (mt/with-premium-features #{:admin-security-center}
        (with-sync-settings-restored
          (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                      fetch/sync-advisories!                    #(throw (Exception. "fetch failed"))
                                      matching/evaluate-all-advisories!         #(swap! called conj :evaluate)]
            (#'sync-advisories/sync-and-evaluate!)
            (is (= [:evaluate] @called))))))))

(deftest sync-and-evaluate-last-synced-at-test
  (testing "security-center-last-synced-at is bumped only when fetch/sync-advisories! succeeds"
    (mt/with-premium-features #{:admin-security-center}
      (with-sync-settings-restored
        (testing "successful fetch updates the setting"
          (mt/with-temporary-setting-values [security-center-last-synced-at nil]
            (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                        fetch/sync-advisories!                    (constantly nil)
                                        matching/evaluate-all-advisories!         (constantly nil)]
              (#'sync-advisories/sync-and-evaluate!)
              (is (some? (settings/security-center-last-synced-at))
                  "fetch succeeded, so last-synced-at should be set"))))
        (testing "failed fetch leaves the setting untouched"
          ;; If a previous sync succeeded the setting holds that older timestamp;
          ;; a subsequent failed fetch must not overwrite it (otherwise the
          ;; freshness gauge tracks 'last attempt' rather than 'last success'
          ;; and alerts on stale advisories would never fire).
          (let [previous #t "2026-01-01T00:00:00Z"]
            (mt/with-temporary-setting-values [security-center-last-synced-at previous]
              (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                          fetch/sync-advisories!                    #(throw (Exception. "HM unreachable"))
                                          matching/evaluate-all-advisories!         (constantly nil)]
                (#'sync-advisories/sync-and-evaluate!)
                (is (= previous (settings/security-center-last-synced-at))
                    "fetch failed, so last-synced-at must not be advanced")))))
        (testing "failed fetch on a never-synced instance keeps the setting nil"
          (mt/with-temporary-setting-values [security-center-last-synced-at nil]
            (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                        fetch/sync-advisories!                    #(throw (Exception. "HM unreachable"))
                                        matching/evaluate-all-advisories!         (constantly nil)]
              (#'sync-advisories/sync-and-evaluate!)
              (is (nil? (settings/security-center-last-synced-at))))))))))

(deftest sync-and-evaluate-last-sync-attempt-test
  (mt/with-premium-features #{:admin-security-center}
    (with-sync-settings-restored
      (testing "failed fetch bumps last-sync-attempted-at and records the error"
        (let [previous #t "2026-01-01T00:00:00Z"]
          (mt/with-temporary-setting-values [security-center-last-synced-at         previous
                                             security-center-last-sync-attempted-at previous
                                             security-center-last-sync-error        nil]
            (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                        fetch/sync-advisories!                    #(throw (ex-info "Advisory fetch failed with status 502" {}))
                                        matching/evaluate-all-advisories!         (constantly nil)]
              (#'sync-advisories/sync-and-evaluate!)
              (is (= previous (settings/security-center-last-synced-at)))
              (is (not= previous (settings/security-center-last-sync-attempted-at)))
              (is (= "Advisory fetch failed with status 502" (settings/security-center-last-sync-error)))))))
      (testing "successful fetch clears the error and sets both timestamps to the same value"
        (mt/with-temporary-setting-values [security-center-last-synced-at         nil
                                           security-center-last-sync-attempted-at nil
                                           security-center-last-sync-error        "Advisory fetch failed with status 502"]
          (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                      fetch/sync-advisories!                    (constantly nil)
                                      matching/evaluate-all-advisories!         (constantly nil)]
            (#'sync-advisories/sync-and-evaluate!)
            (is (some? (settings/security-center-last-sync-attempted-at)))
            (is (= (settings/security-center-last-synced-at)
                   (settings/security-center-last-sync-attempted-at)))
            (is (nil? (settings/security-center-last-sync-error)))))))))

(deftest sync-and-evaluate-e2e-test
  (testing "full flow: sync-and-evaluate! runs matching queries and updates match_status"
    (with-redefs [config/mb-version-info {:tag "v1.55.0"}]
      (mt/with-premium-features #{:admin-security-center}
        (mt/test-helpers-set-global-values!
          (with-sync-settings-restored
            (mt/with-temp [:model/SecurityAdvisory advisory
                           {:advisory_id       "SC-E2E-001"
                            :severity          "critical"
                            :title             "E2E test advisory"
                            :description       "Tests the full sync-and-evaluate flow"
                            :remediation       "Upgrade"
                            :affected_versions [{:min "0.1.0" :fixed "1.999.0"}]
                            :matching_query    {:default {:select [[1 :one]]}}
                            ;; query returns rows unconditionally — tests the full evaluate flow
                            :match_status      "not_affected"
                            :published_at      #t "2026-03-24T00:00:00Z"
                            :updated_at        #t "2026-03-24T00:00:00Z"}]
              (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                          fetch/sync-advisories!                    (constantly nil)]
                (#'sync-advisories/sync-and-evaluate!)
                (let [updated (t2/select-one :model/SecurityAdvisory :id (:id advisory))]
                  (is (= :active (:match_status updated)))
                  (is (some? (:last_evaluated_at updated))))))))))))

(defn- run-init!
  "Run the job's `task/init!` on version `tag` with the scheduler stubbed out, and return what it ran at startup."
  [tag]
  (let [ran (atom #{})]
    (with-redefs [config/mb-version-info {:tag tag}]
      (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled? (constantly true)
                                  task/schedule-task!                       (constantly nil)
                                  task/trigger-now!                         (fn [_] (swap! ran conj :sync))
                                  matching/evaluate-all-advisories!         #(swap! ran conj :evaluate)
                                  metrics/refresh-metrics!                  (constantly nil)]
        (task/init! ::sync-advisories/SyncAdvisories)))
    @ran))

(deftest init-reevaluates-when-version-changed-test
  (mt/with-premium-features #{:admin-security-center}
    (testing "never synced: syncs at startup"
      (mt/with-temporary-setting-values [security-center-last-synced-at nil]
        (is (= #{:sync} (run-init! "v1.64.4")))))
    (testing "the advisories were last fetched for another matching engine: syncs at startup"
      (doseq [engine-version [nil (dec matching/engine-version)]]
        (mt/with-temporary-setting-values [security-center-last-synced-at          #t "2026-01-01T00:00:00Z"
                                           security-center-last-evaluated-version "v1.64.4"
                                           security-center-fetched-engine-version engine-version]
          (is (= #{:sync} (run-init! "v1.64.4"))))))
    (testing "advisories were last evaluated on another version: re-evaluates on this node, without a sync"
      (mt/with-temporary-setting-values [security-center-last-synced-at          #t "2026-01-01T00:00:00Z"
                                         security-center-last-evaluated-version "v1.64.3"
                                         security-center-fetched-engine-version matching/engine-version]
        (is (= #{:evaluate} (run-init! "v1.64.4")))
        (is (= "v1.64.4" (settings/security-center-last-evaluated-version)))))
    (testing "advisories were last evaluated on this version: waits for the schedule"
      (mt/with-temporary-setting-values [security-center-last-synced-at          #t "2026-01-01T00:00:00Z"
                                         security-center-last-evaluated-version "v1.64.4"
                                         security-center-fetched-engine-version matching/engine-version]
        (is (= #{} (run-init! "v1.64.4")))))
    (testing "a build without a version tag: neither re-evaluates nor clears the stored version"
      (mt/with-temporary-setting-values [security-center-last-synced-at          #t "2026-01-01T00:00:00Z"
                                         security-center-last-evaluated-version "v1.64.4"
                                         security-center-fetched-engine-version matching/engine-version]
        (is (= #{} (run-init! nil)))
        (is (= "v1.64.4" (settings/security-center-last-evaluated-version)))))))

(defn- sync-and-evaluate-on!
  "Run [[sync-advisories/sync-and-evaluate!]] on version `tag`, with fetch, evaluation, notifications and metrics stubbed."
  [tag]
  (with-redefs [config/mb-version-info {:tag tag}]
    (mt/with-dynamic-fn-redefs [premium-features/security-center-enabled?  (constantly true)
                                fetch/sync-advisories!                     (constantly nil)
                                matching/evaluate-all-advisories!          (constantly nil)
                                sync-advisories/send-repeat-notifications! (constantly nil)
                                metrics/refresh-metrics!                   (constantly nil)]
      (#'sync-advisories/sync-and-evaluate!))))

(deftest sync-and-evaluate-records-evaluated-version-test
  (mt/with-premium-features #{:admin-security-center}
    (with-sync-settings-restored
      (mt/with-temporary-setting-values [security-center-last-evaluated-version "v1.64.3"]
        (testing "records the running version"
          (sync-and-evaluate-on! "v1.64.4")
          (is (= "v1.64.4" (settings/security-center-last-evaluated-version))))
        (testing "a build without a version tag keeps the previous version"
          (sync-and-evaluate-on! nil)
          (is (= "v1.64.4" (settings/security-center-last-evaluated-version))))))))

(deftest sync-and-evaluate-records-fetched-engine-version-test
  (mt/with-premium-features #{:admin-security-center}
    (with-sync-settings-restored
      (mt/with-dynamic-fn-redefs [matching/evaluate-all-advisories!         (constantly nil)
                                  sync-advisories/send-repeat-notifications! (constantly nil)
                                  metrics/refresh-metrics!                   (constantly nil)]
        (mt/with-temporary-setting-values [security-center-fetched-engine-version (dec matching/engine-version)]
          (testing "a failed fetch keeps the previous engine, so the next sync fetches every advisory again"
            (mt/with-dynamic-fn-redefs [fetch/sync-advisories! #(throw (Exception. "HM unreachable"))]
              (#'sync-advisories/sync-and-evaluate!))
            (is (= (dec matching/engine-version) (settings/security-center-fetched-engine-version))))
          (testing "a successful fetch records the running engine"
            (mt/with-dynamic-fn-redefs [fetch/sync-advisories! (constantly nil)]
              (#'sync-advisories/sync-and-evaluate!))
            (is (= matching/engine-version (settings/security-center-fetched-engine-version)))))))))
