(ns metabase.metabot.self.json-repair-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [are deftest is testing]]
   [metabase.metabot.self.json-repair :as json-repair]
   [metabase.test :as mt]
   [metabase.util.json :as json]))

(defn- call-text
  "The JSON text of tool arguments with a query whose one stage holds the text `clauses`."
  [clauses]
  (str "{\"query\": {\"stages\": [{" clauses "}]}, \"row_limit\": 5}"))

(def ^:private field-a "[\"field\", {}, [\"DB\", \"S\", \"T\", \"A\"]]")
(def ^:private field-b "[\"field\", {}, [\"DB\", \"S\", \"T\", \"B\"]]")
(def ^:private filter-a (str "[\"=\", {}, " field-a ", 1]"))
(def ^:private filter-b (str "[\"=\", {}, " field-b ", 2]"))

(defn- without-bracket-at
  "`text` without its closing bracket at the marker `^`, and `text` itself, both without the marker."
  [text]
  (let [i (str/index-of text "^")]
    [(str (subs text 0 i) (subs text (+ i 2))) (str (subs text 0 i) (subs text (inc i)))]))

(deftest ^:parallel add-missing-bracket-test
  (testing "the bracket is added when only one place for it leaves a query that can be right"
    (are [marked] (let [[text repaired] (without-bracket-at marked)]
                    (= repaired (json-repair/add-missing-bracket text)))
      ;; the `]` of a list of clauses, before the end of the stage
      (call-text (str "\"order-by\": [[\"desc\", {}, " field-a "]^]"))
      (call-text (str "\"breakout\": [" field-a ", " field-b "^]"))
      (call-text (str "\"filters\": [" filter-a "^]"))
      (call-text "\"aggregation\": [[\"count\", {}]^]")
      ;; before another key of the stage
      (call-text (str "\"order-by\": [[\"asc\", {}, " field-a "]^], \"limit\": 5"))
      ;; the `]` of a clause in the list
      (call-text (str "\"order-by\": [[\"desc\", {}, " field-a "^], [\"asc\", {}, " field-b "]]"))
      ;; a field given by a nested field or by a column name
      (call-text "\"order-by\": [[\"asc\", {}, [\"field\", {\"temporal-unit\": \"month\"}, [\"field\", {}, \"A\"]]]^]")
      ;; the `}` of the stage
      (str "{\"query\": {\"stages\": [{\"filters\": [" filter-a "]^}]}, \"chart\": {\"title\": \"T\"}}")
      ;; also when an object in the stage is closed
      (str "{\"query\": {\"stages\": [{\"expressions\": {\"x\": [\"+\", {}, " field-a ", 1]}, "
           "\"filters\": [" filter-a "]^}]}}")
      ;; the `}` of a join
      (call-text (str "\"joins\": [{\"alias\": \"J\", \"conditions\": [[\"=\", {}, " field-a ", " field-b "]]^}]"))))
  (testing "brackets and quotes inside strings do not count"
    (let [[text repaired] (without-bracket-at (call-text "\"filters\": [[\"=\", {}, [\"field\", {}, \"]}\\\"[\"], \"[\"]^]"))]
      (is (= repaired (json-repair/add-missing-bracket text))))))

(deftest ^:parallel add-missing-bracket-refuses-ambiguous-query-test
  (testing "a query that can have more than one meaning is left alone"
    (are [clauses] (nil? (json-repair/add-missing-bracket (call-text clauses)))
      ;; (A or B) and A, or A or B or A
      (str "\"filters\": [[\"or\", {}, " filter-a ", " filter-b ", " filter-a "]")
      (str "\"filters\": [[\"not\", {}, " filter-a "]")
      ;; two filters, or a filter in a filter
      (str "\"filters\": [[\"=\", {}, " field-a ", 1, " filter-b "]")
      (str "\"aggregation\": [[\"sum\", {}, " field-a "]")
      ;; the conditions of a join are not checked, so any other place for the bracket counts
      (str "\"joins\": [{\"conditions\": [[\"=\", {}, " field-a ", " field-b "]}]")))
  (testing "options that can also be the last item of a field are not taken for a second item of the clause around it"
    (is (nil? (json-repair/add-missing-bracket
               (call-text (str "\"filters\": [[\"=\", {}, [\"field\", {}, [\"DB\", \"S\", \"T\", \"A\"], {\"temporal-unit\": \"day\"}], "
                               field-b "]")))))))

(deftest ^:parallel add-missing-bracket-refuses-ambiguous-closing-brace-test
  (testing "without the `}` of `expressions`, the filters can also be in `expressions`, where the builder drops them"
    ;; The query builder accepts each of these filters.
    (are [filter-clause] (nil? (json-repair/add-missing-bracket
                                (call-text (str "\"expressions\": {\"x\": [\"+\", {}, " field-a ", 1], "
                                                "\"filters\": [" filter-clause "]"))))
      filter-a
      (str "[\"in\", {}, " field-a ", [1, 2]]")
      ;; no options
      (str "[\"=\", " field-a ", 1]")
      (str "[\">\", {}, [\"case\", {}, [[" filter-a ", 1]], 0], 0]"))))

