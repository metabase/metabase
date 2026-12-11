(ns metabase.sql-parsing.sqlglot-java.references
  "The tables and fields a query reads: `referenced_tables`, `referenced_fields`, and the table helpers they share
  with the rewrites."
  (:require
   [metabase.sql-parsing.sqlglot-java.ast :as ast])
  (:import
   (com.metabase.sqlglot.expressions Expressions$Column Expressions$CTE Expressions$Delete Expressions$Identifier
                                     Expressions$Insert Expressions$Lock Expressions$Merge Expressions$Schema
                                     Expressions$Select Expressions$Star Expressions$Table Expressions$Update
                                     Expressions$With)
   (com.metabase.sqlglot.optimizer Scope)))

(set! *warn-on-reflection* true)

(defn temp-table-prefix
  "The T-SQL temp table prefix of the table name that `node` holds under `arg`: \"this\" for a table, \"table\" for a
  column. \"##\" for a global temp table, \"#\" for a local one, \"\" otherwise. sqlglot keeps the prefix as a flag on
  the identifier rather than in its name. Port of `temp_table_prefix`."
  ([table]
   (temp-table-prefix table "this"))
  ([node arg]
   (let [identifier (ast/arg node arg)]
     (cond
       (not (instance? Expressions$Identifier identifier)) ""
       (ast/arg identifier "global_")                       "##"
       (ast/arg identifier "temporary")                     "#"
       :else                                                ""))))

(defn table-parts
  "`[catalog schema table]` of a Table node, or nil when it has no name (a table function). Port of `table_parts`."
  [table]
  (let [table-name (ast/node-name table)]
    (when (seq table-name)
      [(not-empty (ast/text table "catalog"))
       (not-empty (ast/text table "db"))
       (str (temp-table-prefix table) table-name)])))

(defn- write-target?
  "Whether the table `node` is the table an INSERT, UPDATE, DELETE or MERGE writes. Port of `write_target`."
  [node]
  (let [parent (ast/parent node)
        ;; An INSERT with a column list keeps its target inside a Schema node: `INSERT INTO t (a, b)`.
        [node parent] (if (and (instance? Expressions$Schema parent) (identical? (ast/this parent) node))
                        [parent (ast/parent parent)]
                        [node parent])]
    (and (ast/instance-of-any? [Expressions$Insert Expressions$Update Expressions$Delete Expressions$Merge] parent)
         (identical? (ast/this parent) node))))

(defn resolved-name
  "The name the table or CTE `node` declares or refers to, as `dialect` resolves an identifier: in Postgres an unquoted
  name is folded to lower case and a quoted one is kept as written, in Snowflake an unquoted name is folded to upper
  case, and in T-SQL case is ignored. Two nodes name the same thing iff their resolved names are equal.
  Port of `resolved_name`."
  [node dialect]
  (let [cte?       (instance? Expressions$CTE node)
        identifier (if cte? (ast/this (ast/arg node "alias")) (ast/this node))
        identifier (if (instance? Expressions$Identifier identifier)
                     identifier
                     (ast/to-identifier (if cte? (ast/node-alias node) (ast/node-name node))))]
    (ast/node-name (ast/normalize-identifier (ast/copy identifier) dialect))))

