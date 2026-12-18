(ns metabase.metabot.usage-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [metabase.llm.settings :as llm.settings]
   [metabase.llm.test-util :as llm.tu]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.usage :as metabot.usage]
   [metabase.premium-features.core :as premium-features]
   [metabase.test :as mt]))

(defn- token-status-with-managed-meter
  [meter]
  {:meters {:anthropic:claude-sonnet-4-6:tokens meter}})

(deftest managed-meter-test
  (testing "the managed meter is the one Harbormaster bills, whichever managed model is in use"
    (let [meter {:meter-value 1000 :meter-free-units 1000000 :is-locked false}]
      (is (= meter (metabot.usage/managed-meter (token-status-with-managed-meter meter))))))
  (testing "a meter named after another model is not the managed meter"
    (is (nil? (metabot.usage/managed-meter {:meters {:anthropic:claude-sonnet-5-5:tokens {:is-locked true}}}))))
  (testing "no meters"
    (is (nil? (metabot.usage/managed-meter {})))
    (is (nil? (metabot.usage/managed-meter nil)))))

(deftest managed-free-limit-reached-test
  (testing "a locked managed meter locks every managed model"
    (mt/with-dynamic-fn-redefs [premium-features/token-status
                                (constantly (token-status-with-managed-meter {:is-locked true}))]
      (doseq [model-ref ["metabase/anthropic/claude-sonnet-5-5"
                         "metabase/anthropic/claude-sonnet-4-6"]]
        (testing model-ref
          (is (true? (metabot.usage/managed-free-limit-reached? model-ref)))))
      (testing "but not a model on the instance's own provider"
        (is (false? (metabot.usage/managed-free-limit-reached? "anthropic/claude-sonnet-5-5"))))
      (testing "Metabot's own model, on the managed default"
        (mt/with-temporary-setting-values [llm.settings/llm-providers          llm.tu/default-connections
                                           metabot.settings/llm-metabot-provider "metabase/anthropic/claude-sonnet-5-5"]
          (is (true? (metabot.usage/managed-free-limit-reached?)))))))
  (testing "an unlocked managed meter does not lock"
    (mt/with-dynamic-fn-redefs [premium-features/token-status
                                (constantly (token-status-with-managed-meter {:is-locked false}))]
      (is (false? (metabot.usage/managed-free-limit-reached? "metabase/anthropic/claude-sonnet-5-5")))))
  (testing "no managed meter does not lock"
    (mt/with-dynamic-fn-redefs [premium-features/token-status (constantly {:meters {}})]
      (is (false? (metabot.usage/managed-free-limit-reached? "metabase/anthropic/claude-sonnet-5-5"))))))
