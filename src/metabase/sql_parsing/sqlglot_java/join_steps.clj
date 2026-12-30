(ns metabase.sql-parsing.sqlglot-java.join-steps
  "The row-count queries of each join in a SELECT, taken one join at a time: the port of `join_steps`."
  (:require
   [metabase.sql-parsing.sqlglot-java.ast :as ast]
   [metabase.sql-parsing.sqlglot-java.references :as references]
   [metabase.util :as u])
  (:import
   (com.metabase.sqlglot ParseError TokenError)
   (com.metabase.sqlglot.expressions Expr Expressions$Identifier Expressions$Join Expressions$Lateral
                                     Expressions$Parameter Expressions$Placeholder Expressions$Query Expressions$Select
                                     Expressions$SetOperation Expressions$Subquery Expressions$Table
                                     Expressions$TableSample Expressions$Values)
   (com.metabase.sqlglot.optimizer NormalizeIdentifiers)
   (java.util Collection)))

(set! *warn-on-reflection* true)

(defn- unsupported [reason]
  (ex-info reason {::reason reason}))

(defn- set-args
  "The names of `node`'s arguments that hold a value, as Python's `if v` reads one: not nil, false, empty or blank."
  [^Expr node]
  (into #{}
        (keep (fn [[k v]]
                (when-not (or (nil? v)
                              (false? v)
                              (and (string? v) (empty? v))
                              (and (instance? Collection v) (.isEmpty ^Collection v)))
                  k)))
        (ast/args node)))

(defn- alias-or-name [node]
  (let [node-alias (ast/node-alias node)]
    (if (seq node-alias) node-alias (ast/node-name node))))

(defn- effective-name
  "The name `identifier` resolves to in `dialect`, which folds an unquoted name and may keep a quoted one.
  Port of `_effective_name`."
  [identifier dialect]
  ;; H2 has no sqlglot dialect, and it folds unquoted names up where sqlglot's default folds them down.
  (if (nil? dialect)
    (cond-> (ast/node-name identifier)
      (not (ast/quoted? identifier)) u/upper-case-en)
    (ast/node-name (NormalizeIdentifiers/normalizeIdentifiers ^Expr (ast/copy identifier) ^String dialect false))))

(defn- reads-cte?
  "Whether the table `node` is an unqualified name of one of the CTEs `cte-names`.
  Port of `_reads_cte`."
  [node cte-names dialect]
  (and (empty? (ast/text node "db"))
       (empty? (ast/text node "catalog"))
       (contains? cte-names (effective-name (ast/this node) dialect))))

(defn- step-source
  "A FROM or JOIN source as its kind (`table`, `cte` or `derived`), its `[catalog schema table]` or nil, and its alias.
  Anything that is not a plain named table is `derived`.
  Throws a refusal for a nested join tree or a LATERAL or APPLY source.
  Port of `_join_step_source`."
  [node cte-names dialect]
  ;; Step queries copy the node whole, so what it carries (a table hint, a PIVOT) stays in them.
  (when (instance? Expressions$Lateral node)
    (throw (unsupported "unsupported-source")))
  ;; A join tree nested in a source would run in that source's step.
  ;; In `JOIN b JOIN c ON ... ON ...`, the join to `c` hangs off `b`.
  ;; A bracketed `JOIN (b JOIN c ON ...) ON ...` is a Subquery around something that is neither a query nor VALUES.
  (when (or (contains? (set-args node) "joins")
            (and (instance? Expressions$Subquery node)
                 (not (ast/instance-of-any? [Expressions$Query Expressions$Values] (ast/this node)))))
    (throw (unsupported "nested-join")))
  (let [parts (when (and (instance? Expressions$Table node)
                         (instance? Expressions$Identifier (ast/this node)))
                (references/table-parts node))]
    (cond
      (and parts (reads-cte? node cte-names dialect))
      {:source "cte", :table nil, :alias (alias-or-name node)}

      parts
      {:source "table", :table parts, :alias (alias-or-name node)}

      :else
      {:source "derived", :table nil, :alias (alias-or-name node)})))

(defn- upper-arg [join k]
  (u/upper-case-en (ast/text join k)))

(defn- step-strategy
  "The join's strategy: `inner`, `left`, `right`, `full` or `cross`.
  Port of `_join_step_strategy`."
  [join]
  (let [side   (upper-arg join "side")
        kind   (upper-arg join "kind")
        method (upper-arg join "method")]
    (cond
      ;; A comma join has no side, kind, method or condition.
      (or (= kind "CROSS")
          (and (= "" side kind method)
               (not-any? (set-args join) ["on" "using"])))
      "cross"

      ;; A SEMI join keeps the left rows that found a match, so its one count is the matched rows, whatever its side.
      (= "SEMI" kind)
      "inner"

      :else
      (get {"LEFT" "left", "RIGHT" "right", "FULL" "full"} side "inner"))))

