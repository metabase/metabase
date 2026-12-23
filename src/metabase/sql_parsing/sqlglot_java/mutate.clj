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
      (let [flushed #(-> out (into deletes) (into inserts))]
        (case op
          nil     (flushed)
          :keep   (recur more (rest a) (rest b) (conj (flushed) [:keep (first a)]) [] [])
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

;;; ---------------------------------------------------- operators -----------------------------------------------------

(defn- type-name
  "The port's expression type of `node`, e.g. `\"Select\"`."
  ^String [node]
  (.getSimpleName (class node)))

(defn- binary
  "A node of the expression type `new-type` over the operands of the binary node `node`."
  ^Expr [new-type node dialect]
  (cond-> (ast/create new-type {"this" (ast/this node) "expression" (ast/arg node "expression")})
    ;; As the parser reads a `/` in the dialects whose division of integers is one of integers. Without it, a cast of an
    ;; operand is printed too; in another dialect, one is printed with it.
    (and (= "Div" new-type) (#{"postgres" "redshift" "tsql"} dialect)) (ast/set-arg! "typed" true)))

(defn- operand
  "`node`, the argument of a function, as it is written in the place of the call: in parentheses, so that no operator
  around the call takes a part of it, unless it is plainly one operand. Another function than an aggregate or an unknown
  one is not: `date_add(a, INTERVAL '1 day')` is printed as `a + INTERVAL '1 day'`."
  ^Expr [node]
  (if (or (#{"Column" "Literal" "Paren" "Subquery" "Anonymous"} (type-name node))
          (instance? (ast/ast-class "AggFunc") node))
    node
    (ast/create "Paren" {"this" node})))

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

(defn- context-type
  "The type of the nearest ancestor of `node` whose type is not in `through`, a set of type names, or nil."
  [node through]
  (some #(when-not (through (type-name %)) (type-name %)) (ancestors-of node)))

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
  "The select-list items of `select` that are the `GROUP BY` key `group-key`."
  [select group-key dialect]
  (let [key-sql (ast/sql group-key dialect)]
    (filter #(= key-sql (ast/sql (unaliased %) dialect)) (ast/expressions select))))

(defn- projection-identifier
  "The identifier that names the select-list item `projection`, a column or an alias, as written, with its quoting."
  ^Expr [projection]
  (ast/copy (if (= "Alias" (type-name projection))
              (ast/arg projection "alias")
              (ast/this projection))))

(defn- same-column?
  "Whether the columns `a` and `b` name one column: the same name, in any case and quoting, and the same table when
  both name one."
  [a b]
  (let [table #(not-empty (ast/lower (ast/text % "table")))]
    (and (= (ast/lower (ast/node-name a)) (ast/lower (ast/node-name b)))
         (or (nil? (table a)) (nil? (table b)) (= (table a) (table b))))))

(def ^:private grouped-row-clauses
  "The arguments of a select that read its grouped rows, so that a key they read must stay in its `GROUP BY`."
  #{"expressions" "distinct" "having" "qualify" "windows" "order"})

(defn- other-reads?
  "Whether `select` reads the `GROUP BY` key `group-key` other than in the select-list items `projections` that are the
  key, where dropping the key from the `GROUP BY` leaves it ungrouped: in another select-list item, `DISTINCT ON`,
  `HAVING`, `QUALIFY`, a window or `ORDER BY`, outside an aggregate that is not a window's. A read in `FROM`, a join,
  `WHERE` or a `WITH` query is before the grouping. A column read matches the key in any of its spellings."
  [select group-key projections dialect]
  (let [key-sql (ast/sql group-key dialect)
        column? (= "Column" (type-name group-key))
        agg     (ast/ast-class "AggFunc")]
    (letfn [(read? [node]
              (if column?
                (and (= "Column" (type-name node)) (same-column? group-key node))
                (and (= (type-name node) (type-name group-key)) (= key-sql (ast/sql node dialect)))))
            (reads? [node]
              (and (not (some #(identical? node %) projections))
                   (or (read? node)
                       ;; An aggregate reads the rows of a group, as a window's reads the grouped rows.
                       (and (not (and (instance? agg node) (not= "Window" (some-> (ast/parent node) type-name))))
                            (some reads? (ast/iter-expressions node))))))]
      (boolean (some reads? (filter #(grouped-row-clauses (.argKey ^Expr %)) (ast/iter-expressions select)))))))

(defn- droppable-group-key?
  "Whether the key `group-key` of the `GROUP BY` of `select` is dropped: the select reads it in select-list items that
  are the key itself, each a column or an alias, so that `MIN` of it keeps their names, and nowhere else that the
  grouping feeds (see [[other-reads?]]). A key that an unaliased expression is, or that a select-list alias names, is
  not.
  The database can still reject the mutant: when it has no `MIN` for the key's type, such as a boolean, uuid or jsonb
  in Postgres, or when the key is a primary key on which another select-list item depends."
  [select group-key dialect]
  (let [projections (key-projections select group-key dialect)]
    (and (not= "Literal" (type-name group-key))
         (seq projections)
         (every? #(#{"Column" "Alias"} (type-name %)) projections)
         (not (other-reads? select group-key projections dialect)))))

(defn- drop-group-key
  "Drop the key at `i` of `group`, a `GROUP BY` of a select, and read the select-list items that are that key as
  `MIN` of it under the same name, quoted as it was, so that only the query's grain changes. Only for a key that
  [[droppable-group-key?]] accepts."
  [group i dialect]
  (let [group-keys (ast/expressions group)
        group-key  (nth group-keys i)
        select     (ast/parent group)]
    (doseq [projection (key-projections select group-key dialect)]
      (ast/replace! projection (ast/create "Alias" {"this"  (ast/create "Min" {"this" (ast/copy group-key)})
                                                    "alias" (projection-identifier projection)})))
    (if (= 1 (count group-keys))
      (ast/set-arg! select "group" nil)
      (ast/set-arg! group "expressions" (into [] (keep-indexed (fn [j k] (when (not= i j) k))) group-keys)))))

(defn- conjuncts
  "The conjuncts of the chain of `AND`s at `node`, in order: `node` itself when it is not an `AND`."
  [node]
  ;; A loop, since a chain of n `AND`s is n nodes deep.
  (loop [[node & more :as nodes] (list node)
         out                     []]
    (cond
      (empty? nodes)             out
      (= "And" (type-name node)) (recur (list* (ast/this node) (ast/arg node "expression") more) out)
      :else                      (recur more (conj out node)))))

(defn- conjunction
  "The `AND` of `nodes`, at least one, as a chain from the left; the one node when there is one."
  ^Expr [nodes]
  (reduce (fn [l r] (ast/create "And" {"this" l "expression" r})) (first nodes) (rest nodes)))

(defn- shifted-number
  "The number literal `node` plus one, keeping its scale."
  ^Expr [node]
  (ast/create "Literal" {"this" (str (.add (BigDecimal. ^String (ast/this node)) BigDecimal/ONE)) "is_string" false}))

(defn- number-literal?
  "Whether `node` is a number literal that is shifted: outside a `LIMIT`, an `OFFSET` and a type; not a select-list
  position in `ORDER BY`, `GROUP BY` or `DISTINCT ON`, also inside parentheses, `ROLLUP`, `CUBE` or `GROUPING SETS`,
  since shifting a position mostly reorders rows no test sees, or breaks the query; not the argument of `COUNT`, which
  counts every row for any number; and not an unaliased select-list item of an `EXISTS` subquery, which `EXISTS` does
  not read."
  [node]
  (let [parent (ast/parent node)]
    (and (= "Literal" (type-name node))
         (false? (ast/arg node "is_string"))
         (not (#{"Ordered" "Group" "Distinct"} (context-type node #{"Paren" "Tuple" "Rollup" "Cube" "GroupingSets"})))
         (not= "Count" (some-> parent type-name))
         (not (and (= "Select" (some-> parent type-name))
                   (= "Exists" (context-type parent #{"Subquery" "Paren"}))))
         (not (some #(#{"Limit" "Offset" "Fetch" "DataType"} (type-name %)) (ancestors-of node))))))

(defn- grouped-rows-distinct?
  "Whether the rows of `select` are distinct without its plain `DISTINCT`: it has a plain `GROUP BY`, every key of
  which is a select-list item, so no two rows share their keys."
  [select dialect]
  (let [group (ast/arg select "group")]
    (boolean (and group
                  (nil? (ast/arg (ast/arg select "distinct") "on"))
                  (not-any? #(#{"Rollup" "Cube" "GroupingSets"} (type-name %)) (ast/iter-expressions group))
                  (every? #(seq (key-projections select % dialect)) (ast/expressions group))))))

(defn- count-edits
  "The [[edits]] of the `COUNT` `node`: dropping its `DISTINCT` when it counts one expression, or adding a `DISTINCT`.
  None for `COUNT(*)`."
  [node]
  (let [counted (ast/this node)]
    (case (some-> counted type-name)
      ("Star" nil) nil
      "Distinct"   (when (= 1 (count (ast/expressions counted)))
                     [["drop-distinct" #(ast/set-arg! % "this" (first (ast/expressions (ast/this %))))]])
      [["aggregate-swap" #(ast/set-arg! % "this" (ast/create "Distinct" {"expressions" [(ast/this %)]}))]])))

(defn- edits
  "The one-edit mutations of `node`, each `[operator edit!]`: `edit!` takes the node at the same position of a copy
  of the tree and edits that copy in place."
  [node dialect]
  (let [t (type-name node)]
    (concat
     (for [[operator types] flips
           :let  [new-type (types t)]
           :when new-type]
       [operator #(ast/replace! % (binary new-type % dialect))])
     ;; A chain of `AND`s is one node per `AND`; its top one drops each conjunct in turn.
     (when (and (= "And" t) (not= "And" (some-> (ast/parent node) type-name)))
       (when-let [operator ({:filter "drop-conjunct" :join "widen-join"} (condition-kind node))]
         (for [i (range (count (conjuncts node)))]
           [operator #(ast/replace! % (conjunction (keep-indexed (fn [j c] (when (not= i j) c)) (conjuncts %))))])))
     (case t
       "Not"      [["drop-not" #(ast/replace! % (ast/this %))]]
       ;; In Postgres, the port writes `x IS NOT NULL` as an `Is` with `negate`. In most other dialects it writes a
       ;; `Not` around an `Is`, where `drop-not` already makes this edit.
       "Is"       (when (and (= "Null" (type-name (ast/arg node "expression")))
                             (not= "Not" (some-> (ast/parent node) type-name)))
                    [["is-null-flip" #(ast/set-arg! % "negate" (not (ast/arg % "negate")))]])
       "Where"    [["drop-where" #(ast/set-arg! (ast/parent %) "where" nil)]]
       "Coalesce" [["drop-coalesce" #(ast/replace! % (operand (ast/this %)))]]
       "Literal"  (when (number-literal? node)
                    [["shift-number" #(ast/replace! % (shifted-number %))]])
       ;; Not a join of another kind, such as `CROSS` or ClickHouse's `ANTI`, `ANY` and `ASOF`: the edit would lose it.
       "Join"     (when (and (ast/arg node "on")
                             (contains? #{nil "INNER" "OUTER"} (some-> (ast/arg node "kind") u/upper-case-en)))
                    (case (some-> (ast/arg node "side") u/upper-case-en)
                      "LEFT" [["join-type" #(-> % (ast/set-arg! "side" nil) (ast/set-arg! "kind" nil))]]
                      nil    [["join-type" #(-> % (ast/set-arg! "side" "LEFT") (ast/set-arg! "kind" nil))]]
                      nil))
       "Min"      [["aggregate-swap" #(ast/replace! % (ast/create "Max" {"this" (ast/this %)}))]]
       "Max"      [["aggregate-swap" #(ast/replace! % (ast/create "Min" {"this" (ast/this %)}))]]
       "Sum"      [["aggregate-swap" #(ast/replace! % (ast/create "Avg" {"this" (ast/this %)}))]]
       "Count"    (count-edits node)
       "Select"   (when (and (ast/arg node "distinct") (not (grouped-rows-distinct? node dialect)))
                    [["drop-distinct" #(ast/set-arg! % "distinct" nil)]])
       ;; Only a key that `droppable-group-key?` accepts. A key read by a select-list item that is neither a column
       ;; nor aliased is left alone: the database names that column by its own rule (Postgres calls
       ;; `EXTRACT(year FROM d)` `extract`), so its `MIN` would get another name.
       "Group"    (when (and (= "Select" (some-> (ast/parent node) type-name))
                             ;; Dropping the only key would lose a `WITH ROLLUP`, `WITH CUBE` or `WITH TOTALS` too.
                             (or (next (ast/expressions node))
                                 (not-any? #(ast/arg node %) ["rollup" "cube" "totals"])))
                    (for [[i group-key] (map-indexed vector (ast/expressions node))
                          :when (droppable-group-key? (ast/parent node) group-key dialect)]
                      ["drop-group-key" #(drop-group-key % i dialect)]))
       ;; `IN` and `EXISTS` ignore duplicate rows.
       "Union"    (when-not (#{"In" "Exists"} (context-type node #{"Subquery" "Paren" "Union"}))
                    [["union-flip" #(ast/set-arg! % "distinct" (not (ast/arg % "distinct")))]])
       nil))))

;;; ----------------------------------------------------- mutants -----------------------------------------------------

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
  "`mutations` taken round-robin across their `:operator`s, each operator's in order, and the operators in the order
  of their first mutation."
  [mutations]
  (let [by-operator (group-by :operator mutations)
        queues      (map by-operator (distinct (map :operator mutations)))]
    (into []
          (mapcat (fn [i] (keep #(nth % i nil) queues)))
          (range (transduce (map count) max 0 queues)))))

(defn- recursive-with?
  "Whether `node` is a recursive `WITH`. In SQL Server, which has no `RECURSIVE`, one with a query that reads its own
  name is."
  [node dialect]
  (and (= "With" (type-name node))
       (boolean
        (or (ast/arg node "recursive")
            (and (= "tsql" dialect)
                 (some (fn [cte]
                         (some #(and (= "Table" (type-name %))
                                     (str/blank? (ast/text % "db"))
                                     (= (ast/lower (ast/node-name %)) (ast/lower (ast/node-alias cte))))
                               (ast/dfs cte)))
                       (ast/expressions node)))))))

(defn- candidates
  "Every one-edit mutation of `tree`, unrendered, each `{:id :operator :index :edit!}`, `:index` the pre-order index
  of the node `edit!` edits. None inside a recursive `WITH`: an edit there, such as a dropped `WHERE`, can make a query
  that never ends."
  [tree dialect]
  (let [nodes     (ast/dfs tree)
        recursive (into #{}
                        (mapcat (fn [[index node]]
                                  (when (recursive-with? node dialect)
                                    (range index (+ index (count (ast/dfs node)))))))
                        (map-indexed vector nodes))]
    (into []
          (comp (remove (comp recursive first))
                (mapcat (fn [[index node]]
                          (let [node-edits (edits node dialect)]
                            (map (fn [id [operator edit!]] {:id id :operator operator :index index :edit! edit!})
                                 (ids (map first node-edits) index)
                                 node-edits)))))
          (map-indexed vector nodes))))

;;; The parser changes some strings when it reads or prints them: it reads an escaped backslash of a Postgres E-string
;;; as one backslash and prints it alone, and it rewrites a format such as `to_char`'s to its own form and back. So each
;;; string is hidden behind a placeholder while the SQL is a tree, and put back as it was written.

(def ^:private placeholder-char
  "A character of the Private Use Area, which begins and ends each placeholder."
  "\uE000")

(defn- placeholder
  "The string literal that stands for the string with the number `n`."
  [n]
  (str "'" placeholder-char n placeholder-char "'"))

(defn- tokens-with-call
  "The tokens of `sql` as [[ast/tokenize]] gives them, each `[token call raw after]`: `call` is the name in upper case
  of the function whose first argument begins with the token, or nil, `raw` the token as written, and `after` the type
  of the token before it."
  [sql dialect]
  (let [tokens (ast/tokenize sql dialect)]
    (map (fn [[_ _ start end :as token] [after paren] [_ call]]
           [token (when (= "(" paren) (some-> call u/upper-case-en)) (subs sql start end) after])
         tokens
         (cons nil tokens)
         (list* nil nil tokens))))

(defn- string-tokens
  "The string literals of `sql`, of any kind, in order: each with its `:type`, its `:text` as the tokenizer reads it,
  its `:start` and `:end`, and `:raw`, `:call` and `:after` (see [[tokens-with-call]])."
  [sql dialect]
  (into []
        (keep (fn [[[token-type text start end] call raw after]]
                (when (str/includes? token-type "STRING")
                  {:type token-type :text text :start start :end end :raw raw :call call :after after})))
        (tokens-with-call sql dialect)))

(defn- with-strings
  "`sql` with each of its [[string-tokens]] `tokens` replaced by the one of `replacements` at the same position, unless
  that is nil."
  [sql tokens replacements]
  (str/join (concat (mapcat (fn [from {:keys [start raw]} replacement]
                              [(subs sql from start) (or replacement raw)])
                            (cons 0 (map :end tokens))
                            tokens
                            replacements)
                    [(subs sql (:end (peek tokens) 0))])))

(defn- parse-statement
  "The tree of `sql`, one statement in `dialect`."
  [sql dialect]
  (let [statements (ast/nonempty-statements (ast/parse sql dialect))]
    (when (not= 1 (count statements))
      (throw (ast/python-error "ValueError" (str "mutants takes one statement, got " (count statements)))))
    (first statements)))

(defn- first-rendering
  "The [[tokens-with-call]] of `sql` as the parser prints it with a placeholder of its own, the one of its position, for
  each of its [[string-tokens]] `tokens`, so that they show where the parser writes each string. Nil when `sql` has no
  string, and when it does not parse so."
  [sql tokens dialect]
  (let [own (map-indexed (fn [i {token-type :type}]
                           ;; `UESCAPE` can follow a Unicode string only.
                           (str (when (= "UNICODE_STRING" token-type) "U&") (placeholder i)))
                         tokens)]
    (when (seq tokens)
      (try
        (tokens-with-call (ast/pretty-sql (parse-statement (with-strings sql tokens own) dialect) dialect) dialect)
        (catch Exception _
          nil)))))

(defn- placeholders
  "A placeholder for each of the [[string-tokens]] `tokens`, the same for the same literal, or nil for one that the
  parser has to read: the field of `date_part('month', d)`, a JSON path, the number of `INTERVAL '3' MONTH`. A literal
  is one of those when its placeholder is not a string of its own in `rendered`, the [[first-rendering]]."
  [tokens rendered]
  (let [back    (frequencies (map #(nth % 2) rendered))
        numbers (zipmap (distinct (map :raw tokens)) (range))]
    (into []
          (map-indexed (fn [i {:keys [raw]}]
                         (when (= 1 (back (placeholder i)))
                           (placeholder (numbers raw)))))
          tokens)))

(def ^:private date-units
  "The date units, singular and plural, and the other fields of Postgres's `date_part`."
  #{"MICROSECOND" "MILLISECOND" "SECOND" "MINUTE" "HOUR" "DAY" "WEEK" "MONTH" "QUARTER" "YEAR" "DECADE" "CENTURY"
    "MILLENNIUM" "MICROSECONDS" "MILLISECONDS" "SECONDS" "MINUTES" "HOURS" "DAYS" "WEEKS" "MONTHS" "QUARTERS" "YEARS"
    "DECADES" "CENTURIES" "MILLENNIA" "DOW" "ISODOW" "DOY" "ISOYEAR" "EPOCH" "JULIAN" "TIMEZONE"})

(defn- kept?
  "Whether the token `[token-type text]` of the printed SQL, written `printed-raw`, is the author's string literal `text`
  in `call`, which the parser had to read. It is when it is written the same; when it has the same text, also as the
  quoted name that MySQL takes from `AS \"x\"`; when it adds the unit of an `INTERVAL` to its number; and when it is the
  date unit that the string names as the first argument of a date function: `date_part('month', d)` is printed as
  `EXTRACT(MONTH FROM d)` (VER-293)."
  [{:keys [raw call] author-text :text} [[token-type text] _ printed-raw]]
  (cond
    (= raw printed-raw)
    true

    ;; The text of an escape string does not tell `\\d` from `\d`.
    (str/includes? raw "\\")
    false

    (or (= "IDENTIFIER" token-type) (str/includes? token-type "STRING"))
    (or (= author-text text)
        (and (re-matches #"-?\d+ [A-Z]+" text)
             (= author-text (first (str/split text #" ")))))

    (= "VAR" token-type)
    (and (#{"DATE_PART" "DATEDIFF" "DATE_DIFF" "DATEADD"} call)
         (date-units text)
         (= text (u/upper-case-en author-text)))))

(defn- check-strings
  "Throw unless `printed`, the [[tokens-with-call]] of the SQL as printed with the placeholders `hidden`, holds each of
  the author's string literals `tokens` where the parser writes it: at each place, at least one, that has the string's
  own placeholder in `rendered`, the [[first-rendering]]. There, `printed` has the placeholder of `hidden`, or else the
  string as [[kept?]] says. It can hold more strings elsewhere, which the parser adds: the separator of `GROUP_CONCAT`,
  say."
  [tokens hidden rendered printed]
  (let [places (for [[[_ _ raw] printed-token] (map vector rendered printed)
                     [_ i]                     (re-seq #"\uE000(\d+)\uE000" raw)]
                 [(parse-long i) printed-token])]
    (when-not (or (empty? tokens)
                  (and (= (count tokens) (count (into #{} (map first) places)))
                       (every? (fn [[i [_ _ raw :as printed-token]]]
                                 (if-let [placeholder (nth hidden i)]
                                   (= placeholder raw)
                                   (kept? (nth tokens i) printed-token)))
                               places)
                       ;; Postgres reads a string that follows one of these, on the next line, as more of that string.
                       (not-any? #(#{"BYTE_STRING" "HEX_STRING" "BIT_STRING"} (:after %)) tokens)))
      (throw (ast/python-error "ValueError" "the SQL cannot be written with the same string literals")))))

(defn mutants
  "The one-edit mutants of `sql`, one statement in `dialect`, at most `max-mutants` of them, as
  [[metabase.sql-parsing.core/mutants]] describes them."
  [dialect sql max-mutants]
  (when (str/includes? sql placeholder-char)
    (throw (ast/python-error "ValueError" "the SQL holds the character U+E000")))
  (let [strings    (string-tokens sql dialect)
        rendered   (first-rendering sql strings dialect)
        hidden     (placeholders strings rendered)
        written    (dissoc (zipmap hidden (map :raw strings)) nil)
        tree       (parse-statement (with-strings sql strings hidden) dialect)
        ;; No edit changes a string, so a mutant writes each string that it keeps as the original does.
        restored   (fn [printed] (str/replace printed #"'\uE000\d+\uE000'" written))
        printed    (ast/pretty-sql tree dialect)
        _          (check-strings strings hidden rendered (tokens-with-call printed dialect))
        original   (restored printed)
        all        (candidates tree dialect)
        render     (fn [{:keys [id operator index edit!]}]
                     (let [copy (ast/copy tree)]
                       (edit! (nth (ast/dfs copy) index))
                       (let [mutated (restored (ast/pretty-sql copy dialect))]
                         (when (not= original mutated)
                           {:id id :operator operator :sql mutated :diff (unified-diff original mutated)}))))]
    {:original original
     :total    (count all)
     ;; Each render copies and prints the whole tree, so only as many are rendered as it takes to have `max-mutants`
     ;; that differ from the original.
     :mutants  (into [] (comp (keep render) (take max-mutants)) (round-robin all))}))
