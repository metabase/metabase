(ns metabase.sql-parsing.sqlglot-java.mutate
  "One-edit mutants of a query, made on the Java port's parsed tree, for measuring how many planted bugs a data test
  catches. Each mutant edits one node of a copy of the tree, and is rendered with the same pretty printer as the
  original, so a diff of the two shows only the edit."
  (:require
   [clojure.string :as str]
   [metabase.sql-parsing.sqlglot-java.ast :as ast]
   [metabase.util :as u])
  (:import
   (com.metabase.sqlglot.expressions Expr)
   (org.apache.commons.text.diff CommandVisitor StringsComparator)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------------- diff -------------------------------------------------------

(defn- line-ops
  "The edit from the lines `a` to the lines `b`, as `[op line]` pairs in order, `op` `:keep`, `:delete` or `:insert`,
  each run of changes as its deletes, then its inserts."
  [a b]
  ;; StringsComparator diffs characters, so each distinct line stands as one character.
  (let [char-of (into {} (map-indexed (fn [i line] [line (char (+ 0x100 i))])) (distinct (concat a b)))
        encode  #(String. (char-array (map char-of %)))
        ops     (java.util.ArrayList.)]
    (.visit (.getScript (StringsComparator. (encode a) (encode b)))
            (reify CommandVisitor
              (visitKeepCommand [_ _] (.add ops :keep))
              (visitDeleteCommand [_ _] (.add ops :delete))
              (visitInsertCommand [_ _] (.add ops :insert))))
    (loop [[op & more] (seq ops), a a, b b, out [], deletes [], inserts []]
      (let [flush #(-> out (into deletes) (into inserts))]
        (case op
          nil     (flush)
          :keep   (recur more (rest a) (rest b) (conj (flush) [:keep (first a)]) [] [])
          :delete (recur more (rest a) b out (conj deletes [:delete (first a)]) inserts)
          :insert (recur more a (rest b) out deletes (conj inserts [:insert (first b)])))))))

(defn- hunk-header
  "The `@@ -start,count +start,count @@` line of the hunk of `ops`, whose first line follows `a-before` lines of the
  original and `b-before` lines of the mutant."
  [ops a-before b-before]
  (let [a-count (count (remove #(= :insert (first %)) ops))
        b-count (count (remove #(= :delete (first %)) ops))
        start   (fn [before n] (if (zero? n) before (inc before)))]
    (format "@@ -%d,%d +%d,%d @@" (start a-before a-count) a-count (start b-before b-count) b-count)))

(defn unified-diff
  "A unified diff of the text `original` against the text `mutant`, line by line, with one line of context, headed
  `--- original` and `+++ mutant`."
  [original mutant]
  (let [ops     (line-ops (str/split-lines original) (str/split-lines mutant))
        n       (count ops)
        ;; the number of lines of each side before each op
        a-befores (vec (reductions + 0 (map #(if (= :insert (first %)) 0 1) ops)))
        b-befores (vec (reductions + 0 (map #(if (= :delete (first %)) 0 1) ops)))
        changed (keep-indexed (fn [i [op]] (when (not= :keep op) i)) ops)
        ranges  (reduce (fn [ranges i]
                          (let [lo (max 0 (dec i)), hi (min (dec n) (inc i))
                                [plo phi] (peek ranges)]
                            (if (and phi (<= lo (inc phi)))
                              (conj (pop ranges) [plo hi])
                              (conj ranges [lo hi]))))
                        []
                        changed)]
    (str/join "\n"
              (into ["--- original" "+++ mutant"]
                    (mapcat (fn [[lo hi]]
                              (let [hunk (subvec ops lo (inc hi))]
                                (cons (hunk-header hunk (a-befores lo) (b-befores lo))
                                      (map (fn [[op line]] (str ({:keep " " :delete "-" :insert "+"} op) line))
                                           hunk)))))
                    ranges))))

;;; ----------------------------------------------------- operators -----------------------------------------------------

(defn- type-name
  "The port's expression type of `node`, e.g. `\"Select\"`."
  ^String [node]
  (.getSimpleName (class node)))

(defn- binary
  "A node of the expression type `new-type` over the operands of the binary node `node`."
  ^Expr [new-type node]
  (ast/create new-type {"this" (ast/this node) "expression" (ast/arg node "expression")}))

(def ^:private flips
  "For each operator that swaps a binary node for another type over the same operands, the type it swaps each type
  for."
  {"comparison-boundary" {"LT" "LTE", "LTE" "LT", "GT" "GTE", "GTE" "GT"}
   "comparison-flip"     {"EQ" "NEQ", "NEQ" "EQ"}
   "and-to-or"           {"And" "Or"}
   "or-to-and"           {"Or" "And"}
   "arithmetic-swap"     {"Add" "Sub", "Sub" "Add", "Mul" "Div", "Div" "Mul"}})

(defn- ancestors-of
  "The ancestors of `node`, nearest first."
  [node]
  (take-while some? (rest (iterate ast/parent node))))

(defn- condition-kind
  "Where the condition `node` sits: `:filter` under a `WHERE` or `HAVING`, `:join` under a join's `ON`, else nil."
  [node]
  (some (fn [ancestor]
          (case (type-name ancestor)
            ("Where" "Having") :filter
            "Join"             :join
            ("Select" "Union") ::none
            nil))
        (ancestors-of node)))

(defn- projection-name
  "The output name of the select-list item `projection`."
  [projection]
  (if (= "Alias" (type-name projection))
    (ast/node-alias projection)
    (ast/node-name projection)))

(defn- unaliased
  "The expression of the select-list item `projection`, without its alias."
  [projection]
  (if (= "Alias" (type-name projection)) (ast/this projection) projection))

(defn- drop-group-key!
  "Drop the key at `i` of `group`, a `GROUP BY` of a select, and read the select-list items that are that key as
  `MIN` of it under the same name, so the query stays valid and only its grain changes."
  [group i dialect]
  (let [keys   (ast/expressions group)
        key    (nth keys i)
        select (ast/parent group)
        key-sql (ast/sql key dialect)]
    (doseq [projection (ast/expressions select)
            :when (= key-sql (ast/sql (unaliased projection) dialect))]
      (ast/replace! projection (ast/create "Alias" {"this"  (ast/create "Min" {"this" (ast/copy key)})
                                                    "alias" (ast/to-identifier (projection-name projection))})))
    (if (= 1 (count keys))
      (ast/set-arg! select "group" nil)
      (ast/set-arg! group "expressions" (into [] (keep-indexed (fn [j k] (when (not= i j) k))) keys)))))

(defn- shifted-number
  "The number literal `node` plus one, keeping its scale."
  ^Expr [node]
  (ast/create "Literal" {"this" (str (.add (BigDecimal. ^String (ast/this node)) BigDecimal/ONE)) "is_string" false}))

(defn- number-literal?
  "Whether `node` is a number literal outside a `LIMIT`, an `OFFSET` and a type."
  [node]
  (and (= "Literal" (type-name node))
       (false? (ast/arg node "is_string"))
       (not (some #(#{"Limit" "Offset" "Fetch" "DataType"} (type-name %)) (ancestors-of node)))))

(defn- edits
  "The one-edit mutations of `node`, each `[operator edit!]`: `edit!` takes the node at the same position of a copy
  of the tree and edits that copy in place."
  [node dialect]
  (let [t (type-name node)]
    (concat
     (for [[operator types] flips
           :let  [new-type (types t)]
           :when new-type]
       [operator #(ast/replace! % (binary new-type %))])
     (when (= "And" t)
       (when-let [operator ({:filter "drop-conjunct" :join "widen-join"} (condition-kind node))]
         [[operator #(ast/replace! % (ast/this %))]
          [operator #(ast/replace! % (ast/arg % "expression"))]]))
     (case t
       "Not"      [["drop-not" #(ast/replace! % (ast/this %))]]
       ;; The port writes `x IS NOT NULL` as an `Is` with `negate`, not as a `Not` around it.
       "Is"       (when (= "Null" (type-name (ast/arg node "expression")))
                    [["is-null-flip" #(ast/set-arg! % "negate" (not (ast/arg % "negate")))]])
       "Where"    [["drop-where" #(ast/set-arg! (ast/parent %) "where" nil)]]
       "Coalesce" [["drop-coalesce" #(ast/replace! % (ast/this %))]]
       "Literal"  (when (number-literal? node)
                    [["shift-number" #(ast/replace! % (shifted-number %))]])
       "Join"     (when (and (ast/arg node "on") (not= "CROSS" (some-> (ast/arg node "kind") u/upper-case-en)))
                    (case (some-> (ast/arg node "side") u/upper-case-en)
                      "LEFT" [["join-type" #(-> % (ast/set-arg! "side" nil) (ast/set-arg! "kind" nil))]]
                      nil    [["join-type" #(-> % (ast/set-arg! "side" "LEFT") (ast/set-arg! "kind" nil))]]
                      nil))
       "Min"      [["aggregate-swap" #(ast/replace! % (ast/create "Max" {"this" (ast/this %)}))]]
       "Max"      [["aggregate-swap" #(ast/replace! % (ast/create "Min" {"this" (ast/this %)}))]]
       "Sum"      [["aggregate-swap" #(ast/replace! % (ast/create "Avg" {"this" (ast/this %)}))]]
       "Count"    (let [counted (ast/this node)]
                    (case (some-> counted type-name)
                      ("Star" nil) nil
                      "Distinct"   (when (= 1 (count (ast/expressions counted)))
                                     [["drop-distinct"
                                       #(ast/replace! % (ast/create "Count" {"this" (first (ast/expressions (ast/this %)))}))]])
                      [["aggregate-swap"
                        #(ast/replace! % (ast/create "Count" {"this" (ast/create "Distinct" {"expressions" [(ast/this %)]})}))]]))
       "Select"   (when (ast/arg node "distinct")
                    [["drop-distinct" #(ast/set-arg! % "distinct" nil)]])
       "Group"    (when (= "Select" (some-> (ast/parent node) type-name))
                    (for [[i key] (map-indexed vector (ast/expressions node))
                          :when (not= "Literal" (type-name key))]
                      ["drop-group-key" #(drop-group-key! % i dialect)]))
       "Union"    [["union-flip" #(ast/set-arg! % "distinct" (not (ast/arg % "distinct")))]]
       nil))))

;;; ----------------------------------------------------- mutants -----------------------------------------------------

(defn- preorder
  "The nodes of the tree `node` in pre-order."
  [node]
  (cons node (mapcat preorder (ast/iter-expressions node))))

(defn- ids
  "The id of each of `operators`, the operators of the edits of the node at `index` in order: `<operator>@<index>`,
  with `.<k>` when the operator edits the node in more than one way."
  [operators index]
  (let [counts (frequencies operators)]
    (first (reduce (fn [[out seen] operator]
                     (let [k (get seen operator 0)]
                       [(conj out (str operator "@" index (when (< 1 (counts operator)) (str "." k))))
                        (assoc seen operator (inc k))]))
                   [[] {}]
                   operators))))

(defn capped
  "At most `max-mutants` of `mutants`, taken round-robin across their `:operator`s, each operator's in order, and the
  operators in the order of their first mutant."
  [mutants max-mutants]
  (let [by-operator (group-by :operator mutants)
        queues      (map by-operator (distinct (map :operator mutants)))]
    (into []
          (take max-mutants)
          (mapcat (fn [i] (keep #(nth % i nil) queues))
                  (range (transduce (map count) max 0 queues))))))

(defn mutants
  "The one-edit mutants of `sql`, one statement in `dialect`: `:original`, `sql` rendered from its tree; `:total`, the
  number of mutants; and `:mutants`, at most `max-mutants` of them (see [[capped]]), each with `:id`, `:operator`,
  `:sql` and `:diff`, a [[unified-diff]] of `:original` against `:sql`. A mutant that renders as `:original` is left
  out. See [[metabase.sql-parsing.core/mutants]] for the operators and the ids."
  [dialect sql max-mutants]
  (let [statements (ast/nonempty-statements (ast/parse sql dialect))
        _          (when (not= 1 (count statements))
                     (throw (ast/python-error "ValueError"
                                              (str "mutants takes one statement, got " (count statements)))))
        tree       (first statements)
        original   (ast/pretty-sql tree dialect)
        all        (into []
                         (mapcat (fn [[index node]]
                                   (let [node-edits (edits node dialect)]
                                     (keep (fn [[id [operator edit!]]]
                                             (let [copy (ast/copy tree)]
                                               (edit! (nth (preorder copy) index))
                                               (let [mutated (ast/pretty-sql copy dialect)]
                                                 (when (not= original mutated)
                                                   {:id       id
                                                    :operator operator
                                                    :sql      mutated
                                                    :diff     (unified-diff original mutated)}))))
                                           (map vector (ids (map first node-edits) index) node-edits)))))
                         (map-indexed vector (preorder tree)))]
    {:original original
     :total    (count all)
     :mutants  (capped all max-mutants)}))
