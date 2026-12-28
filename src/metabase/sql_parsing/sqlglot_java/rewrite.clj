(ns metabase.sql-parsing.sqlglot-java.rewrite
  "Rewrites that return SQL: `add_into_clause`, `add_insert_clause` and `replace_names`."
  (:require
   [clojure.string :as str]
   [metabase.sql-parsing.sqlglot-java.ast :as ast]
   [metabase.sql-parsing.sqlglot-java.references :as references]
   [metabase.sql-parsing.sqlglot-java.statements :as statements])
  (:import
   (com.metabase.sqlglot.expressions Expressions$Alias Expressions$Column Expressions$CTE Expressions$Delete
                                     Expressions$Dot Expressions$Final Expressions$From Expressions$Identifier
                                     Expressions$Insert Expressions$Join Expressions$Lock Expressions$Merge
                                     Expressions$Query Expressions$Select Expressions$SetOperation
                                     Expressions$Subquery Expressions$Table Expressions$TableAlias Expressions$Unnest
                                     Expressions$Update)
   (com.metabase.sqlglot.optimizer Scope)
   (java.util Collections IdentityHashMap Set)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- add-into-clause -------------------------------------------------

(defn- select-star-from ^com.metabase.sqlglot.expressions.Expr [table]
  (ast/create "Select" {"expressions" [(ast/create "Star")]
                        "from_"       (ast/create "From" {"this" table})}))

(defn- last-identifier
  "The last identifier of `table-name`, an identifier or a dotted name of any depth. Port of `_last_identifier`."
  [table-name]
  (if (instance? Expressions$Dot table-name)
    (recur (ast/arg table-name "expression"))
    table-name))

(defn- wrap-base-table
  "A self-UNION subquery that scans `table` once but strips any IDENTITY property inherited from it (see
  [[add-into-clause]]). Its alias is `table`'s alias or, without one, the last identifier of its name (the table part
  of `[srv].[erp].[dbo].[orders]`), quoted as it was, so a reserved word such as `[order]` keeps its brackets. Port of
  `_wrap_base_table`."
  [table]
  (let [table-alias (ast/copy (or (some-> (ast/arg table "alias") ast/this) (last-identifier (ast/this table))))
        bare-table  (ast/set-arg! (ast/copy table) "alias" nil)
        empty-side (ast/set-arg! (select-star-from (ast/copy bare-table))
                                 "where"
                                 (ast/create "Where" {"this" (ast/create "EQ" {"this"       (ast/create "Literal" {"this" "1" "is_string" false})
                                                                               "expression" (ast/create "Literal" {"this" "0" "is_string" false})})}))
        self-union (ast/create "Union" {"this"       (select-star-from (ast/copy bare-table))
                                        "expression" empty-side
                                        "distinct"   false})]
    (ast/create "Subquery" {"this"  self-union
                            "alias" (ast/create "TableAlias" {"this" table-alias})})))

(defn- parse-one-nonempty
  "[[ast/parse-one]] of `sql` with its empty statements dropped (stray semicolons, and the comments the parser
  attaches to a semicolon): the one statement, or a Block of the statements when several are left. Throws an
  [[ast/python-error]] named `ParseError`, an `ExceptionInfo` and not the parser's `ParseError` class, when none is
  left. Port of `_parse_one_nonempty`."
  [sql dialect]
  (let [stmts (ast/nonempty-statements (ast/parse sql dialect))]
    (case (count stmts)
      0 (throw (ast/python-error "ParseError" (str "No expression was parsed from '" sql "'")))
      1 (first stmts)
      (ast/create "Block" {"expressions" stmts}))))

(defn add-into-clause
  "`sql`, a SELECT, as a SQL Server `SELECT ... INTO table-name`, with every base table read through a self-UNION
  subquery so the new table does not inherit a source column's IDENTITY property. A set operation (UNION, INTERSECT,
  EXCEPT) takes the INTO in its first SELECT. Empty statements around the SELECT are skipped: stray semicolons
  (`;WITH ...`), and the comments the parser attaches to a semicolon, which are dropped, such as a comment after the
  final semicolon (`SELECT ...; -- done`) or before a leading semicolon. SQL with more than one non-empty statement is
  an error.

  A plain `SELECT ... INTO` copies a directly-projected IDENTITY column onto the new table, which later breaks an
  incremental append with SQL Server error 8101. The UNION's second branch is always empty and SQL Server elides it,
  so each table is still scanned once. CTEs, derived tables, table functions and `#`/`##` temp tables are left
  alone. A column that reached a wrapped table by a schema-qualified name loses the qualifier, since a derived table
  is only reachable by its alias. Port of `add_into_clause`."
  [dialect sql table-name]
  (let [stmt        (parse-one-nonempty sql dialect)
        ;; T-SQL takes the INTO of a set operation (UNION, INTERSECT, EXCEPT) in its first SELECT.
        into-select (loop [node stmt]
                      (if (instance? Expressions$SetOperation node)
                        (recur (ast/arg node "this"))
                        node))
        _           (when-not (instance? Expressions$Select into-select)
                      (throw (ast/python-error "ValueError"
                                               "SQL must be a SELECT statement, or a set operation whose first query is one")))
        cte-names   (references/cte-names stmt)
        ^Set seen   (Collections/newSetFromMap (IdentityHashMap.))]
    (doseq [^Scope scope (.traverse (Scope/build stmt))
            :let  [replacements (vec (for [[source-alias source] (references/real-table-sources scope cte-names)
                                           ;; A temp table has no IDENTITY lineage worth breaking, and its
                                           ;; derived-table alias would lose the prefix qualified columns keep.
                                           :when (and (empty? (references/temp-table-prefix source "this"))
                                                      (.add seen source))]
                                       [source source-alias]))]
            [table table-alias] replacements]
      (doseq [column (.sourceColumns scope table-alias)]
        (ast/set-arg! column "db" nil)
        (ast/set-arg! column "catalog" nil))
      (ast/replace! table (wrap-base-table table)))
    (ast/set-arg! into-select "into" (ast/create "Into" {"this" (ast/to-table table-name)}))
    (ast/sql stmt dialect)))

