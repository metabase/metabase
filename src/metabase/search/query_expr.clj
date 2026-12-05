(ns metabase.search.query-expr
  "A structured keyword query: `and`, `or` and `not` nodes over literal leaves, compiled per engine.

  A leaf is a single term (a string with no whitespace), `{\"op\": \"phrase\", \"text\": ...}` for words that must
  appear together and in order, or `{\"op\": \"prefix\", \"text\": ...}` for a term that may start a longer word.
  Leaves are always literal: `\"or\"` is the word or, never an operator.
  Each engine advertises the subset of operators it executes; see [[schema]]."
  (:require
   [clojure.string :as str]
   [metabase.funnysql.util :as funnysql.util]))

(set! *warn-on-reflection* true)

;; Depth 3 covers an `and` of `or` synonym groups with a `not` inside one of them. Deeper nesting is almost always a
;; query an agent could flatten, and a model that nests deeper has usually lost track of what it is asking for.
(def max-depth
  "The most levels of `and`/`or`/`not` on any path. Leaves don't add a level."
  3)

;; Sixteen leaves fit three concepts with five synonyms each. Every leaf becomes a predicate, and the in-place engine
;; builds one `LIKE` per term per searchable column, so this keeps a query well under a hundred of them.
(def max-leaves
  "The most leaves (terms, phrases and prefixes) in one query."
  16)

(def ^:private node-ops
  "The operators that take `args`, in the order a model is shown them."
  ["and" "or" "not"])

(def ^:private leaf-ops
  "The operators that wrap one leaf's `text`."
  ["phrase" "prefix"])

