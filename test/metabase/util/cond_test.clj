(ns metabase.util.cond-test
  (:require
   [clojure.test :refer :all]
   [clojure.walk :as walk]
   [metabase.util.cond :as u.cond]))

(deftest ^:parallel cond-test
  (testing "the first clause whose test is truthy wins"
    (is (= 2 (u.cond/cond false 1 true 2 true 3))))
  (testing ":let binds for the clauses after it"
    (is (= 2 (u.cond/cond
               false     1
               :let      [a 4, b (quot a 2)]
               (even? b) b
               :else     3))))
  (testing ":else is taken when nothing before it is"
    (is (= 3 (u.cond/cond false 1 nil 2 :else 3))))
  (testing "nothing matching gives nil"
    (is (nil? (u.cond/cond false 1 nil 2)))))

(deftest ^:parallel else-expands-to-its-body-test
  (testing ":else expands to its body rather than an `if` on a constant, which linters flag"
    (is (= '(if a 1 2)
           (walk/macroexpand-all '(metabase.util.cond/cond a 1 :else 2))))))