;;; ------------------------------------------------ add-insert-clause ------------------------------------------------

(defn add-insert-clause
  "`sql`, a query, as `INSERT INTO table-name <query>`. Any WITH clause of the query goes before INSERT INTO.
  Port of `add_insert_clause`."
  [dialect sql table-name]
  (let [stmt (ast/parse-one sql dialect)]
    (when-not (instance? Expressions$Query stmt)
      (throw (ast/python-error "ValueError" "SQL must be a SELECT statement")))
    (ast/sql (ast/create "Insert" {"this" (ast/to-table table-name) "expression" stmt}) dialect)))

;;; -------------------------------------------------- replace-names --------------------------------------------------

(defn- parse-identifier
  "`ident` read the way the dialect reads a column alias, `SELECT 1 AS <ident>`: the identifier node when that is one
  query selecting one aliased expression, and an unquoted alias reads back as all of `ident`. Else nil, for a name
  that is not one identifier (`x;y`, `x,y`, `x/*c*/`, a keyword, or a name that does not parse).
  Port of `parse_identifier`."
  [ident dialect]
  (when (seq ident)
    (let [stmt        (try (ast/parse-one (str "SELECT 1 AS " ident) dialect) (catch Exception _ nil))
          expressions (when (instance? Expressions$Select stmt) (ast/expressions stmt))
          alias-node  (when (and (= 1 (count expressions)) (instance? Expressions$Alias (first expressions)))
                        (ast/arg (first expressions) "alias"))]
      (when (and (instance? Expressions$Identifier alias-node)
                 (or (ast/quoted? alias-node) (= ident (ast/node-name alias-node))))
        alias-node))))

(defn- needs-quoting?
  "Whether the identifier `ident` must be quoted because it holds a dash or a space, or starts with a digit.
  Port of `needs_quoting`."
  [^String ident]
  (and (seq ident)
       (or (str/includes? ident "-")
           (str/includes? ident " ")
           (Character/isDigit (.charAt ident 0)))))

