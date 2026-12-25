(ns metabase-enterprise.metabot.doctor.redact-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.metabot.doctor.redact :as redact]))

(set! *warn-on-reflection* true)

(deftest ^:parallel redact-test
  (testing "redaction does not change the text yet, and nil becomes an empty string"
    (is (= "password=abc" (redact/redact "password=abc")))
    (is (= "" (redact/redact nil)))))
