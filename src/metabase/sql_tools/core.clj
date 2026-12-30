(ns metabase.sql-tools.core
  "Public API for sql-tools SQL parsing functionality.

   This namespace provides parser-agnostic functions that delegate to the
   configured backend (Macaw or SQLGlot) via multimethods."
  (:require
   [metabase.sql-parsing.core :as sql-parsing]
   [metabase.sql-tools.common :as common]
   [metabase.sql-tools.interface :as interface]
   [metabase.sql-tools.metrics :as metrics]
   [metabase.sql-tools.settings :as sql-tools.settings]
   [metabase.sql-tools.sqlglot.core :as sqlglot]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [potemkin :as p]))

;;; -------------------------------------------------- Schemas --------------------------------------------------

(mr/def ::table-spec
  "Schema for table identifier used in replacements. `:db` is the top-level qualifier for
  drivers that emit one (BigQuery project, ClickHouse database)."
  [:map {:closed true}
   [:table :string]
   [:schema {:optional true} [:maybe :string]]
   [:db {:optional true} [:maybe :string]]])

(mr/def ::column-spec
  "Schema for column identifier used in replacements."
  [:map {:closed true}
   [:column :string]
   [:table {:optional true} [:maybe :string]]
   [:schema {:optional true} [:maybe :string]]
   [:db {:optional true} [:maybe :string]]])

(mr/def ::table-replacement-value
  "Schema for table replacement target - can be a string or a map with schema/table/db."
  [:or
   :string
   [:map {:closed true}
    [:schema {:optional true} [:maybe :string]]
    [:table {:optional true} [:maybe :string]]
    [:db {:optional true} [:maybe :string]]]])

(mr/def ::replacements
  "Schema for replace-names replacements map."
  [:map {:closed true}
   [:schemas {:optional true} [:map-of :string :string]]
   [:tables {:optional true} [:map-of ::table-spec ::table-replacement-value]]
   [:columns {:optional true} [:map-of ::column-spec :string]]])

(mr/def ::replace-names-opts
  "Schema for replace-names options."
  [:map {:closed true}
   [:allow-unused? {:optional true} :boolean]
   [:unquoted-case {:optional true} [:maybe [:enum :lower :exact]]]])

(mr/def ::swap-tables-opts
  "Schema for swap-tables options."
  [:map {:closed true}
   [:alias? {:optional true} :boolean]])

(mr/def ::simple-query-result
  "Schema for simple-query? return value."
  [:map
   [:is_simple :boolean]
   [:reason {:optional true} :string]])

;; Re-export multimethod vars so implementations can use sql-tools/foo-impl
(p/import-vars
 [interface
  returned-columns-impl
  referenced-tables-impl
  referenced-fields-impl
  field-references-impl
  validate-query-impl
  replace-names-impl
  referenced-tables-raw-impl
  simple-query?-impl
  add-into-clause-impl
  add-insert-clause-impl])

(mu/defn returned-columns :- [:sequential :map]
  "Return appdb columns for the `native-query`."
  [driver :- :keyword
   native-query :- :metabase.lib.schema/native-only-query]
  (let [parser (sql-tools.settings/current-parser-backend)]
    (metrics/with-operation-timing [parser "returned-columns"]
      (interface/returned-columns-impl parser driver native-query))))

(mu/defn referenced-tables :- [:set :map]
  "Return the tables and transforms the `native-query` references, keeping each name that matches neither as
  `{:unresolved-table spec}`."
  [driver :- :keyword
   native-query :- :metabase.lib.schema/native-only-query]
  (let [parser (sql-tools.settings/current-parser-backend)]
    (metrics/with-operation-timing [parser "referenced-tables"]
      (interface/referenced-tables-impl parser driver native-query))))

(mu/defn referenced-fields :- [:set :map]
  "Return appdb fields referenced (used) by the `native-query`.

  This includes fields in SELECT, WHERE, JOIN ON, GROUP BY, ORDER BY, etc.
  Returns a set of :metadata/column maps."
  [driver :- :keyword
   native-query :- :metabase.lib.schema/native-only-query]
  (let [parser (sql-tools.settings/current-parser-backend)]
    (metrics/with-operation-timing [parser "referenced-fields"]
      (interface/referenced-fields-impl parser driver native-query))))

