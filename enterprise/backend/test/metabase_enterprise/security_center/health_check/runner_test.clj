(ns metabase-enterprise.security-center.health-check.runner-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.security-center.health-check.checks :as health-checks]
   [metabase-enterprise.security-center.health-check.runner :as runner]
   [metabase-enterprise.security-center.health-check.util :as health-check.util]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.security-center.schema :as security-center.schema]
   [metabase.test :as mt]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn- fake-check
  "A registry entry for the tests, with `overrides` on top. Passes with one item unless told otherwise."
  [& {:as overrides}]
  (merge {:id                :https-redirect
          :severity          :medium
          :title             (deferred-tru "Requests are redirected to HTTPS")
          :description       (deferred-tru "Plain HTTP exposes sessions.")
          :remediation       (deferred-tru "Turn on the redirect in Admin settings.")
          :docs-page         "configuring-metabase/settings"
          :requires-restart? false
          :applicable?       (constantly true)
          :run               (constantly [{:status :pass, :message "Redirect to HTTPS is on"}])}
         overrides))

(deftest ^:parallel status-of-test
  (testing "any item fails → fail"
    (is (= :fail (runner/status-of [{:status :pass} {:status :unknown} {:status :fail}]))))
  (testing "else any item unknown → unknown"
    (is (= :unknown (runner/status-of [{:status :pass} {:status :unknown}]))))
  (testing "else pass"
    (is (= :pass (runner/status-of [{:status :pass} {:status :pass}])))))

(deftest ^:parallel applicable-test
  (is (true? (runner/applicable? (fake-check :applicable? (constantly true)))))
  (is (false? (runner/applicable? (fake-check :applicable? (constantly false)))))
  (testing "a throw counts as applicable, and is logged"
    (mt/with-log-messages-for-level [messages [metabase-enterprise.security-center.health-check.runner :error]]
      (is (true? (runner/applicable? (fake-check :applicable? #(throw (ex-info "boom" {}))))))
      (is (=? [{:level :error, :message #"Health check https-redirect could not tell whether it applies"}]
              (messages))))))

(deftest ^:parallel run-check-test
  (testing "the response is a HealthCheck, with the texts as strings"
    (let [response (runner/run-check (fake-check))]
      (is (mr/validate ::security-center.schema/health-check response))
      (is (=? {:id               :https-redirect
               :severity         :medium
               :title            "Requests are redirected to HTTPS"
               :description      "Plain HTTP exposes sessions."
               :remediation      "Turn on the redirect in Admin settings."
               :docs             {:page "configuring-metabase/settings"}
               :requires_restart false
               :status           :pass
               :checked_at       java.time.OffsetDateTime
               :items            [{:status :pass, :message "Redirect to HTTPS is on"}]}
              response))
      (is (not (contains? (:docs response) :anchor)))))
  (testing "the docs anchor is returned when the entry has one"
    (is (= {:page "configuring-metabase/environment-variables", :anchor "mb_session_secret_key"}
           (:docs (runner/run-check (fake-check :docs-page   "configuring-metabase/environment-variables"
                                                :docs-anchor "mb_session_secret_key"))))))
  (testing "the status follows the items"
    (is (= :fail (:status (runner/run-check (fake-check :run (constantly [{:status :pass} {:status :fail}]))))))
    (is (= :unknown (:status (runner/run-check (fake-check :run (constantly [{:status :unknown}])))))))
  (testing "a check that throws comes back as unknown with the error's message, and is logged"
    (mt/with-log-messages-for-level [messages [metabase-enterprise.security-center.health-check.runner :error]]
      (let [response (runner/run-check (fake-check :run #(throw (ex-info "the setting is unreadable" {}))))]
        (is (mr/validate ::security-center.schema/health-check response))
        (is (= :unknown (:status response)))
        (is (= [{:status :unknown, :message "Couldn't run this check. Check the server logs for the underlying error."}]
               (:items response))))
      (is (=? [{:level :error, :message "Health check https-redirect failed"}]
              (messages)))))
  (testing "a check that returns no items comes back as unknown"
    (let [response (runner/run-check (fake-check :run (constantly [])))]
      (is (= :unknown (:status response)))
      (is (=? [{:status :unknown, :message string?}] (:items response)))))
  (testing "a check that returns an item outside the schema comes back as unknown"
    (let [response (runner/run-check (fake-check :run (constantly [{:status :error}])))]
      (is (= :unknown (:status response)))
      (is (mr/validate ::security-center.schema/health-check response)))))

;;; Background checks

(defn- background-check
  "A background check for the tests. `refresh` returns the result to store; `:run` turns the stored result into one
  item, or reports that nothing is stored yet."
  [refresh & {:as overrides}]
  (fake-check (merge {:id      :supported-version
                      :refresh refresh
                      :run     #(if-let [{:keys [status message]} (health-check.util/stored-result :supported-version)]
                                  [{:status (keyword status), :message message}]
                                  [{:status :unknown, :message "Not checked yet"}])}
                     overrides)))

(defn- writable-refresh
  "A refresh that counts its calls in `calls` and finds a writable database."
  [calls]
  (fn []
    (swap! calls inc)
    {:status :fail, :message "The connection user can write"}))

(deftest refresh-and-run-checks-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (let [calls (atom 0)]
        (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh calls))
                                            :https-redirect    (fake-check)}]
          (testing "before the first refresh, the background check has no stored result"
            (is (=? [{:id :https-redirect}
                     {:id :supported-version, :status :unknown, :items [{:message "Not checked yet"}]}]
                    (runner/run-checks)))
            (is (true? (runner/background-check-without-result?))))
          (testing "refreshes the background check, then runs every check"
            (is (=? [{:id :https-redirect, :status :pass}
                     {:id :supported-version, :status :fail, :items [{:message "The connection user can write"}]}]
                    (runner/refresh-and-run-checks)))
            (is (= 1 @calls))
            (is (false? (runner/background-check-without-result?))))
          (testing "a run without a refresh reads the stored result, with the time of the refresh"
            (let [stored-at (t/offset-date-time (get-in (settings/security-center-health-check-results)
                                                        [:supported-version :checked_at]))
                  [_ check] (runner/run-checks)]
              (is (=? {:status :fail, :items [{:message "The connection user can write"}]} check))
              (is (t/= stored-at (:checked_at check)))
              (is (= 1 @calls) "GET-style runs do not refresh"))))))))

(deftest refresh-that-throws-keeps-the-stored-result-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh (atom 0)))}]
        (runner/refresh-and-run-checks))
      (with-redefs [health-checks/checks {:supported-version
                                          (background-check #(throw (ex-info "the database is gone" {})))}]
        (is (=? [{:status :fail, :items [{:message "The connection user can write"}]}]
                (runner/refresh-and-run-checks)))))))

