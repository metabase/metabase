(ns metabase-enterprise.http-actions.limits-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.http-actions.limits :as limits]
   [metabase-enterprise.http-actions.test-util :refer [thrown]]
   [metabase.global-system.mutable-component :as mc]
   [metabase.test :as mt]))

(set! *warn-on-reflection* true)

(deftest calls-limit-test
  (testing "60 calls a minute per user"
    (mc/with-bindings {@#'limits/limits (limits/new-limits)}
      (mt/with-test-user :rasta
        (dotimes [_ 60]
          (limits/check-call!))
        (is (=? {:status-code 429 :error-code "too-many-requests" :retry-after pos-int?}
                (thrown limits/check-call!)))))))
