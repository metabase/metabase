(ns metabase.test.data-test
  (:require
   [clojure.test :refer :all]
   [metabase.test.data :as data]))

(deftest ^:parallel validate-selector-features-test
  (testing "driver features and unqualified keywords pass"
    (is (nil? (data/validate-selector-features [:nested-queries :metadata/key-constraints :not-a-feature]))))
  (testing "a test-only feature that some `database-supports?` method mentions passes"
    (is (nil? (data/validate-selector-features [:test/time-type]))))
  (testing "a test-only feature that no method mentions would select no driver, so it throws"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"No driver/database-supports\? method mentions the test-only feature :metabase.test.data-test/no-such-feature"
         (data/validate-selector-features [:nested-queries ::no-such-feature])))))