(deftest ^:parallel add-missing-bracket-refuses-field-with-more-arguments-test
  (testing "the query builder ignores what follows the path of a field, so a value there can belong to the field"
    (are [clause] (nil? (json-repair/add-missing-bracket (call-text (str "\"filters\": [" clause "]"))))
      ;; `A = 1`, or `A is null or A = 1`
      "[\"=\", {}, [\"field\", {}, [\"DB\", \"S\", \"T\", \"A\"], null, 1]"
      "[\"=\", {}, [\"field\", {}, [\"DB\", \"S\", \"T\", \"A\"], 5, 1]")))

(deftest ^:parallel add-missing-bracket-to-compared-field-test
  (testing "the value after a field without its `]` is not part of the field, since a comparison needs two arguments"
    (are [op] (let [[text repaired] (without-bracket-at
                                     (call-text (str "\"filters\": [[\"" op "\", {}, "
                                                     "[\"field\", {}, [\"DB\", \"S\", \"T\", \"A\"]^], 1]]")))]
                (= repaired (json-repair/add-missing-bracket text)))
      "=" "!=" "<" "<=" ">" ">=" "in" "not-in")))

(deftest ^:parallel add-missing-bracket-after-nested-field-test
  (testing "the path of a field does not hold a list, so the `]` goes after the nested field"
    (let [[text repaired] (without-bracket-at
                           (call-text (str "\"breakout\": [[\"field\", {\"temporal-unit\": \"month\"}, " field-a "]^], "
                                           "\"order-by\": [[\"asc\", {}, [\"field\", {}, \"A\"]]]")))]
      (is (= repaired (json-repair/add-missing-bracket text))))))

(deftest ^:parallel add-missing-bracket-refuses-field-before-list-test
  (testing "a list after a field without its `]` can be the value of the comparison, so it is not left in the field"
    ;; The query builder accepts the query that each text means. It also accepts the one with the list in the field,
    ;; but it ignores the list there.
    (are [clauses] (nil? (json-repair/add-missing-bracket (call-text (str "\"filters\": [" clauses "]"))))
      ;; two filters, or `A = (B = 2)`
      (str "[\"in\", {}, [\"field\", {}, [\"DB\", \"S\", \"T\", \"A\"], [\"x\", \"y\"]], " filter-b)
      ;; a clause without options
      "[\"in\", {}, [\"field\", {}, [\"DB\", \"S\", \"T\", \"A\"], [\"now\"], \"2024-01-01\"]")))

(deftest ^:parallel add-missing-bracket-refuses-comparison-in-order-by-test
  (testing "the query builder accepts a comparison with one argument in `order-by`, so the value can be in the field"
    (is (nil? (json-repair/add-missing-bracket
               (call-text "\"order-by\": [[\"asc\", {}, [\"<\", {}, [\"field\", {}, [\"DB\", \"S\", \"T\", \"A\"], 1]]]"))))))

(deftest ^:parallel add-missing-bracket-stops-at-second-possible-query-test
  (testing "the number of texts that are decoded does not grow with the length of an ambiguous list"
    (let [decode       (mt/original-fn #'json/decode-document+kw)
          decode-count (fn [clauses]
                         (let [calls (atom 0)]
                           (mt/with-dynamic-fn-redefs [json/decode-document+kw (fn [s] (swap! calls inc) (decode s))]
                             (is (nil? (json-repair/add-missing-bracket (call-text clauses)))))
                           @calls))]
      (are [clauses-of] (= (decode-count (clauses-of 5)) (decode-count (clauses-of 50)))
        ;; the `]` of the field can go after its path or after each value
        #(str "\"filters\": [[\"=\", {}, [\"field\", {}, [\"DB\", \"S\", \"T\", \"A\"], " (str/join ", " (range %)) "]]")
        ;; the `]` of the `or` can go after each filter
        #(str "\"filters\": [[\"or\", {}, " (str/join ", " (repeat % filter-a)) "]")
        ;; the `}` of `expressions` can go after each expression
        #(str "\"expressions\": {" (str/join ", " (for [i (range %)] (str "\"x" i "\": " field-a))))))))

(deftest ^:parallel add-missing-bracket-leaves-other-text-test
  (are [text] (nil? (json-repair/add-missing-bracket text))
    ;; balanced
    (call-text (str "\"filters\": [" filter-a "]"))
    ""
    ;; cut off, as by the output token limit
    "{\"query\": {\"stages\": [{\"limit\": 1"
    "{\"query\": {\"stages\": [{\"limit\": 1}]}"
    "{\"query\": {\"stages\": [{\"limit\": 1]}, \"b\": \"unfinis"
    "{\"query\": {\"stages\": [{\"limit\": 1]}, \"b\": {"
    ;; the `}` of `query` is missing, and no wrong bracket shows it: `chart` can also belong in `query`
    "{\"query\": {\"stages\": [{\"source-table\": 1}], \"chart\": {\"title\": \"T\"}}"
    ;; more than one bracket is missing
    (call-text (str "\"filters\": [" (subs filter-a 0 (dec (count filter-a)))))
    ;; one bracket too many
    (str (call-text "\"limit\": 1") "}")
    ;; no notebook query
    "{\"ops\": [{\"card_ids\": [1, 2}]}"
    "{\"query\": \"orders\", \"ids\": [1, 2}"))
