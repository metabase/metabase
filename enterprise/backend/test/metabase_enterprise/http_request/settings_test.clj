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
