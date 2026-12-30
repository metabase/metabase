(ns dev.coverage-fixture
  "A function for [[dev.coverage-test]] to mutate, and two checks of it.
  The checks carry their tests in metadata, not as `deftest`s, and this namespace is not a test namespace, so test
  runners leave them to [[dev.coverage-test]]."
  (:require
   [clojure.test :refer [is]]))

(defn clamp-positive
  "Return `x` when it is positive, otherwise 0."
  [x]
  (if (pos? x) x 0))

(def ^{:test (fn [] (is (= 5 (clamp-positive 5))) (is (zero? (clamp-positive -3))))}
  green-check
  "Passes against the original [[clamp-positive]]."
  nil)

(def ^{:test (fn [] (is (= 1 (clamp-positive 0))))}
  red-check
  "Fails against the original [[clamp-positive]], which returns 0 for 0."
  nil)
