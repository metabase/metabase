(ns metabase-enterprise.transforms-inspector.lens-output-test
  "Tests for lens card output validation and trigger flow."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.transforms-inspector.core]
   [metabase.transforms-inspector.core :as inspector.core.oss]))

(set! *warn-on-reflection* true)

(comment metabase-enterprise.transforms-inspector.core/keep-me)

(deftest trigger-evaluation-no-data-test
  (testing "triggers don't fire when card results have no data"
    (let [lens {:alert_triggers       [{:id "a1"
                                        :condition {:name :high-null-rate :card_id "step-1"}
                                        :severity :warning
                                        :message "test"}]
                :drill_lens_triggers  [{:lens_id "unmatched-rows"
                                        :condition {:name :has-unmatched-rows :card_id "step-1"}
                                        :params {:join_step 1}
                                        :reason "test"}]}
          card-results {"step-1" {"no_data" true}}
          eval-result (inspector.core.oss/evaluate-triggers lens card-results)]
      (is (empty? (:alerts eval-result)))
      (is (empty? (:drill_lenses eval-result))))))
