(ns metabase-enterprise.impersonation.channel-form-input-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.impersonation.util-test :as impersonation.util-test]
   [metabase.test :as mt]))

(deftest impersonated-users-dont-see-slack-channels-in-form-input-test
  (testing "GET /api/channel/form-input"
    (mt/with-premium-features #{:advanced-permissions}
      (mt/with-temporary-setting-values [slack-app-token nil]
        (testing "an impersonated user is not served the Slack channel type at all"
          (impersonation.util-test/with-impersonations! {:impersonations [{:db-id (mt/id) :attribute "KEY"}]
                                                         :attributes     {"KEY" "VAL"}}
            (is (not (contains? (:channels (mt/user-http-request :rasta :get 200 "channel/form-input"))
                                :slack)))))
        (testing "a user without an impersonation policy still is"
          (is (contains? (:channels (mt/user-http-request :rasta :get 200 "channel/form-input"))
                         :slack)))))))
