(ns metabase.audit-app.settings-test
  (:require
   [clojure.test :refer :all]
   [metabase.audit-app.settings :as audit.settings]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]))

(deftest audit-max-retention-days-test
  (mt/with-temp-env-var-value! [mb-audit-max-retention-days nil]
    (is (= 720 (audit.settings/audit-max-retention-days))))
  (mt/with-temp-env-var-value! [mb-audit-max-retention-days 0]
    (is (= ##Inf (audit.settings/audit-max-retention-days))))
  (mt/with-temp-env-var-value! [mb-audit-max-retention-days 100]
    (is (= 100 (audit.settings/audit-max-retention-days))))
  ;; Acceptable values have a lower bound of 30
  (mt/with-temp-env-var-value! [mb-audit-max-retention-days 1]
    (is (= 30 (audit.settings/audit-max-retention-days))))
  (is (thrown-with-msg?
       java.lang.UnsupportedOperationException
       #"You cannot set audit-max-retention-days"
       (setting/set! :audit-max-retention-days 30))))

(deftest analytics-dev-mode-is-set-only-by-environment-variable-test
  (testing "an admin cannot turn on analytics dev mode through the API"
    (let [response (mt/user-http-request-full-response :crowberto :put "setting/analytics-dev-mode" {:value true})]
      (is (not= 204 (:status response)))
      (is (false? (audit.settings/analytics-dev-mode)))))
  (testing "it cannot be set in code either"
    (is (thrown-with-msg?
         java.lang.UnsupportedOperationException
         #"You cannot set analytics-dev-mode"
         (setting/set! :analytics-dev-mode true))))
  (testing "its environment variable turns it on"
    (mt/with-temp-env-var-value! [mb-analytics-dev-mode "true"]
      (is (true? (audit.settings/analytics-dev-mode))))))