(mu/defn field-references :- :metabase.sql-tools.macaw.references/field-references
  "Return field references for SQL string.

  Returns a map with:
  - :used-fields - set of field specs
  - :returned-fields - vector of field specs
  - :errors - set of validation errors"
  [driver :- :keyword
   sql-string :- :string]
  (let [parser (sql-tools.settings/current-parser-backend)]
    (metrics/with-operation-timing [parser "field-references"]
      (interface/field-references-impl parser driver sql-string))))

(mu/defn validate-query :- [:set :map]
  "Validate native query. Returns a set of validation errors (empty set if valid)."
  [driver :- :keyword
   native-query :- :metabase.lib.schema/native-only-query]
  (let [parser (sql-tools.settings/current-parser-backend)]
    (metrics/with-operation-timing [parser "validate-query"]
      (interface/validate-query-impl parser driver native-query))))

(mu/defn replace-names :- :string
  "Replace schema, table, and column names in a SQL query.

   `replacements` is a map with optional keys:
   - :schemas  - map of old schema name -> new schema name
   - :tables   - map of old table name -> new table name
   - :columns  - map of {:table t :column c} -> new column name

   `opts` is an optional map with:
   - :allow-unused? - if true, don't error when a replacement isn't used
   - :unquoted-case - how the database reads an unquoted table name: `:lower` when it folds the name to lower case,
     `:exact` when it takes the name as written. The keys of `:tables` are then the names that the database stores, and
     each matches only the references that name it. Without this option, an unquoted name matches a key in any case.
     The Macaw backend ignores it.

   Returns the modified SQL string.

   SECURITY: Replacement values are injected into the SQL AST as identifier names
   without sanitization. Callers MUST ensure replacement values are system-generated
   (e.g., workspace isolation schema names, database metadata). Never pass
   user-controlled input as replacement values."
  ([driver :- [:maybe :keyword]
    sql-string :- :string
    replacements :- ::replacements]
   (replace-names driver sql-string replacements {}))
  ([driver :- [:maybe :keyword]
    sql-string :- :string
    replacements :- ::replacements
    opts :- ::replace-names-opts]
   (let [parser (sql-tools.settings/current-parser-backend)]
     (metrics/with-operation-timing [parser "replace-names"]
       (interface/replace-names-impl parser driver sql-string replacements opts)))))

(mu/defn referenced-tables-raw :- [:sequential ::table-spec]
  "Given a driver and SQL string, return table references. With `:fail-on-parse-error?`, propagate
  parse errors instead of treating them as an empty set of references."
  ([driver :- :keyword
    sql-str :- [:maybe :string]]
   (referenced-tables-raw driver sql-str {}))
  ([driver :- :keyword
    sql-str :- [:maybe :string]
    opts :- [:map {:closed true}
             [:fail-on-parse-error? {:optional true} :boolean]]]
   (let [parser (sql-tools.settings/current-parser-backend)]
     (metrics/with-operation-timing [parser "referenced-tables-raw"]
       (interface/referenced-tables-raw-impl parser driver sql-str opts)))))

(mu/defn simple-query? :- ::simple-query-result
  "Check if SQL string is a simple SELECT (no LIMIT, OFFSET, or CTEs).
  Used by Workspaces to determine if automatic checkpoints can be inserted.

  Returns a map with:
  - `:is_simple` - boolean indicating if query is simple
  - `:reason` - string explaining why query is not simple (when false)"
  [sql-string :- :string]
  (let [parser (sql-tools.settings/current-parser-backend)]
    (metrics/with-operation-timing [parser "simple-query?"]
      (interface/simple-query?-impl parser sql-string))))

(mu/defn add-into-clause :- :string
  "Rewrite a SELECT, or a set operation (UNION, INTERSECT, EXCEPT) whose first query is a SELECT, into a SQL Server
  `SELECT ... INTO` statement, wrapping each base table in a self-UNION subquery so the created table doesn't inherit a
  source column's IDENTITY property. A set operation takes the INTO in its first SELECT.

  Transforms: 'SELECT * FROM products'
  Into:       'SELECT * INTO \"TABLE\" FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products'

  Used by SQL Server compile-transform, which requires SELECT INTO instead of CREATE TABLE AS SELECT;
  the self-UNION wrap prevents a later incremental append from hitting SQL Server error 8101."
  [driver :- :keyword
   sql :- :string
   table-name :- :string]
  (when-not (= driver :sqlserver)
    (throw (ex-info (str "add-into-clause is only supported for :sqlserver. It wraps each base table in a "
                         "self-UNION subquery to strip inherited IDENTITY columns. Before enabling another "
                         "driver, verify this does not cause a performance regression: some engines (e.g. "
                         "MySQL) may fully materialize the inner subquery instead of pushing the outer WHERE "
                         "down into it, so a filtered query over a large table would scan the whole table.")
                    {:driver driver})))
  (let [parser (sql-tools.settings/current-parser-backend)]
    (metrics/with-operation-timing [parser "add-into-clause"]
      (interface/add-into-clause-impl parser driver sql table-name))))

