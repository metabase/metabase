(ns metabase.test.data.datasets-test
  (:require
   [clojure.test :refer [deftest is]]
   [metabase.test :as mt]))

(deftest test-driver-requires-keyword-test
  (is (thrown? AssertionError
               (mt/test-driver #{:h2}
                 :unreachable))))
