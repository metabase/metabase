(ns metabase-enterprise.sandbox.channel-form-input-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.test :as met]
   [metabase.test :as mt]))

(deftest segmented-users-channel-form-input-test
  (testing "GET /api/channel/form-input"
    (testing (str "Non-segmented users are able to send notifications to any slack channel that the configured instance can "
                  "see. A segmented user should not be able to send messages to those channels. This tests that a "
                  "segmented user doesn't see any slack channels.")
      (met/with-gtaps! {:gtaps {:venues {}}}
        (mt/with-temporary-setting-values [slack-app-token nil]
          (is (= nil
                 (-> (mt/user-http-request :rasta :get 200 "channel/form-input")
                     (get-in [:channels :slack])))))))))