(mu/defn add-insert-clause :- :string
  "Make an INSERT INTO statement that inserts the result of `sql`, a SELECT, into `table-name`. If `sql` has a `WITH`
  clause, the `WITH` clause goes before `INSERT INTO`.

  Transforms: 'WITH c AS (SELECT 1 AS x) SELECT x FROM c'
  Into:       'WITH c AS (SELECT 1 AS x) INSERT INTO \"TABLE\" SELECT x FROM c'

  Used by SQL Server compile-insert, because SQL Server does not allow `INSERT INTO ... WITH`."
  [driver :- :keyword
   sql :- :string
   table-name :- :string]
  (let [parser (sql-tools.settings/current-parser-backend)]
    (metrics/with-operation-timing [parser "add-insert-clause"]
      (interface/add-insert-clause-impl parser driver sql table-name))))

(defn find-table-or-transform
  "Given a table and schema parsed from a native query, find the matching table or transform.
  Returns {:table table-id} or {:transform transform-id}, or nil."
  [driver database tables transforms spec]
  (common/find-table-or-transform driver database tables transforms spec))

(defn resolve-field
  "Resolve a field reference to one or more actual database fields.
  See [[metabase.sql-tools.common/resolve-field]] for details."
  [driver mp col-spec]
  (common/resolve-field driver mp col-spec))

(defn field-candidates
  "Every candidate column for `col-spec`, a `:single-column` field reference; [[resolve-field]] picks the first.
  See [[metabase.sql-tools.common/field-candidates]] for details."
  [driver mp col-spec]
  (common/field-candidates driver mp col-spec))

(def ^:private TranspilationResult
  [:map
   [:status [:enum :success :error :skipped]]
   [:reason {:optional true} [:enum :contains-templates :missing-dialect :multiple-statements]]
   [:error-message {:optional true} :string]
   [:transpiled-sql {:optional true} :string]])

(mu/defn transpile-sql :- TranspilationResult
  "Transpile sql from one dialect to another. Returns a map as per `TranspilationResult`."
  [sql :- :string
   from-dialect :- [:maybe :string]
   to-dialect :- [:maybe :string]]
  (interface/transpile-sql-impl (sql-tools.settings/current-parser-backend)
                                sql from-dialect to-dialect))

(defn sqlglot-backend
  "The current backend when it is one of [[metabase.sql-parsing.core/backends]], else `:sqlglot`. Statement checks
  always parse with sqlglot, so with Macaw selected they use the default sqlglot backend."
  []
  (let [backend (sql-tools.settings/current-parser-backend)]
    (if (sql-parsing/backends backend) backend :sqlglot)))

(defn sqlglot-parser
  "The sqlglot parser for [[sqlglot-backend]]."
  []
  (sql-parsing/parser (sqlglot-backend)))

(defn validate-executable-stmt
  "Whether `sql` is a single statement of `stmt-type` for `driver`'s dialect, for a caller that will
  **execute** the `:sql` the verdict carries: `\"read\"` = SELECT, `\"write\"` = INSERT, UPDATE, or
  DELETE, `\"read-only\"` = a read statement that also holds nothing that writes or locks anywhere in its
  tree (see [[read-only-select?]]).

  The `:sql` is reconstructed from the parsed AST, and only ever from `sql` itself — SQL that cannot be
  parsed as it stands (`driver` has no known dialect, or a literal list is large enough to risk the parser
  running out of memory) comes back `:verdict :unknown` rather than parsed in a collapsed form and vouched for in its
  original one. Only `:verdict :allowed` is permission to proceed.

  See [[metabase.sql-parsing.core/validate-executable-stmt]] for the verdict shape and the checks the `:sql` itself
  must pass, and [[classify-stmt]] for the same question asked by a caller that only needs a verdict."
  [driver sql stmt-type]
  (sql-parsing/validate-executable-stmt (sqlglot-parser) (sqlglot/driver->dialect driver) sql stmt-type))

