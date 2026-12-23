(ns metabase.filters.ask-ai.logic
  "Parse the `logic` of the model's answer: how its filters combine, by index, with `and`, `or` and parentheses."
  (:require
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(mr/def ::tree
  "A filter index, or `[:and & trees]` or `[:or & trees]` with two or more trees."
  [:or
   :int
   [:cat [:enum :and :or] [:repeat {:min 2} [:schema [:ref ::tree]]]]])

(def ^:private max-logic-chars
  "Limit the length of a logic, in characters. The parser recurses once for each pair of parentheses, so a deeply nested
  logic would overflow the stack."
  200)

(defn- tokenize
  "The tokens of `logic`: a long for each filter index, and `:and`, `:or`, `:open`, `:close`. Nil when `logic` has
  anything else."
  [logic]
  (let [token (fn [word]
                (cond
                  (re-matches #"\d+" word) (parse-long word)
                  (= "and" word)           :and
                  (= "or" word)            :or
                  (= "(" word)             :open
                  (= ")" word)             :close))
        words (re-seq #"\d+|[a-z]+|\S" (u/lower-case-en logic))
        result (map token words)]
    (when (every? some? result)
      result)))

;;; The grammar, with `and` binding stronger than `or`:
;;;
;;;   or-expr  := and-expr ("or" and-expr)*
;;;   and-expr := operand ("and" operand)*
;;;   operand  := index | "(" or-expr ")"
;;;
;;; Each rule takes the tokens and returns `[tree tokens-left]`, or nil when the tokens don't start with that rule.
;;;
;;; TODO (Bartosz 2026-12-17) -- consider an instaparse grammar (`instaparse.core/parser`, already a dependency) in
;;; place of `tokenize` and the rule functions: the grammar above would then be the parser itself, in about half the
;;; lines.

(declare ^:private or-expr)

(defn- operand
  [[token & more]]
  (cond
    (int? token)    [token more]
    (= :open token) (when-let [[tree [close & more]] (or-expr more)]
                      (when (= :close close)
                        [tree more]))))

(defn- joined
  "`[tree tokens-left]` for one or more `part`s at the start of `tokens`, joined by `op`. A part that is itself joined
  by `op` gives its children instead, so `(0 or 1) or 2` is one `or` of three."
  [op part tokens]
  (loop [parsed (part tokens)
         trees  []]
    (when-let [[tree more] parsed]
      (let [trees (if (and (vector? tree) (= op (first tree)))
                    (into trees (rest tree))
                    (conj trees tree))]
        (if (= op (first more))
          (recur (part (rest more)) trees)
          [(if (= 1 (count trees)) (first trees) (into [op] trees)) more])))))

(defn- and-expr [tokens] (joined :and operand tokens))

(defn- or-expr [tokens] (joined :or and-expr tokens))

(defn- indexes
  [tree]
  (if (int? tree)
    [tree]
    (mapcat indexes (rest tree))))

(mu/defn parse :- [:maybe ::tree]
  "The tree of `logic` for an answer with `filter-count` filters: a filter index, or `[:and & trees]` or
  `[:or & trees]` with two or more trees, none of them joined by the same operator. `and` binds stronger than `or`, and
  the words are read with case ignored. Nil when `logic` is not an expression of filter indexes, `and`, `or` and
  parentheses, when it does not use each index from 0 to `filter-count` - 1 exactly once, or when it is longer than
  200 characters."
  [logic        :- :string
   filter-count :- :int]
  (when-let [[tree more] (when (<= (count logic) max-logic-chars)
                           (some-> logic tokenize or-expr))]
    (when (and (empty? more)
               (= (range filter-count) (sort (indexes tree))))
      tree)))