(deftest refresh-that-times-out-keeps-the-stored-result-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh (atom 0)))}]
        (runner/refresh-and-run-checks))
      (with-redefs [runner/refresh-timeout-ms 100
                    health-checks/checks             {:supported-version
                                                      (background-check #(do (Thread/sleep 5000)
                                                                             {:status :pass, :message "Read-only"}))}]
        (is (=? [{:status :fail, :items [{:message "The connection user can write"}]}]
                (runner/refresh-and-run-checks)))))))

(deftest refresh-skips-a-check-that-does-not-apply-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (let [calls (atom 0)]
        (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh calls)
                                                                                 :applicable? (constantly false))}]
          (is (= [] (runner/refresh-and-run-checks)))
          (is (zero? @calls))
          (is (false? (runner/background-check-without-result?))
              "a background check that does not apply needs no result"))))))

(deftest refresh-keeps-the-results-of-other-checks-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results {:https-redirect {:result     {:n 1}
                                                                                              :checked_at "2026-11-01T00:00:00Z"}}]
      (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh (atom 0)))}]
        (runner/refresh-and-run-checks)
        (is (= {:n 1} (health-check.util/stored-result :https-redirect)))
        (is (= {:status "fail", :message "The connection user can write"}
               (health-check.util/stored-result :supported-version))
            "the stored result is read back from JSON: keywords that are values come back as strings")))))