(mu/defn swap-tables :- [:or
                         [:map {:closed true} [:sql :string]]
                         [:map {:closed true} [:reason :string] [:detail [:maybe :string]]]]
  "`sql` with each table reference that [[replace-names]] would replace under the `:tables` map `tables` written as
  its replacement, and every other character as given, as `{:sql swapped}`; or `{:reason reason :detail detail}` when
  a reference cannot be replaced in the text. `opts` takes `:alias?`, true by default. See
  [[metabase.sql-parsing.core/swap-tables]] for what changes and the reasons."
  ([driver :- :keyword
    sql    :- :string
    tables :- [:map-of ::table-spec ::table-replacement-value]]
   (swap-tables driver sql tables {}))
  ([driver :- :keyword
    sql    :- :string
    tables :- [:map-of ::table-spec ::table-replacement-value]
    opts   :- ::swap-tables-opts]
   (sql-parsing/swap-tables (sqlglot-parser) (sqlglot/driver->dialect driver) sql
                            {:tables (vec tables), :alias? (:alias? opts true)})))

(mu/defn ambiguous-comment :- [:maybe [:enum :lone-carriage-return :executable-comment :bare-dash-comment :nested-comment]]
  "The comment form in `sql` that the SQL parser and some database read differently, or nil when `sql` holds none.
  See [[metabase.sql-parsing.core/ambiguous-comment]] for the forms, and for which of them `driver`'s dialect has."
  [driver :- :keyword
   sql    :- :string]
  (sql-parsing/ambiguous-comment (sqlglot-parser) (sqlglot/driver->dialect driver) sql))

(mu/defn unparsed-commands :- [:sequential :string]
  "The command word of each statement, or part of one, in `sql` that the SQL parser keeps as text and lists no table
  for, in order; empty when `sql` holds none. See [[metabase.sql-parsing.core/unparsed-commands]]."
  [driver :- :keyword
   sql    :- :string]
  (sql-parsing/unparsed-commands (sqlglot-parser) (sqlglot/driver->dialect driver) sql))

(mu/defn statement-types :- [:sequential :string]
  "The sqlglot expression type of each statement in `sql`, in order, such as `\"Select\"`, `\"Insert\"` and
  `\"Drop\"`. See [[metabase.sql-parsing.core/statement-types]]."
  [driver :- :keyword
   sql    :- :string]
  (sql-parsing/statement-types (sqlglot-parser) (sqlglot/driver->dialect driver) sql))

(mu/defn referenced-tables-raw-with-catalog :- [:sequential ::table-spec]
  "The table references in `sql-str`, each with the catalog written before its schema under `:db`, nil when none is
  written. Names are as written, as [[referenced-tables-raw]] gives them. Parses with sqlglot whatever the parser
  backend, and throws when `sql-str` does not parse."
  [driver  :- :keyword
   sql-str :- :string]
  (mapv (fn [[catalog schema table]]
          {:db catalog :schema schema :table table})
        (sql-parsing/referenced-tables (sqlglot-parser) (sqlglot/driver->dialect driver) sql-str)))

(defn classify-stmt
  "Whether `sql` is a single statement of `stmt-type` for `driver`'s dialect, for a caller that only reads
  the verdict and never executes its `:sql`. Cheaper and more permissive about the dialect than
  [[validate-executable-stmt]]; do not execute the `:sql` it returns."
  [driver sql stmt-type]
  (sql-parsing/classify-stmt (sqlglot-parser) (sqlglot/driver->dialect driver) sql stmt-type))

(mr/def ::join-step-source
  [:map {:closed true}
   [:source [:enum :table :cte :derived]]
   [:table  [:maybe :string]]
   [:alias  [:maybe :string]]])

(mr/def ::join-step
  [:merge
   [:ref ::join-step-source]
   [:map [:strategy [:enum :inner-join :left-join :right-join :full-join :cross-join]]]])

(mr/def ::join-steps
  [:or
   [:map {:closed true}
    [:unsupported :keyword]
    [:from  {:optional true} [:ref ::join-step-source]]
    [:steps {:optional true} [:sequential [:ref ::join-step]]]
    [:unlisted-joins? {:optional true} [:= true]]]
   [:map {:closed true}
    [:from  [:merge [:ref ::join-step-source] [:map [:sql :string]]]]
    [:steps [:sequential [:merge [:ref ::join-step] [:map [:sql :string]]]]]
    [:unlisted-joins? {:optional true} [:= true]]]])

