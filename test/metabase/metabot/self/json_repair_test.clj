(ns metabase.metabot.self.json-repair-test
  (:require
   [clojure.test :refer [are deftest is testing]]
   [metabase.metabot.self.json-repair :as json-repair]))

(deftest ^:parallel add-missing-bracket-test
  (testing "the one closing bracket that a wrong closing bracket shows is missing is added before it"
    (are [text repaired] (= repaired (json-repair/add-missing-bracket text))
      "{\"a\": [1, 2}"                          "{\"a\": [1, 2]}"
      "[{\"a\": 1]"                             "[{\"a\": 1}]"
      "{\"q\": {\"s\": [{\"b\": [[1]]]}, \"c\": 1}" "{\"q\": {\"s\": [{\"b\": [[1]]}]}, \"c\": 1}"))
  (testing "brackets and quotes inside strings do not count"
    (is (= "{\"a\": [\"]}\\\"[\"]}"
           (json-repair/add-missing-bracket "{\"a\": [\"]}\\\"[\"}")))))

(deftest ^:parallel add-missing-bracket-leaves-other-text-test
  (are [text] (nil? (json-repair/add-missing-bracket text))
    ;; balanced
    "{\"a\": [1, 2]}"
    ""
    ;; cut off, as by the output token limit
    "{\"a\": [1, 2"
    "{\"a\": [1, 2]"
    "{\"a\": [1}, \"b\": \"unfinis"
    "{\"a\": [1}, \"b\": {"
    ;; more than one bracket is missing
    "{\"a\": [[1, 2}"
    "{\"a\": [1}, \"b\": [2}}"
    ;; one bracket too many
    "{\"a\": 1}}"
    "{\"a\": [1]]}"))