(defn- unsupported-join?
  "Whether `join` is of a type whose step counts would be wrong: a POSITIONAL, ANTI, ANY or Snowflake ASOF join.
  Port of `_unsupported_join`."
  [join]
  ;; DuckDB's POSITIONAL join pairs rows by position and pads the shorter side, so no condition tells its matches.
  ;; An ANTI join keeps the left rows that found no match, so its one count would be read as the matched rows.
  ;; ClickHouse's ANY join keeps one match per left row, but its INNER form keeps one row per key on both sides.
  ;; Snowflake's ASOF join keeps unmatched left rows like a LEFT join, and has no INNER form to count its matches.
  (or (= "POSITIONAL" (upper-arg join "method"))
      (#{"ANTI" "ANY"} (upper-arg join "kind"))
      ;; sqlglot reads `INNER ANY JOIN` with ANY as the side.
      (= "ANY" (upper-arg join "side"))
      (some? (ast/arg join "match_condition"))))

(defn- count-star-as-n
  "The select expression `COUNT(*) AS n`."
  []
  (ast/create "Alias" {"this"  (ast/create "Count" {"this" (ast/create "Star")})
                       "alias" (ast/to-identifier "n")}))

(defn- select-from
  "The query `SELECT <expressions> FROM <from-node> <joins>`.
  Port of `_select`."
  [expressions from-node joins]
  (ast/create "Select" {"expressions" expressions
                        "from_"       (ast/copy from-node)
                        "joins"       (mapv ast/copy joins)}))

(defn- count-select
  "The query `SELECT COUNT(*) AS n FROM <from-node> <joins>`.
  Port of `_count_select`."
  [from-node joins]
  (select-from [(count-star-as-n)] from-node joins))

(defn- derived [select table-alias]
  (ast/create "Subquery" {"this"  select
                          "alias" (ast/create "TableAlias" {"this" (ast/to-identifier table-alias)})}))

(defn- two-counts
  "Both one-row counts in one row: `SELECT w.n, m.n FROM (<first>) AS w CROSS JOIN (<second>) AS m`.
  Port of `_two_counts`."
  [first-select second-select]
  ;; Each count is a derived table rather than a scalar subquery so the query has a FROM clause, which some databases
  ;; (Oracle before 23c) require.
  (let [column (fn [table-alias]
                 (ast/create "Column" {"this"  (ast/to-identifier "n")
                                       "table" (ast/to-identifier table-alias)}))]
    (ast/create "Select" {"expressions" [(column "w") (column "m")]
                          "from_"       (ast/create "From" {"this" (derived first-select "w")})
                          "joins"       [(ast/create "Join" {"this" (derived second-select "m")
                                                             "kind" "CROSS"})]})))

(defn- inner-variant
  "A copy of the outer `join` made an INNER join.
  Port of `_inner_variant`."
  [join]
  (let [inner (ast/copy join)]
    (ast/set-arg! inner "side" nil)
    (when (= "OUTER" (upper-arg inner "kind"))
      (ast/set-arg! inner "kind" nil))
    inner))

(defn- whole-query
  "The statement `stmt` without brackets around the whole of it as `:query`, its `:withs`, and whether it is
  `:limited`, having a LIMIT.
  The WITH clauses and the LIMIT are those on the brackets and on the statement.
  Throws a `not-a-select` refusal for brackets with a clause other than WITH, ORDER BY, LIMIT or OFFSET.
  Port of `_whole_query`."
  [stmt]
  (loop [stmt stmt, scopes [stmt]]
    (if (and (instance? Expressions$Subquery stmt) (empty? (ast/node-alias stmt)))
      (do
        (when-not (every? #{"this" "with_" "order" "limit" "offset"} (set-args stmt))
          (throw (unsupported "not-a-select")))
        (recur (ast/this stmt) (conj scopes (ast/this stmt))))
      {:query    stmt
       :withs    (into [] (keep #(ast/arg % "with_")) scopes)
       :limited? (boolean (some #(ast/arg % "limit") scopes))})))

(defn- parse-statement
  "The first statement in `sql`, or nil if there is none or it does not parse."
  [dialect sql]
  (try
    (first (ast/nonempty-statements (ast/parse sql dialect)))
    (catch ParseError _ nil)
    (catch TokenError _ nil)))

(defn- statement-refusal
  "Why the parsed statement `stmt` has no FROM and JOIN sources to describe, or nil.
  Port of `_statement_refusal`."
  [stmt]
  (cond
    (instance? Expressions$SetOperation stmt)      "set-operation"
    (not (instance? Expressions$Select stmt))      "not-a-select"
    (not (some-> (ast/arg stmt "from_") ast/this)) "no-from"))

(defn- with-refusal
  "Why step queries cannot carry the WITH clauses `withs` of a query, or nil.
  Port of `_with_refusal`."
  [withs limited?]
  ;; Merging the clauses of two scopes could make a name mean another CTE.
  ;; The steps leave out LIMIT, which may be all that stops a recursive CTE.
  (when (or (next withs)
            (and limited? (some #(contains? (set-args %) "recursive") withs)))
    "unsupported-with"))

(defn- join-refusal
  "Why the SELECT `stmt`, whose sources can be described, cannot have the rows of its joins counted, or nil.
  The step queries carry the WITH clauses `withs`.
  Port of `_join_refusal`."
  [stmt withs]
  (let [joins (ast/arg stmt "joins")
        kept  (concat withs [(ast/arg stmt "from_")] joins)]
    (cond
      ;; Hive's `LATERAL VIEW` hangs off the SELECT, not a join.
      (contains? (set-args stmt) "laterals")
      "unsupported-join"

      ;; ClickHouse's SETTINGS and T-SQL's OPTION can change what a join returns or whether it runs at all, and the
      ;; step queries would leave them out.
      (some (set-args stmt) ["settings" "options"])
      "unsupported-join"

      ;; A placeholder is a value the step queries would have to be handed again, and nothing passes them on. One in a
      ;; clause the steps leave out does not matter.
      (some #(seq (ast/find-all % Expressions$Placeholder Expressions$Parameter)) kept)
      "parameters"

      ;; A sample in anything the steps keep would pick different rows in each step query.
      (some #(seq (ast/find-all % Expressions$TableSample)) kept)
      "unsupported-source"

      (some unsupported-join? joins)
      "unsupported-join"

      ;; The condition of a comma or CROSS join, if it has one, is in WHERE, which the steps leave out, so its step
      ;; would count the whole cross product.
      (and (ast/arg stmt "where")
           (some #(= "cross" (step-strategy %)) joins))
      "comma-join")))

(defn- step-query
  "The count query of the join at index `i` of `joins`, whose strategy is `strategy`."
  [from-node joins i strategy]
  (let [join  (nth joins i)
        chain (subvec joins 0 (inc i))]
    (cond
      (not (#{"left" "right" "full"} strategy))
      (count-select from-node chain)

      :else
      (two-counts (count-select from-node chain)
                  (count-select from-node (conj (pop chain) (inner-variant join)))))))

(defn- steps
  "The result of [[join-steps]] for the parsed statement `stmt`, if its sources can be described.
  Throws a refusal, an `ex-info` with its reason under `::reason`, for one whose sources cannot."
  [dialect stmt]
  (let [{stmt :query, :keys [withs limited?]} (whole-query stmt)
        ctes (into #{}
                   (comp (mapcat ast/expressions)
                         (map #(effective-name (ast/this (ast/arg % "alias")) dialect)))
                   withs)]
    (when-let [reason (statement-refusal stmt)]
      (throw (unsupported reason)))
    (let [from-node (ast/arg stmt "from_")
          joins     (vec (ast/arg stmt "joins"))
          from      (step-source (ast/this from-node) ctes dialect)
          sources   (mapv #(assoc (step-source (ast/this %) ctes dialect) :strategy (step-strategy %)) joins)
          cte?      (fn [table]
                      (and (instance? Expressions$Identifier (ast/this table))
                           (reads-cte? table ctes dialect)))
          ;; A CTE nothing here reads is left out, so that what it holds is no reason to refuse the query.
          withs     (when (some #(some cte? (ast/find-all % Expressions$Table)) (cons from-node joins))
                      withs)
          reason    (or (with-refusal withs limited?)
                        (join-refusal stmt withs))
          ;; The outermost query carries the WITH clause, so both counts of an outer join read the same CTEs.
          step-sql  (fn [select]
                      (when-let [with-node (first withs)]
                        (ast/set-arg! select "with_" (ast/copy with-node)))
                      (ast/sql select dialect))]
      (if reason
        {:status "unsupported", :reason reason, :from from, :steps sources}
        {:status   "ok"
         :from     from
         :base_sql (step-sql (count-select from-node []))
         :steps    (mapv (fn [i source]
                           (assoc source :sql (step-sql (step-query from-node joins i (:strategy source)))))
                         (range)
                         sources)}))))

(defn join-steps
  "The row-count queries of each join in `sql`, a SELECT, taken one join at a time.
  Returns the result [[metabase.sql-parsing.core/join-steps]] describes.
  Port of `join_steps`."
  [dialect sql]
  (if-let [stmt (parse-statement dialect sql)]
    (let [result (try
                   (steps dialect stmt)
                   (catch clojure.lang.ExceptionInfo e
                     (if-let [reason (::reason (ex-data e))]
                       {:status "unsupported", :reason reason}
                       (throw e))))]
      (cond-> result
        (and (empty? (:steps result)) (seq (ast/find-all stmt Expressions$Join)))
        (assoc :unlisted_joins true)))
    {:status "unsupported", :reason "unparseable"}))