(mu/defn join-steps :- ::join-steps
  "The row-count queries of each join in `native-query`, a single SELECT, taken one join at a time.

  The `:from` map describes the FROM source, and its `:sql` counts that source's rows.
  Each of `:steps` describes one join, in query order.
  A step's `:sql` counts the rows of the FROM source joined with every join up to and including it.
  The WHERE clause, the WITH clause and everything else outside FROM and JOIN are left out.
  For an outer join the `:sql` returns a second count in the same row: the rows where that join found a match.

  A source's `:source` is `:table`, `:cte` or `:derived`.
  Its `:table` is the name of the table a `:table` source reads, normalized for `driver`, and nil for any other.
  Its `:alias` is the alias, or the table's name, normalized for `driver`.

  A query whose joins cannot be counted this way returns `{:unsupported reason}`.
  When its sources could be read, it also has its `:from` and `:steps`, without `:sql`.
  A result with no `:steps` has `:unlisted-joins? true` if the query has a join anywhere, such as inside a CTE or a
  branch of a UNION. The Macaw backend does not say.
  A query whose FROM or JOIN clauses read a CTE or a derived table is refused as `:non-table-source`: a step leaves out
  the WITH clause, and a derived table has no table id to report counts against.
  A comma or CROSS join is a `:cross-join` step, and is refused as `:comma-join` when the query has a WHERE clause.
  A query whose generated SQL would write or lock is refused as `:not-read-only`.
  The other reasons are `:set-operation`, `:not-a-select`, `:no-from`, `:nested-join`, `:unsupported-join`,
  `:unsupported-source`, `:parameters`, `:large-literal-list` and `:unparseable`.

  The `:sql` of an inner or cross join returns one count; that of a LEFT, RIGHT or FULL join returns the rows of the
  chain first and the matched rows second.

  With the Macaw backend, the steps are the ones the Transform Inspector built from Macaw's AST before sqlglot:
  every source is a `:table`, a query with a subquery source is refused as `:unsupported-source` without its sources,
  and a WITH clause is left out."
  [driver       :- :keyword
   native-query :- :metabase.lib.schema/native-only-query]
  (let [parser (sql-tools.settings/current-parser-backend)]
    (metrics/with-operation-timing [parser "join-steps"]
      (interface/join-steps-impl parser driver native-query))))

(mu/defn read-only-select? :- :boolean
  "Whether `sql` is exactly one plain query, a SELECT or a set operation of SELECTs, holding nothing known to write,
  lock or reach past the query: no `SELECT ... INTO`, no `FOR UPDATE` or `FOR SHARE`, no locking table hint, no
  data-modifying CTE body, no sequence advanced, no script transform, and no call to a built-in function that locks,
  waits or changes the session.
  Comments and a trailing semicolon are allowed.
  SQL that does not parse in `driver`'s dialect is not read-only, and neither is SQL too long to check or holding a
  literal list too large to parse whole.
  A function this does not name, a user-defined one included, passes when called by its name.
  Only the database's own permissions stop it.
  A call through Snowflake's `IDENTIFIER(...)` is refused whatever it names."
  [driver :- :keyword
   sql    :- :string]
  (= :allowed (:verdict (classify-stmt driver sql "read-only"))))

(mu/defn read-only-select-problem :- [:maybe [:map [:reason :keyword] [:detail [:maybe :string]]]]
  "Why `sql` is not a read-only select ([[read-only-select?]]), or nil when it is one.
  The `:reason` is one of `:multiple-statements`, `:not-a-select`, `:writes-or-locks`, `:statement-word`,
  `:session-function`, `:external-table`, `:sql-executing-function`, `:dynamic-function-call`,
  `:executable-comment`, `:bare-dash-comment`, `:backslash-quote`, `:lone-carriage-return`, `:unicode-identifier`,
  `:large-literal-list`, `:too-long` and `:unparseable`.
  For `:statement-word`, `:detail` is the word, and for `:session-function` and `:sql-executing-function` it is the
  function's name."
  [driver :- :keyword
   sql    :- :string]
  (let [{:keys [verdict reason detail]} (classify-stmt driver sql "read-only")]
    (when-not (= :allowed verdict)
      {:reason (keyword (or reason "unparseable"))
       :detail detail})))
