(ns metabase-enterprise.http-actions.limits-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-actions.test-util :refer [do-with-stopped-clock! move-clock! thrown with-limits]]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest tier-limits-test
  (doseq [[tier limit check!] [[:calls 120 limits/check-call!]
                               [:upstream 60 limits/charge-upstream!]]]
    (testing (str tier ": " limit " a minute per user")
      (with-limits {}
        (mt/with-test-user :rasta
          (dotimes [_ limit]
            (check!))
          (is (=? {:status-code 429 :error-code "too-many-requests" :retry-after pos-int?
                   :metabase.actions.audit/unrecorded? true}
                  (thrown check!))))
        (mt/with-test-user :lucky
          (check!))))))

(deftest hold-test
  (with-limits {}
    (do-with-stopped-clock!
     (fn [clock]
       (limits/hold! 1 5)
       (testing "the action is held back for the seconds its upstream asked"
         (is (=? {:status-code 429 :error-code "too-many-requests" :retry-after 5} (thrown #(limits/check-hold! 1))))
         (is (nil? (limits/check-hold! 2))))
       (testing "no seconds, no hold"
         (limits/hold! 2 0)
         (is (nil? (limits/check-hold! 2))))
       (testing "once the clock has moved past it the hold ends, and the next hold drops it"
         (move-clock! clock 5)
         (is (nil? (limits/check-hold! 1)))
         (limits/hold! 3 5)
         (is (= #{3} (set (keys (:holds @@#'limits/limits))))))))))
