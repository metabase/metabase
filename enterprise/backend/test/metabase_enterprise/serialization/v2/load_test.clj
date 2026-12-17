(ns metabase-enterprise.serialization.v2.load-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.serialization.v2.load :as serdes.load]
   [metabase.settings.core :as setting]
   [metabase.test :as mt]))

(deftest load-settings-skips-retired-settings-test
  (testing "an export from an older version still loads when it holds a setting this version retired"
    ;; A blank env var, so a site name set in the environment cannot refuse the write this test checks.
    (mt/with-temp-env-var-value! [mb-site-name ""]
      (mt/with-temporary-setting-values [site-name "Before"]
        (is (setting/retired? "deprecated-agent-api-enabled?"))
        (is (= []
               (#'serdes.load/load-settings! [{:key "deprecated-agent-api-enabled?", :value nil}
                                              {:key "agent-api-enabled?", :value "true"}
                                              {:key "site-name", :value "After"}]
                                             false)))
        (is (= "After" (setting/get :site-name)))))))
