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

(defn- unaliased
  "The expression of the select-list item `projection`, without its alias."
  [projection]
  (if (= "Alias" (type-name projection)) (ast/this projection) projection))

(defn- key-projections
  "The select-list items of `select` that are the `GROUP BY` key `key`."
  [select key dialect]
  (let [key-sql (ast/sql key dialect)]
    (filter #(= key-sql (ast/sql (unaliased %) dialect)) (ast/expressions select))))

(defn- projection-identifier
  "The identifier that names the select-list item `projection`, a column or an alias, as written, with its quoting."
  ^Expr [projection]
  (ast/copy (if (= "Alias" (type-name projection))
              (ast/arg projection "alias")
              (ast/this projection))))

(defn- other-reads?
  "Whether `select` reads the `GROUP BY` key `key` other than in `group` and in the select-list items `projections`
  that are the key: in another select-list item, `HAVING`, `ORDER BY` or a subquery."
  [select group key projections dialect]
  (let [key-sql (ast/sql key dialect)
        skip?   (fn [node] (some #(identical? node %) (cons group projections)))]
    (letfn [(reads? [node]
              (and (not (skip? node))
                   (or (and (= (type-name node) (type-name key)) (= key-sql (ast/sql node dialect)))
                       (some reads? (ast/iter-expressions node)))))]
      (boolean (some reads? (ast/iter-expressions select))))))

(defn- droppable-group-key?
  "Whether the key `key` of `group`, a `GROUP BY` of `select`, can be dropped with the query staying valid: the select
  reads it only in select-list items that are the key itself, each a column or an alias, so that `MIN` of it keeps
  their names. A key that an unaliased expression is, a key that a select-list alias names, or a key read in another
  expression, `HAVING` or `ORDER BY` is not."
  [select group key dialect]
  (let [projections (key-projections select key dialect)]
    (and (not= "Literal" (type-name key))
         (seq projections)
         (every? #(#{"Column" "Alias"} (type-name %)) projections)
         (not (other-reads? select group key projections dialect)))))

(defn- drop-group-key!
  "Drop the key at `i` of `group`, a `GROUP BY` of a select, and read the select-list items that are that key as
  `MIN` of it under the same name, quoted as it was, so that only the query's grain changes. Only for a key that
  [[droppable-group-key?]] accepts, which keeps the query valid."
  [group i dialect]
  (let [keys   (ast/expressions group)
        key    (nth keys i)
        select (ast/parent group)]
    (doseq [projection (key-projections select key dialect)]
      (ast/replace! projection (ast/create "Alias" {"this"  (ast/create "Min" {"this" (ast/copy key)})
                                                    "alias" (projection-identifier projection)})))
    (if (= 1 (count keys))
      (ast/set-arg! select "group" nil)
      (ast/set-arg! group "expressions" (into [] (keep-indexed (fn [j k] (when (not= i j) k))) keys)))))

(defn- conjuncts
  "The conjuncts of the chain of `AND`s at `node`, in order: `node` itself when it is not an `AND`."
  [node]
  (if (= "And" (type-name node))
    (concat (conjuncts (ast/this node)) (conjuncts (ast/arg node "expression")))
    [node]))

(defn- conjunction
  "The `AND` of `nodes`, at least one, as a chain from the left; the one node when there is one."
  ^Expr [nodes]
  (reduce (fn [l r] (ast/create "And" {"this" l "expression" r})) (first nodes) (rest nodes)))

(defn- shifted-number
  "The number literal `node` plus one, keeping its scale."
  ^Expr [node]
  (ast/create "Literal" {"this" (str (.add (BigDecimal. ^String (ast/this node)) BigDecimal/ONE)) "is_string" false}))

(defn- number-literal?
  "Whether `node` is a number literal outside a `LIMIT`, an `OFFSET` and a type, and not a select-list position in
  `ORDER BY` or `GROUP BY`: shifting a position reorders rows no test sees, or breaks the query."
  [node]
  (and (= "Literal" (type-name node))
       (false? (ast/arg node "is_string"))
       (not (#{"Ordered" "Group"} (some-> (ast/parent node) type-name)))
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
     ;; A chain of `AND`s is one node per `AND`; its top one drops each conjunct in turn.
     (when (and (= "And" t) (not= "And" (some-> (ast/parent node) type-name)))
       (when-let [operator ({:filter "drop-conjunct" :join "widen-join"} (condition-kind node))]
         (for [i (range (count (conjuncts node)))]
           [operator #(ast/replace! % (conjunction (keep-indexed (fn [j c] (when (not= i j) c)) (conjuncts %))))])))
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
       ;; Only a key whose drop keeps the query valid (see `droppable-group-key?`). A key read by a select-list item
       ;; that is neither a column nor aliased is left alone too: the database names that column by its own rule
       ;; (Postgres calls `EXTRACT(year FROM d)` `extract`), so its `MIN` would get another name.
       "Group"    (when (= "Select" (some-> (ast/parent node) type-name))
                    (for [[i key] (map-indexed vector (ast/expressions node))
                          :when (droppable-group-key? (ast/parent node) node key dialect)]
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

(defn- round-robin
  "`candidates` taken round-robin across their `:operator`s, each operator's in order, and the operators in the order
  of their first candidate."
  [candidates]
  (let [by-operator (group-by :operator candidates)
        queues      (map by-operator (distinct (map :operator candidates)))]
    (into []
          (mapcat (fn [i] (keep #(nth % i nil) queues)))
          (range (transduce (map count) max 0 queues)))))

(defn- candidates
  "Every one-edit mutation of `tree`, unrendered, each `{:id :operator :index :edit!}`, `:index` the pre-order index
  of the node `edit!` edits."
  [tree dialect]
  (into []
        (mapcat (fn [[index node]]
                  (let [node-edits (edits node dialect)]
                    (map (fn [id [operator edit!]] {:id id :operator operator :index index :edit! edit!})
                         (ids (map first node-edits) index)
                         node-edits))))
        (map-indexed vector (preorder tree))))

(defn mutants
  "The one-edit mutants of `sql`, one statement in `dialect`: `:original`, `sql` rendered from its tree; `:total`, the
  number of one-edit mutations of the tree; and `:mutants`, at most `max-mutants` of them, each with `:id`,
  `:operator`, `:sql` and `:diff`, a [[unified-diff]] of `:original` against `:sql`. The mutations are taken
  round-robin across operators and rendered one at a time, until `max-mutants` render other than `:original`; a
  mutation that renders as `:original` is left out. So the work grows with `max-mutants`, not with the number of
  edits the query allows, unless many mutations render as `:original`; each render still copies and prints the whole
  tree, so it grows with the size of the query too. See [[metabase.sql-parsing.core/mutants]] for the operators and
  the ids."
  [dialect sql max-mutants]
  (let [statements (ast/nonempty-statements (ast/parse sql dialect))
        _          (when (not= 1 (count statements))
                     (throw (ast/python-error "ValueError"
                                              (str "mutants takes one statement, got " (count statements)))))
        tree       (first statements)
        original   (ast/pretty-sql tree dialect)
        all        (candidates tree dialect)
        render     (fn [{:keys [id operator index edit!]}]
                     (let [copy (ast/copy tree)]
                       (edit! (nth (preorder copy) index))
                       (let [mutated (ast/pretty-sql copy dialect)]
                         (when (not= original mutated)
                           {:id id :operator operator :sql mutated :diff (unified-diff original mutated)}))))]
    {:original original
     :total    (count all)
     :mutants  (into [] (comp (keep render) (take max-mutants)) (round-robin all))}))
