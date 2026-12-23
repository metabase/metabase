(ns metabase.filters.ask-ai.columns-test
  (:require
   [clojure.test :refer :all]
   [metabase.filters.ask-ai.columns :as ask-ai.columns]))

;;; These tests pin the copy of the filter Bar's operator rules. When one fails after a change to the Bar, change
;;; both sides together.

(deftest ^:parallel operators-per-kind-test
  (testing "the operators that the filter Bar offers for each kind of column"
    (is (= {:string     #{"=" "!=" "contains" "does-not-contain" "starts-with" "ends-with" "is-empty" "not-empty"}
            :number     #{"=" "!=" ">" ">=" "<" "<=" "between" "is-null" "not-null"}
            :coordinate #{"=" "!=" ">" ">=" "<" "<=" "between"}
            :boolean    #{"true" "false" "is-null" "not-null"}
            :default    #{"is-null" "not-null"}}
           @#'ask-ai.columns/kind-operators))))

(deftest ^:parallel value-kind-test
  (testing "the number of values that each operator of the filter Bar takes"
    (is (= {"="                :multi
            "!="               :multi
            "contains"         :single
            "does-not-contain" :single
            "starts-with"      :single
            "ends-with"        :single
            ">"                :single
            ">="               :single
            "<"                :single
            "<="               :single
            "between"          :range
            "true"             :none
            "false"            :none
            "is-empty"         :none
            "not-empty"        :none
            "is-null"          :none
            "not-null"         :none}
           (into {} (map (juxt identity ask-ai.columns/value-kind)) @#'ask-ai.columns/operator-order)))))

(deftest ^:parallel every-operator-has-a-place-in-the-prompt-test
  (is (= (reduce into #{} (vals @#'ask-ai.columns/kind-operators))
         (set @#'ask-ai.columns/operator-order))))
