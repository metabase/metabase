(ns metabase.filters.ask-ai.logic-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.filters.ask-ai.logic :as ask-ai.logic]))

(deftest ^:parallel parse-test
  (doseq [[logic filter-count expected] [["0"                          1 0]
                                         ["0 or 1"                     2 [:or 0 1]]
                                         ["0 and (1 or 2)"             3 [:and 0 [:or 1 2]]]
                                         ["(0 and 1) or (2 and 3)"     4 [:or [:and 0 1] [:and 2 3]]]
                                         ["0 or 1 and (2 or 3) and 4"  5 [:or 0 [:and 1 [:or 2 3] 4]]]
                                         ["((0))"                      1 0]
                                         ["1 OR 0"                     2 [:or 1 0]]
                                         ["0and1"                      2 [:and 0 1]]]]
    (testing logic
      (is (= expected (ask-ai.logic/parse logic filter-count))))))

(deftest ^:parallel and-binds-stronger-than-or-test
  (is (= [:or 0 [:and 1 2]] (ask-ai.logic/parse "0 or 1 and 2" 3)))
  (is (= [:or [:and 0 1] 2] (ask-ai.logic/parse "0 and 1 or 2" 3))))

(deftest ^:parallel same-operator-groups-are-flattened-test
  (testing "the filter bar shows one group for a chain of one operator"
    (is (= [:or 0 1 2] (ask-ai.logic/parse "(0 or 1) or 2" 3)))
    (is (= [:and 0 1 2] (ask-ai.logic/parse "0 and (1 and 2)" 3)))))

(deftest ^:parallel invalid-logic-test
  (doseq [[description logic filter-count] [["an index left out"        "0 or 1"               3]
                                            ["an index used twice"      "0 or 0"               1]
                                            ["an index too large"       "0 or 2"               2]
                                            ["an unknown word"          "not 0"                1]
                                            ["an unknown operator"      "0 xor 1"              2]
                                            ["an unclosed parenthesis"  "(0 or 1"              2]
                                            ["an unopened parenthesis"  "0 or 1)"              2]
                                            ["empty parentheses"        "0 and ()"             1]
                                            ["an operator with no side" "0 and"                1]
                                            ["indexes with no operator" "0 1"                  2]
                                            ["an index too long"        "99999999999999999999" 1]
                                            ["nothing"                  ""                     0]
                                            ["more than 200 characters" (str/join " or " (range 50)) 50]
                                            ["5000 nested parentheses"  (str (str/join (repeat 5000 "("))
                                                                             "0"
                                                                             (str/join (repeat 5000 ")")))
                                             1]]]
    (testing description
      (is (nil? (ask-ai.logic/parse logic filter-count))))))

(deftest ^:parallel length-limit-test
  (testing "a logic of up to 200 characters parses"
    (let [logic (str/join " or " (range 35))]
      (is (= 196 (count logic)))
      (is (= (into [:or] (range 35)) (ask-ai.logic/parse logic 35))))))
