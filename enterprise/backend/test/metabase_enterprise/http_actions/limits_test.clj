(ns metabase-enterprise.http-actions.limits-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-actions.test-util :refer [thrown with-limits]]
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