(defn shadowing-cte-names
  "The CTE names that shadow a table at `node`: those declared by a query `node` sits inside, each as [[resolved-name]]
  gives it. A CTE does not shadow the table its own body reads, unless it is recursive.

  No CTE name shadows the table an INSERT, UPDATE, DELETE or MERGE writes, except in T-SQL and MySQL: Postgres and the
  rest write the real table of that name, T-SQL writes through the CTE to the table it reads, and MySQL refuses the
  write, since a CTE cannot be written.
  Port of `shadowing_cte_names`."
  [node dialect]
  (if (and (not (#{"tsql" "mysql"} dialect)) (write-target? node))
    #{}
    (loop [current node, names #{}, own #{}]
      (if-not current
        (reduce disj names own)
        (let [declaration (ast/parent current)
              own         (cond-> own
                            (and (instance? Expressions$CTE current)
                                 (seq (ast/node-alias current))
                                 (not (and (instance? Expressions$With declaration)
                                           (ast/arg declaration "recursive"))))
                            (conj (resolved-name current dialect)))
              names       (into names
                                (for [value (vals (ast/args current))
                                      :when (instance? Expressions$With value)
                                      cte   (ast/expressions value)
                                      :when (seq (ast/node-alias cte))]
                                  (resolved-name cte dialect)))]
          (recur (ast/parent current) names own))))))

(defn statements
  "Every statement in `sql`, without the empty ones a stray semicolon leaves behind. Port of `statements`."
  [sql dialect]
  (remove nil? (ast/parse sql dialect)))

(defn table-references
  "Every Table node in the statement `stmt` that names a table: CTE references, derived tables, table functions and
  the names after a lock's `OF` are left out, and the table a statement writes is kept, even when a CTE of the
  statement has its name (see [[shadowing-cte-names]]). Port of `table_references`."
  [stmt dialect]
  (for [table (ast/find-all stmt Expressions$Table)
        :when (table-parts table)
        ;; `FOR UPDATE OF o` names a table or an alias of the query's FROM.
        :when (not (instance? Expressions$Lock (ast/parent table)))
        :when (not (and (empty? (ast/text table "db"))
                        (empty? (ast/text table "catalog"))
                        (contains? (shadowing-cte-names table dialect) (resolved-name table dialect))))]
    table))

(defn- sort-key [parts]
  (mapv #(or % "") parts))

(defn referenced-tables
  "`[catalog schema table]` of every table `sql` reads, sorted. Port of `referenced_tables`."
  [dialect sql]
  (->> (for [stmt  (statements sql dialect)
             table (table-references stmt dialect)]
         (table-parts table))
       distinct
       (sort-by sort-key)
       vec))

(defn cte-names
  "The names of the CTEs declared anywhere in `stmt`."
  [stmt]
  (into #{} (keep #(not-empty (ast/node-alias %))) (ast/find-all stmt Expressions$CTE)))

(defn real-table-sources
  "`[alias table]` for each source of `scope` that is a real table: a Table node with a name that, by its name or
  its alias, is not one of `cte-names`."
  [^Scope scope cte-names]
  (for [[source-alias source] (.sources scope)
        :when (instance? Expressions$Table source)
        :let  [table-name (ast/node-name source)]
        :when (and (seq table-name)
                   (not (contains? cte-names table-name))
                   (not (contains? cte-names source-alias)))]
    [source-alias source]))

(defn- scope-table-parts
  "`{alias [catalog schema table]}` for the sources of `scope` that are real tables, not CTEs."
  [scope cte-names]
  (into {}
        (for [[source-alias source] (real-table-sources scope cte-names)
              :let  [parts (table-parts source)]
              :when parts]
          [source-alias parts])))

(defn- unqualified-wildcard? [^Scope scope]
  (let [expression (.expression scope)]
    (and (instance? Expressions$Select expression)
         (some #(instance? Expressions$Star %) (ast/expressions expression)))))

(defn- scope-fields
  "The `[catalog schema table field]` references in `scope`, its unqualified `*` included."
  [^Scope scope cte-names]
  (let [alias->parts (scope-table-parts scope cte-names)]
    (concat
     (for [column (ast/find-all (.expression scope) Expressions$Column)
           :let   [column-name (ast/node-name column)
                   table-ref   (ast/text column "table")
                   parts       (cond
                                 (seq table-ref)          (get alias->parts table-ref)
                                 (= column-name "*")      nil
                                 (= 1 (count alias->parts)) (val (first alias->parts)))]
           :when  parts]
       (conj parts column-name))
     (when (unqualified-wildcard? scope)
       (for [parts (vals alias->parts)]
         (conj parts "*"))))))

(defn- attribute-error
  "The error Python raises calling `method` on None."
  [method]
  (ast/python-error "AttributeError" (str "'NoneType' object has no attribute '" method "'")))

(defn referenced-fields
  "`[catalog schema table field]` of every field `sql` reads from a real table, sorted; `*` for a wildcard.
  Port of `referenced_fields`."
  [dialect sql]
  (let [stmt        (ast/parse-one sql dialect)
        ;; `build_scope`: the last scope `traverse_scope` yields, none for a statement that holds no query (a
        ;; DELETE without a subquery), which Python fails on.
        ^Scope root (or (last (Scope/traverseScope stmt)) (throw (attribute-error "traverse")))
        cte-names   (cte-names stmt)]
    (->> (.traverse root)
         (mapcat #(scope-fields % cte-names))
         distinct
         (sort-by sort-key)
         vec)))