(def all-ops
  "Every operator a query can use. Engines advertise a subset."
  (into #{} cat [node-ops leaf-ops]))

(def ^:private term-pattern
  "A single term: no whitespace."
  #"^\S+$")

(def ^:private term
  [:re {:error/message (str "must be a single term with no spaces; combine terms with {\"op\": \"and\", ...} or "
                            "{\"op\": \"or\", ...}, or use {\"op\": \"phrase\", ...} for words that belong together")}
   term-pattern])

(defn- dispatch
  [x]
  (if (string? x) ::term (:op x)))

(defn- level-schema
  "The schema for a node with `level` operator levels left beneath it, using only `ops`."
  [ops level]
  (let [child   (when (pos? level) (level-schema ops (dec level)))
        branch  (fn [op min-args max-args]
                  [op [:map {:closed true}
                       [:op [:= op]]
                       [:args [:sequential (cond-> {:min min-args} max-args (assoc :max max-args)) child]]]])
        allowed (sort (if child ops (remove (set node-ops) ops)))]
    (into [:multi {:dispatch      dispatch
                   :error/message (str "must be a single term or a node whose `op` is one of: "
                                       (str/join ", " allowed)
                                       " (operators nest at most " max-depth " levels)")}
           [::term term]]
          (cond-> []
            (ops "phrase")          (conj ["phrase" [:map {:closed true}
                                                     [:op [:= "phrase"]]
                                                     [:text [:string {:min 1}]]]])
            (ops "prefix")          (conj ["prefix" [:map {:closed true}
                                                     [:op [:= "prefix"]]
                                                     [:text term]]])
            (and child (ops "and")) (conj (branch "and" 2 nil))
            (and child (ops "or"))  (conj (branch "or" 2 nil))
            (and child (ops "not")) (conj (branch "not" 1 1))))))

;; Malli's own rendering repeats the level below inside each of `and`, `or` and `not`, so it grows as 3^max-depth and
;; reached 32k characters for every operator. Here each level offers one node whose `op` is any of them, and only the
;; top level carries descriptions, so the size grows linearly. The arg counts per operator and the leaf limit are
;; stated in prose; validation against [[schema]] still enforces them. No `$ref`, since not every provider resolves it.
(defn- json-schema
  "The JSON Schema a model sees for a query that uses only `ops`."
  [ops]
  (let [nodes  (filterv ops node-ops)
        leaves (filterv ops leaf-ops)
        object (fn [props]
                 {:type                 "object"
                  :properties           props
                  :required             (vec (keys props))
                  :additionalProperties false})
        term   {:type "string", :pattern (str term-pattern)}
        text   {"phrase" {:type "string", :minLength 1}
                "prefix" term}
        level  (fn level [n]
                 {:anyOf (cond-> (into [term]
                                       (map #(object {"op" {:const %}, "text" (text %)}))
                                       leaves)
                           (and (pos? n) (seq nodes))
                           (conj (object {"op"   {:enum nodes}
                                          "args" {:type "array", :minItems 1, :items (level (dec n))}})))})]
    (assoc (level max-depth)
           :description
           (str/join
            " "
            (cond-> ["A term is a string with no spaces."]
              (ops "phrase") (conj (str "`{\"op\": \"phrase\", \"text\": \"gross margin\"}` matches words together, "
                                        "in order."))
              (ops "prefix") (conj (str "`{\"op\": \"prefix\", \"text\": \"cust\"}` matches a word that starts with "
                                        "the text."))
              (seq nodes)    (conj (str "A node is `{\"op\": ..., \"args\": [...]}` with op "
                                        (str/join ", " (map #(str "`" % "`") nodes)) "."
                                        (when (some #{"and" "or"} nodes) " `and` and `or` take two or more args.")
                                        (when (some #{"not"} nodes) " `not` takes exactly one.")
                                        " Nodes nest at most " max-depth " deep, over at most " max-leaves
                                        " leaves in all.")))))))

(def ^{:arglists '([ops])} schema
  "The malli schema for a query that uses only `ops` (a subset of [[all-ops]]), nested at most [[max-depth]] levels.
  The levels are written out rather than recursive. What a model sees is the smaller [[json-schema]]."
  (memoize (fn [ops]
             (let [ops (set ops)]
               (update (level-schema ops max-depth) 1 assoc :json-schema (json-schema ops))))))

(defn- leaf?
  [expr]
  (or (string? expr) (boolean (some #{(:op expr)} leaf-ops))))

(defn leaves
  "Every leaf in `expr`, in order."
  [expr]
  (if (leaf? expr)
    [expr]
    (mapcat leaves (:args expr))))

(defn leaf-text
  "The text a leaf matches."
  [leaf]
  (if (string? leaf) leaf (:text leaf)))

(defn map-leaf-text
  "`expr` with `f` applied to the text of every leaf.
  An engine that normalizes the text it indexes uses this to normalize a query's leaves the same way."
  [f expr]
  (cond
    (string? expr) (f expr)
    (leaf? expr)   (update expr :text f)
    :else          (update expr :args #(mapv (partial map-leaf-text f) %))))

(defn limit-error
  "An error message when `expr` has more than [[max-leaves]] leaves, else nil. The schema enforces depth."
  [expr]
  (let [n (count (leaves expr))]
    (when (> n max-leaves)
      (str "The query has " n " leaves; the most is " max-leaves ". "
           "Split it into separate searches, or drop some alternatives."))))

(defn- positive-leaves
  [expr]
  (cond
    (leaf? expr)         [expr]
    (= "not" (:op expr)) []
    :else                (mapcat positive-leaves (:args expr))))

(defn search-string
  "The texts of the leaves outside any `not`, joined with spaces.
  The in-place engine gets this and matches any of its words, which is what its `or`-only query means."
  [expr]
  (str/join " " (map leaf-text (positive-leaves expr))))

(defn name-scoring-texts
  "The texts the name scorers (exact match, name prefix) compare a result's name against.

  They take one string, so only simple shapes get them: a single leaf, or one `and` or `or` node whose args are all
  leaves. A flat `and` compares against its texts joined with spaces. A flat `or` compares against each alternative,
  and the best match counts, because a joined string would reward a name that is literally every alternative.
  Anything deeper gets no name boost: returns an empty vector."
  [expr]
  (cond
    (leaf? expr)
    [(leaf-text expr)]

    (and (contains? #{"and" "or"} (:op expr)) (every? leaf? (:args expr)))
    (if (= "or" (:op expr))
      (mapv leaf-text (:args expr))
      [(str/join " " (map leaf-text (:args expr)))])

    :else
    []))

(defn ->like-predicate
  "Compile `expr` to a HoneySQL predicate that finds each leaf's text, case-insensitively, in `column`.
  A term or phrase matches as a literal substring anywhere; a prefix only at the start of the text or after a space."
  [expr column]
  (let [like (fn [pattern] [:like [:lower column] pattern])
        go   (fn go [e]
               (cond
                 (= "prefix" (:op e)) [:or
                                       (like (funnysql.util/like-prefix (:text e)))
                                       (like (funnysql.util/like-substring (str " " (:text e))))]
                 (leaf? e)            (like (funnysql.util/like-substring (leaf-text e)))
                 (= "and" (:op e))    (into [:and] (map go) (:args e))
                 (= "or" (:op e))     (into [:or] (map go) (:args e))
                 (= "not" (:op e))    [:not (go (first (:args e)))]))]
    (go expr)))

(defn- prefix-tsquery-text
  "The `to_tsquery` text that matches `term` as the start of a word: the term as one quoted lexeme, marked `:*`."
  [term]
  ;; Inside a quoted lexeme, the tsquery parser reads a backslash as an escape and a doubled quote as a quote.
  (str "'" (-> term (str/replace "\\" "\\\\") (str/replace "'" "''")) "':*"))

(defn ->tsquery
  "Compile `expr` to a HoneySQL `tsquery` expression under the text-search configuration `lang`.
  The configuration name is a `regconfig`, not a value, so it goes in as a SQL literal rather than a parameter.
  Every leaf's text is a bound parameter.
  A prefix's text reaches `to_tsquery` quoted as one lexeme, so no operator in it takes effect."
  [expr lang]
  (let [lang    [:literal lang]
        combine (fn [f [q & qs]] (reduce (fn [a b] [f a b]) q qs))
        go      (fn go [e]
                  (cond
                    (string? e)          [:plainto_tsquery lang e]
                    (= "phrase" (:op e)) [:phraseto_tsquery lang (:text e)]
                    (= "prefix" (:op e)) [:to_tsquery lang (prefix-tsquery-text (:text e))]
                    (= "and" (:op e))    (combine :tsquery_and (map go (:args e)))
                    (= "or" (:op e))     (combine :tsquery_or (map go (:args e)))
                    (= "not" (:op e))    [:tsquery_not (go (first (:args e)))]))]
    (go expr)))
