(ns metabase-enterprise.http-request.settings-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-request.settings :as http-request.settings]
   [metabase.settings.core :as setting]
   [metabase.startup.core :as startup]
   [metabase.test :as mt])
  (:import (clojure.lang ExceptionInfo)))

(deftest allowed-networks-default-test
  (mt/with-temp-env-var-value! [mb-http-request-allowed-networks nil]
    (is (= :external-only (http-request.settings/http-request-allowed-networks)))))

(deftest allowed-networks-env-test
  (testing "the environment names the policy"
    (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-all"]
      (is (= :allow-all (http-request.settings/http-request-allowed-networks)))))
  (testing "a stored value is ignored"
    (mt/with-temp-env-var-value! [mb-http-request-allowed-networks nil]
      (mt/with-temporary-raw-setting-values [http-request-allowed-networks "allow-all"]
        (is (= :external-only (http-request.settings/http-request-allowed-networks))))))
  (testing "nothing can write it"
    (is (thrown-with-msg? UnsupportedOperationException
                          #"read-only setting"
                          (setting/set! :http-request-allowed-networks :allow-all))))
  (testing "an unknown policy is refused, also at startup"
    (mt/with-temp-env-var-value! [mb-http-request-allowed-networks "allow-everything"]
      (is (thrown-with-msg? ExceptionInfo
                            #"Invalid MB_HTTP_REQUEST_ALLOWED_NETWORKS"
                            (startup/def-startup-validation! ::http-request.settings/http-request-allowed-networks))))))

(deftest identity-origins-validation-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temporary-setting-values [http-request-identity-allowed-origins []]
      (testing "defaults to empty"
        (is (= [] (http-request.settings/http-request-identity-allowed-origins))))
      (testing "origins with a scheme other than http or https are refused"
        (doseq [bad ["ftp://x" "crm.acme.com" "https://crm.acme.com/path" "https://"]]
          (is (thrown? ExceptionInfo (http-request.settings/http-request-identity-allowed-origins! [bad]))
              bad)))
      (testing "valid origins are kept"
        (http-request.settings/http-request-identity-allowed-origins! ["https://crm.acme.com" "http://localhost:3000"])
        (is (= ["https://crm.acme.com" "http://localhost:3000"]
               (http-request.settings/http-request-identity-allowed-origins)))))))

(deftest identity-origins-need-data-apps-test
  (mt/with-premium-features #{:data-apps}
    (mt/with-temporary-setting-values [http-request-identity-allowed-origins ["https://crm.acme.com"]]
      (mt/with-premium-features #{}
        (testing "without the data-apps feature it reads its default"
          (is (= [] (http-request.settings/http-request-identity-allowed-origins))))
        (testing "and a write is refused"
          (is (thrown-with-msg? ExceptionInfo
                                #"is not enabled because feature"
                                (http-request.settings/http-request-identity-allowed-origins! ["https://x.test"]))))))))