(defn- fold-key
  "The tuple of name parts `k`, with each name lower-cased."
  [k]
  (mapv #(if (string? %) (ast/lower %) %) k))

(defn- fold-keys
  "A case-insensitive view of `mapping`, whose keys are tuples of name parts. Keys that differ only in case and map
  to different values have no single answer, so they are dropped: an exact match still finds them. Port of `fold_keys`."
  [mapping]
  (let [{:keys [folded ambiguous]}
        (reduce (fn [{:keys [folded] :as acc} [k v]]
                  (let [folded-key (fold-key k)]
                    (cond-> (assoc-in acc [:folded folded-key] v)
                      (and (contains? folded folded-key) (not= (get folded folded-key) v))
                      (update :ambiguous conj folded-key))))
                {:folded {} :ambiguous #{}}
                mapping)]
    (apply dissoc folded ambiguous)))

(defn- fold-lookup
  "Port of `fold_lookup`."
  [folded k]
  (get folded (fold-key k)))

(defn- part-matches?
  "Whether one part of a replacement key names the same thing as the reference's. A quoted reference part is case
  significant to the engine (Postgres \"Orders\" is not orders), so it matches only as written.
  Port of `part_matches` in `replace_names`."
  [key-part ref-part quoted?]
  (if (or (nil? key-part) (nil? ref-part))
    (and (nil? key-part) (nil? ref-part))
    (if quoted?
      (= key-part ref-part)
      (= (ast/lower key-part) (ast/lower ref-part)))))

(defn- stored-name
  "The name of the object that `written` refers to, in the case the database stores it. `unquoted-case` is how the
  database reads an unquoted name: \"lower\" for one that folds its ASCII letters to lower case, \"exact\" for one
  that takes it as written. Port of `_stored_name`."
  [written quoted? unquoted-case]
  (if (and (seq written) (= unquoted-case "lower") (not quoted?))
    (str/replace written #"[A-Z]+" ast/lower)
    written))

(defn- find-table-replacement
  "The replacement for the table `[db schema table]`, most specific key shape first. Each shape is tried as written
  before it is tried part by part, so an exact key wins, and keys that differ only in the case of an unquoted part
  answer nothing rather than one of them arbitrarily. With an `unquoted-case`, only a key that is the stored name of the
  reference matches, see [[stored-name]]. Port of `_find_table_replacement`."
  ([table-map db schema table quoted]
   (find-table-replacement table-map db schema table quoted nil))
  ([table-map db schema table quoted unquoted-case]
   (let [[db schema table] (map #(stored-name %1 %2 unquoted-case) [db schema table] quoted)
         shapes            [[db schema table] [nil schema table] [nil nil table]]]
     (or (some #(not-empty (get table-map %)) shapes)
         (when-not unquoted-case
           (some (fn [shape]
                   (let [matched (for [[map-key v] table-map
                                       :when (every? true? (map part-matches? map-key shape quoted))]
                                   v)]
                     (when (seq matched)
                       (if (apply = matched) (first matched) ::ambiguous))))
                 shapes))))))

(defn- quoted-parts
  "Which parts of a table reference the query quoted, in replacement-key order.
  Port of `quoted_parts` in `replace_names`."
  [node table-arg]
  (mapv #(ast/quoted? (ast/arg node %)) ["catalog" "db" table-arg]))

(defn- set-identifier!
  "Set `arg` of `node` to the identifier `ident-name`: quoted if the identifier it replaces was, if `ident-name`
  comes quoted, or if it needs quoting. The comments the parser attached to the old identifier move to the new one.

  A name that is not one identifier is quoted whole, so it can only ever be read back as that one name. sql_tools.py
  instead raises for some such names (`x;y`) and writes others into the SQL as they are (`x,y`).
  Port of `set_identifier` in `replace_names`."
  [node arg ident-name dialect]
  (let [parsed      (parse-identifier ident-name dialect)
        was-quoted? (ast/quoted? parsed)
        ;; The parser keeps the schema that T-SQL's `db..orders` leaves out as "", not as an identifier.
        original    (when-not (string? (ast/arg node arg)) (ast/arg node arg))
        quoted?     (or (ast/quoted? original)
                        (nil? parsed)
                        was-quoted?
                        (needs-quoting? ident-name))
        identifier  (ast/identifier (if was-quoted? (ast/node-name parsed) ident-name) quoted?)]
    (ast/set-arg! node arg (cond->> identifier original (ast/copy-comments! original)))))

(defn- replace-table!
  "Apply a table replacement to the name parts `node` keeps under `catalog`, `db` and `table-arg`. A string renames
  the table; a `{db? schema? table?}` map sets each part it names, and a nil db or schema clears that qualifier.
  Port of `replace_table` in `replace_names`."
  [node replacement table-arg dialect]
  (let [replacement (if (string? replacement) {"table" replacement} replacement)]
    (doseq [[k arg] [["db" "catalog"] ["schema" "db"] ["table" table-arg]]]
      (cond
        (seq (get replacement k))
        (set-identifier! node arg (get replacement k) dialect)

        (and (not= k "table") (contains? replacement k) (nil? (get replacement k)))
        (ast/set-arg! node arg nil)))))

(defn- ordered-entries
  "`entries` as a map would hold them in insertion order: a repeated key keeps its first place and its last value."
  [entries]
  (let [values (into {} entries)]
    (mapv (fn [k] [k (get values k)]) (distinct (map first entries)))))

(defn- usable [replacement]
  (when (and (not= replacement ::ambiguous) (seq replacement))
    replacement))

;; The expressions whose tables a column inside them can name. Port of `_SCOPES`.
(def ^:private scope-classes
  [Expressions$Select Expressions$Insert Expressions$Update Expressions$Delete Expressions$Merge])

(defn- scope? [node]
  (ast/instance-of-any? scope-classes node))

(defn- enclosing-scope
  "The innermost of [[scope-classes]] around `node`, or nil."
  [node]
  (first (filter scope? (rest (take-while some? (iterate ast/parent node))))))

(defn- derived-table?
  "Whether `node` is a query in parentheses that its parent reads as a table. False for a lateral one, and for the
  parentheses of `FROM (a JOIN b ON a.id = b.id)`."
  [node]
  (let [parent (ast/parent node)]
    (and (instance? Expressions$Subquery node)
         (ast/instance-of-any? [Expressions$From Expressions$Join] parent)
         (identical? node (ast/this parent))
         (instance? Expressions$Query (first (drop-while #(instance? Expressions$Subquery %)
                                                         (iterate ast/this node)))))))

(defn- visible-scopes
  "Each of [[scope-classes]] around `node` whose tables a name at `node` can refer to, innermost first. A CTE, a
  derived table that is not lateral, the query of an INSERT and the source of a MERGE do not see the tables of the
  query they stand in. Port of `_visible_scopes`."
  [node]
  (loop [node node, hidden? false, scopes []]
    (let [parent  (ast/parent node)
          hidden? (or hidden?
                      (instance? Expressions$CTE node)
                      (derived-table? node)
                      (and (instance? Expressions$Insert parent) (identical? node (ast/arg parent "expression")))
                      (and (instance? Expressions$Merge parent) (identical? node (ast/arg parent "using"))))]
      (cond
        (nil? parent)   scopes
        (scope? parent) (recur parent false (cond-> scopes (not hidden?) (conj parent)))
        :else           (recur parent hidden? scopes)))))

(defn- rewrite-statement
  "Port of `rewrite` and `rename_fn` in `replace_names`."
  [stmt {:keys [schemas folded-schemas table-map column-map unquoted-case]} dialect]
  ;; `exposed` holds what a column qualifier without a schema can name in each scope: scope -> folded name -> the
  ;; replacement, or nil, of each table or alias of that name.
  (let [exposed             (IdentityHashMap.)
        ;; The name under `arg` of `node`, equal for two names that refer to the same thing.
        folded-name         (fn [node arg]
                              (let [written (ast/text node arg)]
                                (if unquoted-case
                                  (stored-name written (ast/quoted? (ast/arg node arg)) unquoted-case)
                                  (ast/lower written))))
        expose!             (fn [node exposed-name replacement]
                              (let [scope (enclosing-scope node)]
                                (.put exposed scope (update (.get exposed scope) exposed-name
                                                            (fnil conj []) replacement))))
        ;; Make the name under `arg` of `node`, which has no schema, follow the table it refers to: that of the
        ;; innermost query that has the name, unless it has it twice, with different replacements.
        rename-unqualified! (fn [node arg]
                              (let [written     (folded-name node arg)
                                    named       (some #(get (.get exposed %) written) (visible-scopes node))
                                    replacement (when (and (seq named) (apply = named))
                                                  (first named))
                                    new-name    (if (map? replacement) (get replacement "table") replacement)]
                                (when (seq new-name)
                                  (set-identifier! node arg new-name dialect))))
        tables              (vec (ast/find-all stmt Expressions$Table))
        ;; `FOR UPDATE OF o` names a table or an alias of the query's FROM, as a column qualifier does.
        lock-target?        #(instance? Expressions$Lock (ast/parent %))]
    (doseq [table-alias (ast/find-all stmt Expressions$TableAlias)
            :let        [alias-name (ast/node-name table-alias)
                         parent     (ast/parent table-alias)]
            :let        [columns (ast/arg table-alias "columns")]]
      (cond
        (and (seq alias-name) (not (instance? Expressions$CTE parent)))
        (expose! parent (folded-name table-alias "this") nil)

        ;; BigQuery keeps the alias of `UNNEST(e.kpis) AS kpi` as its column.
        (and (empty? alias-name) (instance? Expressions$Unnest parent) (seq columns))
        (expose! parent (folded-name (first columns) "this") nil)))
    ;; Mutated in place, not through a transform whose copy detaches a node from its parents: a CTE only shadows a
    ;; table for the query that declares it, which is a question about ancestors.
    (doseq [table (remove lock-target? tables)]
      (let [db         (not-empty (ast/text table "catalog"))
            schema     (ast/text table "db")
            table-name (ast/node-name table)
            new-schema (when (seq schema)
                         (or (not-empty (get schemas schema)) (fold-lookup folded-schemas [schema])))]
        (when (seq new-schema)
          (set-identifier! table "db" new-schema dialect))
        ;; The parser keeps the prefix of a T-SQL temp table out of its name, and `#orders` is not `orders`.
        (when (empty? (references/temp-table-prefix table "this"))
          ;; A CTE name shadows a real table of the same name, so an unqualified reference to one declared in an
          ;; enclosing query names the CTE and is left alone.
          ;; The schema is "" when the reference has none, as in sqlglot, so it only matches a key whose schema is ""
          ;; or, through the bare-table shape, one without a schema.
          (let [replacement (when-not (and (nil? db) (empty? schema)
                                           (contains? (references/shadowing-cte-names table dialect)
                                                      (references/resolved-name table dialect)))
                              (usable (find-table-replacement table-map db schema table-name
                                                              (quoted-parts table "this") unquoted-case)))]
            (when (empty? (ast/node-alias table))
              (expose! table (folded-name table "this") replacement))
            (when replacement
              (replace-table! table replacement "this" dialect))))))
    (doseq [lock-target (filter lock-target? tables)]
      (if (empty? (ast/text lock-target "db"))
        (rename-unqualified! lock-target "this")
        (when-let [replacement (usable (find-table-replacement table-map (not-empty (ast/text lock-target "catalog"))
                                                               (ast/text lock-target "db") (ast/node-name lock-target)
                                                               (quoted-parts lock-target "this") unquoted-case))]
          (replace-table! lock-target replacement "this" dialect))))
    (doseq [column (vec (ast/find-all stmt Expressions$Column))]
      (let [column-name (ast/node-name column)
            table-ref   (ast/text column "table")
            column-db   (ast/text column "db")]
        ;; A qualifier naming a replaced table follows the table. One without a schema follows the table it names in its
        ;; own query, and stays without one: BigQuery takes no dataset there. It may name an alias, a nested column or a
        ;; T-SQL temp table instead, which is left alone.
        (cond
          (empty? table-ref)
          nil

          (seq column-db)
          (when-let [replacement (usable (find-table-replacement table-map (not-empty (ast/text column "catalog"))
                                                                 column-db table-ref (quoted-parts column "table")
                                                                 unquoted-case))]
            (replace-table! column replacement "table" dialect))

          (empty? (references/temp-table-prefix column "table"))
          (rename-unqualified! column "table"))
        ;; A column key matches a column qualified by the key's table, or an unqualified column with any table. The
        ;; first matching key decides.
        (let [[_ new-column] (first (filter (fn [[[_ key-table key-column]]]
                                              (and (= (ast/lower key-column) (ast/lower column-name))
                                                   (or (empty? table-ref)
                                                       (= (ast/lower (or key-table "")) (ast/lower table-ref)))))
                                            column-map))]
          (when (seq new-column)
            (set-identifier! column "this" new-column dialect)))))
    (ast/sql stmt dialect)))

(defn- required
  "`(get m k)`, or the KeyError Python raises when `m` has no `k`."
  [m k]
  (if (contains? m k)
    (get m k)
    (throw (ast/python-error "KeyError" (str "'" k "'")))))

(defn- table-replacement-map
  "The `tables` of a replacements map as `[db schema table]` -> replacement. `db` is the catalog (BigQuery project,
  ClickHouse database), nil when the key names none. Port of `_table_map`."
  [replacements]
  (into {} (for [[k new-name] (get replacements "tables")]
             [[(get k "db") (get k "schema") (required k "table")] new-name])))

(defn replace-names
  "`sql` with the schema, table and column names in `replacements` replaced:

    {:schemas {old new}
     :tables  [[{:db? :schema? :table} new-name-or-parts] ...]
     :columns [[{:schema? :table? :column} new-name] ...]
     :unquoted_case \"lower\" or \"exact\", how the database reads an unquoted table name}

  with string keys, as `sql_tools.py` reads them. With an `:unquoted_case`, the keys of `:tables` are stored names, and
  match only the references that name them (see [[stored-name]]). Without it, an unquoted name matches a key in any case.
  Replacement values become identifiers, and one that is not a single identifier is quoted whole (see
  [[set-identifier!]]). Callers still pass system-generated names: the GraalPy backend does not quote them.
  Port of `replace_names`."
  [dialect sql replacements]
  (let [{:strs [schemas columns unquoted_case]} replacements
        schemas  (or schemas {})
        context  {:schemas        schemas
                  :unquoted-case  unquoted_case
                  :folded-schemas (fold-keys (map (fn [[k v]] [[k] v]) schemas))
                  :table-map      (table-replacement-map replacements)
                  ;; (schema table column) -> new name, in the order the keys came: the first matching key wins
                  :column-map     (ordered-entries (for [[k new-name] columns]
                                                     [[(get k "schema") (get k "table") (required k "column")] new-name]))}
        rewritten (mapv #(rewrite-statement % context dialect) (references/statements sql dialect))]
    (if (seq rewritten)
      (str/join "; " rewritten)
      sql)))

;;; --------------------------------------------------- swap-tables ---------------------------------------------------

(defn- original-offset
  "The offset in SQL of the character at `split-offset` of the same SQL after
  [[statements/split-placeholder-casts]] put a space at each offset of `inserts`, which are ascending.
  Port of `_original_offset`."
  [split-offset inserts]
  (- split-offset
     (count (filter true? (map-indexed (fn [k at] (< (+ (long at) (long k)) split-offset)) inserts)))))

(defn- split-quoted-paths
  "`[split added]`: `sql` for BigQuery with each `` `dataset.table` `` written as `` `dataset`.`table` ``, and the
  offsets in `split` of the backticks this added, ascending. The parser reads both forms as one table, and records
  where each part is only for the second. A name after AS is an alias, and stays as written. For any other dialect,
  `sql` and no offsets. Port of `_split_quoted_paths`."
  [^String sql dialect]
  (if-not (and (= dialect "bigquery") (str/includes? sql "`"))
    [sql []]
    (let [tokens (ast/tokenize sql dialect)
          dots   (vec (for [[[previous-type] [token-type text start end]] (map vector (cons nil tokens) tokens)
                            :when (and (= "IDENTIFIER" token-type)
                                       (str/includes? text ".")
                                       (every? seq (str/split text #"\." -1))
                                       (= text (subs sql (inc start) (dec end)))
                                       (not= "ALIAS" previous-type))
                            [i c] (map-indexed vector text)
                            :when (= \. c)]
                        (+ start 1 i)))
          sb     (StringBuilder. sql)]
      ;; Right to left, so the earlier offsets stay valid.
      (doseq [dot (rseq dots)]
        (.replace sb (int dot) (int (inc dot)) "`.`"))
      [(str sb) (into [] (comp (map-indexed (fn [i dot] [(+ dot (* 2 i)) (+ dot (* 2 i) 2)])) cat) dots)])))

(defn- given-offset
  "The offset in SQL of the character at `split-offset` of the same SQL after [[split-quoted-paths]] added a backtick
  at each offset of `added`. Port of `_given_offset`."
  [split-offset added]
  (- split-offset (count (take-while #(< % split-offset) added))))

(defn- located
  "`[start end]` of the text of `identifier` in `sql`, whose tokens are `token-spans`, `end` exclusive. Nil unless the
  parser recorded where it read `identifier` and `sql` holds one token there with the identifier's name, or, for a
  BigQuery name such as `my-project`, several tokens that spell it. `previous` is the span of the name part before
  `identifier`, or nil. Port of `_located`."
  [identifier ^String sql token-spans inserts previous]
  (when (instance? Expressions$Identifier identifier)
    (when-let [[start end] (ast/position identifier)]
      (let [start (original-offset start inserts)
            end   (original-offset end inserts)
            token (get token-spans start)
            ident (ast/node-name identifier)]
        (cond
          ;; The tokenizer reads the `1.` of BigQuery's `my-project-1.dataset` as a number, and the parser then gives
          ;; the dataset the place of the project.
          (and previous (= start (first previous)))
          (let [start            (inc (second previous))
                [text token-end] (get token-spans start)]
            (when (and text (= text ident))
              [start (inc token-end)]))

          (and token (str/includes? ident "-") (.startsWith sql ident (int start)))
          [start (+ start (count ident))]

          (= [ident end] token)
          [start (inc end)])))))

(defn- located-parts
  "`[start end]` of each name part that `node` holds under `args`, in the order of `args`. Nil unless each is located
  (see [[located]]), they follow one another in `sql`, and only a dot and whitespace stand between two of them.
  Port of `_located_parts`."
  [node args ^String sql token-spans inserts]
  (let [spans (reduce (fn [spans arg]
                        (conj spans (located (ast/arg node arg) sql token-spans inserts (peek spans))))
                      []
                      (filter #(some? (ast/arg node %)) args))]
    (when (and (every? some? spans)
               (every? (fn [[[_ previous-end] [next-start _]]]
                         (and (<= previous-end next-start)
                              ;; Python's `\s` matches every Unicode space, which `(?U)` makes Java's match
                              ;; too, and U+001C to U+001F, which Java's never matches.
                              (re-matches #"(?U)[\s\x1C-\x1F]*\.[\s\x1C-\x1F]*" (subs sql previous-end next-start))))
                       (partition 2 1 spans)))
      spans)))

(defn- only-parens
  "`[open close]`, the offsets of the two parentheses, for each `ONLY (name)` among `tokens`, each
  `[type text start end]`. Postgres reads it as `ONLY name`. Empty outside Postgres and Redshift.
  Port of `_only_parens`."
  [tokens dialect]
  (when (#{"postgres" "redshift"} dialect)
    (let [token-type (fn [i] (first (get tokens i)))]
      (for [i     (range (count tokens))
            :when (and (= "ONLY" (token-type i)) (= "L_PAREN" (token-type (inc i))))
            :let  [close (first (filter #(= "R_PAREN" (token-type %)) (range (+ i 2) (count tokens))))
                   ;; The parts of a name, a dot between each two.
                   inner (when close (map token-type (range (+ i 2) close)))]
            :when (and (odd? (count inner))
                       (every? true? (map-indexed (fn [n part]
                                                    (if (odd? n) (= "DOT" part) (not (#{"DOT" "L_PAREN"} part))))
                                                  inner)))]
        [(nth (get tokens (inc i)) 2) (nth (get tokens close) 2)]))))

(defn- blanked
  "`sql` with a space in place of the character at each of `offsets`. Port of `_blanked`."
  ^String [^String sql offsets]
  (let [sb (StringBuilder. sql)]
    (doseq [offset offsets]
      (.setCharAt sb (int offset) \space))
    (str sb)))

(defn- query-source?
  "Whether the Table node `table` stands where a query reads rows from: in FROM or a JOIN, where every dialect takes
  a table alias. The target of an INSERT, UPDATE, DELETE or MERGE does not. Port of `_query_source`."
  [table]
  (let [parent (ast/parent table)
        ;; ClickHouse's `FROM t FINAL` parses as a Final node around the table.
        parent (if (instance? Expressions$Final parent) (ast/parent parent) parent)]
    ;; The first table of a parenthesized join, `FROM (a JOIN b ON ...)`, parses as a Subquery around the table.
    (or (instance? Expressions$From parent) (instance? Expressions$Join parent)
        (instance? Expressions$Subquery parent))))

(defn- partition-clause?
  "Whether what the parser holds as the alias of `table` is Oracle's `PARTITION (...)` or `SUBPARTITION (...)` clause,
  which SQLGlot reads as an alias with a column list. Port of `_partition_clause`."
  [table dialect]
  (let [alias (ast/arg table "alias")]
    (boolean (and (= dialect "oracle")
                  alias
                  (seq (ast/arg alias "columns"))
                  (not (ast/quoted? (ast/this alias)))
                  (#{"partition" "subpartition"} (ast/lower (ast/node-name alias)))))))

(defn- swapped-name
  "The name that `node`, a table reference or a column whose qualifier names a table, takes under `replacement`, as
  SQL in `dialect`. `node` keeps the table's name under `table-arg`. Port of `_swapped_name`."
  [node table-arg replacement dialect]
  (let [swapped (ast/create "Table" (into {}
                                          (for [[arg to] [["catalog" "catalog"] ["db" "db"] [table-arg "this"]]
                                                :let     [part (ast/arg node arg)]
                                                :when    (instance? Expressions$Identifier part)]
                                            [to (ast/identifier (ast/node-name part) (ast/quoted? part))])))]
    (replace-table! swapped replacement "this" dialect)
    (ast/sql swapped dialect)))

(defn- refusal [reason detail]
  {:refusal {:reason reason :reason_detail detail}})

(def ^:private pg-reserved-words
  "The words Postgres takes as a table name after a schema's dot and not as a table alias: its reserved key words, and
  those it allows only as function or type names. The port's generator knows the reserved words of MySQL and Redshift,
  and has no list for Postgres. Port of `_PG_RESERVED_WORDS`."
  #{"all" "analyse" "analyze" "and" "any" "array" "as" "asc" "asymmetric" "authorization" "binary" "both" "case" "cast"
    "check" "collate" "collation" "column" "concurrently" "constraint" "create" "cross" "current_catalog"
    "current_date" "current_role" "current_schema" "current_time" "current_timestamp" "current_user" "default"
    "deferrable" "desc" "distinct" "do" "else" "end" "except" "false" "fetch" "for" "foreign" "freeze" "from" "full"
    "grant" "group" "having" "ilike" "in" "initially" "inner" "intersect" "into" "is" "isnull" "join" "lateral"
    "leading" "left" "like" "limit" "localtime" "localtimestamp" "natural" "not" "notnull" "null" "offset" "on" "only"
    "or" "order" "outer" "overlaps" "placing" "primary" "references" "returning" "right" "select" "session_user"
    "similar" "some" "symmetric" "system_user" "table" "tablesample" "then" "to" "trailing" "true" "union" "unique"
    "user" "using" "variadic" "verbose" "when" "where" "window" "with"})

(def ^:private duckdb-reserved-words
  "The words DuckDB takes as a table name after a schema's dot and not as a table alias, among those that the port's
  DuckDB generator leaves bare. Port of `_DUCKDB_RESERVED_WORDS`."
  #{"asc" "check" "desc" "describe" "end" "false" "group" "lambda" "null" "pivot" "pivot_longer" "pivot_wider" "show"
    "true" "unpivot"})

(def ^:private reserved-words
  "Per dialect, the words that its generator leaves bare and that [[table-alias]] quotes. Port of `_RESERVED_WORDS`."
  {"postgres" pg-reserved-words "duckdb" duckdb-reserved-words})

(def ^:private lower-folding-dialects
  "The dialects whose database folds an unquoted name to lower case."
  #{"postgres" "redshift"})

(defn- table-alias
  "The alias that names what the table name `identifier` names, which the SQL holds as `written`: `written`, or, when
  `identifier` is an unquoted word that `dialect` reserves, or an unquoted BigQuery name with a dash, which only a
  table's own name may have, the word quoted, in the case the database folds an unquoted name to.
  Port of `_table_alias`."
  [identifier written dialect]
  (if (ast/quoted? identifier)
    written
    (let [ident-name (ast/node-name identifier)
          folded     (cond-> ident-name (lower-folding-dialects dialect) ast/lower)
          reserved?  (or (str/includes? ident-name "-")
                         (contains? (get reserved-words dialect #{}) (ast/lower ident-name)))
          ;; The generator also quotes a word its own dialect reserves.
          alias      (ast/sql (ast/identifier folded reserved?) dialect)]
      (if (= alias folded) written alias))))

(defn- not-located [label]
  (refusal "reference-not-located" label))

(defn- table-edit
  "For the table reference `table`, which `replacement` replaces: `{:edit [start end text]}`, with
  `:alias [name replacement]`, the name lower-cased, when the reference takes its table name as its alias, or
  `{:refusal result}`. `renamed` holds the table names whose references take no alias. `suffix-end` gives, for the
  offset after a table name, the offset after what follows the name and comes before an alias."
  [table replacement renamed ^String sql token-spans inserts dialect suffix-end]
  (let [spans (when (empty? (references/temp-table-prefix table "this"))
                (located-parts table ["catalog" "db" "this"] sql token-spans inserts))]
    (if-not spans
      (not-located (str/join "." (remove nil? (references/table-parts table))))
      (let [[name-start name-end] (peek spans)
            table-name            (ast/lower (ast/node-name table))
            aliased?              (and (nil? (ast/arg table "alias")) (not (contains? renamed table-name)))
            end                   (if aliased? (suffix-end name-end) name-end)]
        (cond-> {:edit [(ffirst spans)
                        end
                        (cond-> (swapped-name table "this" replacement dialect)
                          ;; Oracle takes no AS before a table alias.
                          aliased? (str (subs sql name-end end)
                                        (if (= dialect "oracle") " " " AS ")
                                        (table-alias (ast/this table) (subs sql name-start name-end) dialect)))]}
          aliased? (assoc :alias [table-name replacement]))))))

(defn- qualifier-edit
  "For `column`, whose qualifier names a table that `replacement` replaces: `{:edit [start end text]}`, or
  `{:refusal result}`. When `renamed?`, the qualifier becomes the replacement's name; otherwise it loses its schema,
  for the alias its table took, and the table name is written as [[table-alias]] writes it."
  [column replacement renamed? ^String sql token-spans inserts dialect]
  (if-let [spans (located-parts column ["catalog" "db" "table"] sql token-spans inserts)]
    (let [[name-start name-end] (peek spans)]
      {:edit (if renamed?
               [(ffirst spans) name-end (swapped-name column "table" replacement dialect)]
               [(ffirst spans)
                name-end
                (table-alias (ast/arg column "table") (subs sql name-start name-end) dialect)])})
    (not-located (str/join "." (filter seq (map #(ast/text column %) ["catalog" "db" "table"]))))))

(defn- statement-edits
  "The [[table-edit]] and [[qualifier-edit]] results for the statement `stmt` of `sql`, and an edit or a refusal for
  each lock target with a renamed name. `suffix-end` is as for [[table-edit]], and `unquoted-case` as for
  [[find-table-replacement]]."
  [stmt table-map unquoted-case ^String sql token-spans inserts dialect suffix-end aliasing?]
  (let [replaced    (vec (for [table (references/table-references stmt dialect)
                               :let  [replacement (usable (find-table-replacement
                                                           table-map
                                                           (not-empty (ast/text table "catalog"))
                                                           (ast/text table "db")
                                                           (ast/node-name table)
                                                           (quoted-parts table "this")
                                                           unquoted-case))]
                               :when replacement]
                           [table replacement]))
        table-name  #(ast/lower (ast/node-name %))
        partition?  #(partition-clause? % dialect)
        unaliased   (filterv (fn [[table _]] (or (nil? (ast/arg table "alias")) (partition? table))) replaced)
        ;; The table names, lower-cased, of the references that are given no alias. An alias on another reference of
        ;; that name would take over the qualifiers that name this one.
        renamed     (into #{}
                          (comp (remove (fn [[table _]]
                                          (and aliasing? (query-source? table) (not (partition? table)))))
                                (map (comp table-name first)))
                          unaliased)
        ;; What else a qualifier with a renamed name could name: an alias, a CTE, or a table that is not replaced.
        other-names (delay
                      (into (into #{} (map table-name) (ast/find-all stmt Expressions$TableAlias))
                            (comp (filter #(nil? (ast/arg % "alias")))
                                  (remove (fn [table] (some #(identical? table (first %)) replaced)))
                                  (remove #(instance? Expressions$Lock (ast/parent %)))
                                  (map table-name))
                            (ast/find-all stmt Expressions$Table)))
        ;; The distinct replacements of the references that are given no alias, by table name lower-cased.
        unaliased-replacements (delay (update-vals (group-by (comp table-name first) unaliased)
                                                   #(distinct (map second %))))
        ;; For a renamed name that stands alone as a column qualifier or a lock target: `edit` of its replacement, or
        ;; a refusal.
        renamed-edit (fn [renamed-name edit]
                       (if (contains? @other-names renamed-name)
                         (refusal "unaliased-name-reused" renamed-name)
                         (let [candidates (get @unaliased-replacements renamed-name)]
                           (if (next candidates)
                             (refusal "ambiguous-table-name" renamed-name)
                             (edit (first candidates))))))]
    (concat
     (for [[table replacement] replaced]
       (table-edit table replacement renamed sql token-spans inserts dialect suffix-end))
     (for [column (ast/find-all stmt Expressions$Column)
           :let   [qualifier (ast/lower (ast/text column "table"))
                   renamed?  (contains? renamed qualifier)
                   result    (cond
                               (empty? qualifier)
                               nil

                               (seq (ast/text column "db"))
                               (when-let [replacement (usable (find-table-replacement
                                                               table-map
                                                               (not-empty (ast/text column "catalog"))
                                                               (ast/text column "db")
                                                               (ast/text column "table")
                                                               (quoted-parts column "table")
                                                               unquoted-case))]
                                 (qualifier-edit column replacement (or renamed? (not aliasing?))
                                                 sql token-spans inserts dialect))

                               ;; A qualifier without a schema that names an aliased table names it as the alias
                               ;; does, and stays as written.
                               (not renamed?)
                               nil

                               :else
                               (renamed-edit qualifier
                                             #(qualifier-edit column % true sql token-spans inserts dialect)))]
           :when  result]
       result)
     ;; A lock target names a table as its query's FROM shows it. A renamed table has no alias there.
     (for [lock   (ast/find-all stmt Expressions$Lock)
           target (ast/expressions lock)
           :when  (and (instance? Expressions$Table target)
                       (empty? (ast/text target "db"))
                       (contains? renamed (table-name target)))]
       (renamed-edit (table-name target)
                     (fn [replacement]
                       (if-let [[[start end]] (located-parts target ["this"] sql token-spans inserts)]
                         {:edit [start end (swapped-name target "this" replacement dialect)]}
                         (not-located (ast/node-name target)))))))))

(defn swap-tables
  "`sql` with each table reference that [[replace-names]] would replace under the `tables` and `unquoted_case` of
  `replacements` written as its replacement, and every other character as given: `{:sql ...}`, or
  `{:reason ... :reason_detail ...}` when a reference cannot be replaced in the text. Nothing in `sql` is
  reconstructed from the parsed tree: the tree only says where each name is.

  `alias?` in `replacements`, true by default, says whether a replaced reference can be given an alias.

  What changes in the text:
  - The whole name of a replaced reference becomes the name [[replace-names]] would give it.
  - When `alias?` is true, a replaced reference in FROM or a JOIN that has no alias takes its own table name, as
    written, as its alias, so that column qualifiers naming the table resolve as they did.
  - When `alias?` is true, a column qualifier that names a replaced table with its schema loses the schema. When
    `alias?` is false, the qualifier becomes the replacement's name instead.
  - An unquoted table name that the dialect reserves is quoted where it becomes an alias or loses its schema, in the
    case the database folds it to.
  - A replaced reference that has no alias and is not in FROM or a JOIN, such as the table an INSERT, UPDATE or
    DELETE writes, becomes the replacement's name with no alias, since not every dialect takes one there. Its table
    name is then called renamed. In that statement, no other unaliased reference to a table of that name takes an
    alias, and each column qualifier that names it becomes the replacement's name, unquoted even for a reserved word.
    When `alias?` is false, a replaced reference in FROM or a JOIN that has no alias is treated the same way.
  - On Oracle, a replaced reference with a `PARTITION (...)` or `SUBPARTITION (...)` clause and no alias is also
    given no alias, and its table name is renamed.

  A name after a lock's `OF`, as in `FOR UPDATE OF orders`, stays as written: it names the table as FROM shows it.
  A renamed name there becomes the replacement's name, as a column qualifier does.

  A BigQuery name in one pair of backticks, `` `dataset.orders` ``, is replaced as `` `dataset`.`orders` `` is.

  Reasons: `\"reference-not-located\"`, detail the table, or nil when two replaced spans overlap (the parser recorded
  no position for a name part, the text there is not that name, something other than a dot stands between two parts,
  or the reference is a T-SQL `#` temp table); `\"ambiguous-table-name\"`, detail the table name (a column
  qualifier without a schema has a renamed name that two replaced tables with different replacements have, or, when
  `alias?` is true, two references in FROM or a JOIN without an alias have the same table name and different
  replacements); and `\"unaliased-name-reused\"`, detail the table name (a column qualifier without a schema, or a lock
  target, has a renamed name that the statement also gives to an alias, a CTE or a table that is not replaced). A
  `replacements` holding `schemas` or `columns` is a ValueError. Port of `swap_tables`."
  [dialect ^String given replacements]
  (when (or (seq (get replacements "schemas")) (seq (get replacements "columns")))
    (throw (ast/python-error "ValueError" "swap_tables replaces tables only")))
  (let [table-map   (table-replacement-map replacements)
        unquoted-case (get replacements "unquoted_case")
        ;; Every offset below is one in the split SQL, until the edits are applied to the SQL as given.
        [^String sql added] (split-quoted-paths given dialect)
        added?      (set added)
        inserts     (statements/placeholder-cast-offsets sql dialect)
        token-spans (ast/token-spans sql dialect)
        tokens      (ast/tokenize sql dialect)
        ;; The token after each token, by the offset after the earlier token's last character.
        following   (into {} (map (fn [[_ _ _ end] after] [end after]) tokens (rest tokens)))
        only-parens (only-parens tokens dialect)
        only-closes (into #{} (map second) only-parens)
        ;; An inheritance star, `orders*`, and the parenthesis that closes `ONLY (orders)` come before the alias.
        suffix-end  (fn [name-end]
                      (let [[token-type _ start end] (get following name-end)]
                        (if (or (= "STAR" token-type) (contains? only-closes start))
                          end
                          name-end)))
        ;; The parse reads `ONLY name` where the text has `ONLY (name)`: no offset moves.
        parsed-sql  (blanked sql (mapcat identity only-parens))
        results     (vec
                     (for [stmt   (references/statements (statements/split-placeholder-casts parsed-sql dialect) dialect)
                           result (statement-edits stmt table-map unquoted-case sql token-spans inserts dialect
                                                   suffix-end (get replacements "alias?" true))]
                       result))
        ambiguous   (first (sort (for [[table-name aliases] (group-by first (keep :alias results))
                                       :when (< 1 (count (distinct (map second aliases))))]
                                   table-name)))
        edits       (sort (keep :edit results))]
    (or (some :refusal results)
        (when ambiguous
          {:reason "ambiguous-table-name" :reason_detail ambiguous})
        (let [sb (StringBuilder.)
              last-end (reduce (fn [last-end [start end text]]
                                 ;; An edit from or to an added backtick would take a part of a name in one pair
                                 ;; of backticks.
                                 (if (or (< start last-end) (added? start) (added? (dec end)))
                                   (reduced nil)
                                   (do (.append sb given
                                                (int (given-offset last-end added))
                                                (int (given-offset start added)))
                                       (.append sb ^String text)
                                       end)))
                               0
                               edits)]
          (if last-end
            {:sql (str (.append sb given (int (given-offset last-end added)) (int (count given))))}
            (:refusal (not-located nil)))))))