(deftest refreshing-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results              nil
                                       security-center-health-check-refresh-started-at nil]
      (let [during (atom nil)]
        (with-redefs [health-checks/checks {:supported-version
                                            (background-check
                                             (fn []
                                               (reset! during {:refreshing? (runner/refreshing?)
                                                               :started-at  (settings/security-center-health-check-refresh-started-at)})
                                               ((writable-refresh (atom 0)))))}]
          (is (false? (runner/refreshing?)))
          (runner/refresh-and-run-checks)
          (testing "while the refresh runs, it is refreshing and its start time is stored"
            (is (=? {:refreshing? true, :started-at some?} @during)))
          (testing "the end of the refresh clears its start time"
            (is (nil? (settings/security-center-health-check-refresh-started-at)))
            (is (false? (runner/refreshing?)))))))))

(deftest refreshing-elsewhere-test
  (mt/with-premium-features #{:admin-security-center}
    (testing "a start time stored by another node counts as refreshing"
      (mt/with-temporary-setting-values [security-center-health-check-refresh-started-at (t/offset-date-time)]
        (is (true? (runner/refreshing?)))))
    (testing "a start time older than an hour is a refresh that never ended, not a running one"
      (mt/with-temporary-setting-values [security-center-health-check-refresh-started-at (t/minus (t/offset-date-time) (t/hours 2))]
        (is (false? (runner/refreshing?)))))))

(defn- lock-timeout
  "Throws what the cluster lock throws when another process holds `lock-name` past the timeout."
  [lock-name]
  (fn [_opts _thunk]
    (throw (ex-info (str "Failed to obtain cluster lock: " lock-name) {:lock-names [lock-name]}))))

;; On H2 the cluster lock waits for the lock instead of timing out, so these tests replace the lock to show what
;; another process that holds it does.
(deftest refresh-lock-held-elsewhere-test
  (mt/with-premium-features #{:admin-security-center}
    (mt/with-temporary-setting-values [security-center-health-check-results nil]
      (let [calls (atom 0)]
        (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh calls))}]
          (runner/refresh-and-run-checks)
          (testing "when another process holds the refresh lock, the checks run on the stored result without a refresh"
            (mt/with-dynamic-fn-redefs [cluster-lock/do-with-detached-cluster-lock
                                        (lock-timeout "metabase-enterprise.security-center.health-check.runner/refresh-lock")]
              (is (=? [{:status :fail, :items [{:message "The connection user can write"}]}]
                      (runner/refresh-and-run-checks)))
              (is (= 1 @calls))))
          (testing "a timeout on another lock propagates"
            (mt/with-dynamic-fn-redefs [cluster-lock/do-with-detached-cluster-lock (lock-timeout "metabase/other-lock")]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"metabase/other-lock"
                                    (runner/refresh-and-run-checks)))
              (is (= 1 @calls)))))))))

(deftest refresh-skips-a-recent-refresh-test
  (mt/with-premium-features #{:admin-security-center}
    (let [calls (atom 0)]
      (with-redefs [health-checks/checks {:supported-version (background-check (writable-refresh calls))}]
        (mt/with-temporary-setting-values [security-center-health-check-results nil]
          (testing "without a stored result, the refresh runs"
            (runner/refresh-and-run-checks {:skip-if-refreshed-within (t/minutes 5)})
            (is (= 1 @calls)))
          (testing "a stored result newer than the duration skips the refresh"
            (is (=? [{:status :fail, :items [{:message "The connection user can write"}]}]
                    (runner/refresh-and-run-checks {:skip-if-refreshed-within (t/minutes 5)})))
            (is (= 1 @calls)))
          (testing "without the option, a recent result does not skip the refresh"
            (runner/refresh-and-run-checks)
            (is (= 2 @calls))))
        (mt/with-temporary-setting-values [security-center-health-check-results
                                           {:supported-version {:result     {:status "pass", :message "Read-only"}
                                                                :checked_at "2026-01-01T00:00:00Z"}}]
          (testing "a stored result older than the duration does not skip the refresh"
            (is (=? [{:status :fail}]
                    (runner/refresh-and-run-checks {:skip-if-refreshed-within (t/minutes 5)})))
            (is (= 3 @calls))))
        (testing "the duration must be a java.time.Duration"
          (is (thrown? clojure.lang.ExceptionInfo
                       (runner/refresh-and-run-checks {:skip-if-refreshed-within 300}))))))))
