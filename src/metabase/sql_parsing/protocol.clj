(ns metabase.sql-parsing.protocol
  "The strongly-typed protocol implemented by the sqlglot SQL parsers (currently [[metabase.sql-parsing.graal]] and
  [[metabase.sql-parsing.sqlglot-java]]). Callers go through [[metabase.sql-parsing.core]], which owns the JVM-side
  pre/post-processing and invokes these methods on the implementation. Every parser throws [[call-failed-ex]] when a
  call fails.")

(set! *warn-on-reflection* true)

(defprotocol SqlParser
  "Dialect-aware SQL parsing via sqlglot. Each method implements the corresponding `sql_tools` function
  and returns Clojure data, except the SQL-rewriting methods
  ([[add-into-clause]], [[add-insert-clause]], [[replace-names]]) which return the rewritten SQL string. `dialect` is a sqlglot
  dialect string, or nil for sqlglot's default dialect."
  (referenced-tables [parser dialect sql]
    "Table references literally present in the SQL, as a vector of `[catalog schema table]` 3-tuples.")
  (referenced-fields [parser dialect sql]
    "Field references from actual database tables, as a vector of `[catalog schema table field]`
    4-tuples (wildcards as `\"*\"`).")
  (simple-query [parser dialect sql]
    "Whether the SQL is a simple SELECT without LIMIT, OFFSET, or CTEs. Returns a keywordized
    `{:is_simple ...}` map with a `:reason` when false.")
  (add-into-clause [parser dialect sql table-name]
    "Add an `INTO table-name` clause to a SELECT statement (SQL Server SELECT INTO syntax). Returns the
    rewritten SQL string.")
  (add-insert-clause [parser dialect sql table-name]
    "Make an `INSERT INTO table-name` statement from a SELECT statement, with any `WITH` clause before
    `INSERT INTO`. Returns the rewritten SQL string.")
  (field-references [parser dialect sql]
    "Used and returned field specs, as a keywordized map of `:used_fields`, `:returned_fields`, and
    `:errors` in the raw Python shape.")
  (replace-names [parser dialect sql replacements]
    "Replace schema/table/column names in the SQL. Returns the rewritten SQL string. Replacement values
    are injected into the AST unsanitized — callers must ensure they are system-generated.")
  (swap-tables [parser dialect sql replacements]
    "The SQL with each table reference that [[replace-names]] would replace under the `:tables` of `replacements`
    written as its replacement, and every other character as given, as a keywordized map of `:sql`, or of `:reason`
    and `:reason_detail` when a reference cannot be replaced in the text. Replacement values are written into the SQL
    as identifiers: callers must ensure they are system-generated.")
  (ambiguous-comment [parser dialect sql]
    "The name of a comment form in the SQL that sqlglot and some database read differently, so that text is a comment
    to one and SQL to the other, as a string, or nil when the SQL holds none: `\"lone-carriage-return\"` and
    `\"nested-comment\"` in every dialect, and `\"executable-comment\"` and `\"bare-dash-comment\"` in the MySQL
    family. A form inside a string literal or a quoted name does not count.")
  (unparsed-commands [parser dialect sql]
    "The command word of each unparsed command in the SQL, in order, as a vector of strings; empty when the SQL holds
    none. An unparsed command is a statement, or a part of one, that sqlglot keeps as text and lists no table for,
    such as `CALL`, MySQL's `REPLACE INTO` or Postgres's `VACUUM`. The word is as sqlglot gives it, in upper case.")
  (statement-types [parser dialect sql]
    "The sqlglot expression type of each statement in the SQL, in order, as a vector of names such as `\"Select\"`,
    `\"Insert\"` and `\"Drop\"`. Empty statements, and a comment after the last semicolon, are left out.")
  (single-stmt-of-type [parser dialect sql stmt-type check-rebuild?]
    "Whether the SQL is a single statement of `stmt-type`, as a keywordized map that includes the SQL
    reconstructed from the parsed AST. With `check-rebuild?`, a boolean, the reconstruction of a statement of the
    allowed type must also pass the same checks, and for Postgres read as one statement with
    `standard_conforming_strings` on, its default.")
  (transpile-sql [parser sql from-dialect to-dialect]
    "Transpile the SQL from one dialect to another, as a keywordized result map.")
  (join-steps [parser dialect sql]
    "The row-count queries of each join in a SELECT, one join at a time, as a keywordized map: `:status` `\"ok\"`
    with `:from`, `:base_sql` and `:steps`, or `\"unsupported\"` with a `:reason`."))

(defn call-failed-ex
  "The uniform exception for a failed sqlglot call, thrown by every backend so callers can handle parse
  errors without knowing which ran ([[metabase.sql-parsing.core/parse-error?]]). `error` is rendered as
  `ErrorType: message`, with the Python error name where one applies."
  ([error]
   (call-failed-ex error nil))
  ([error cause]
   (ex-info (str "sqlglot call failed: " error)
            {:sql-parsing/error             true
             :sql-parsing/python-error-type (some->> error (re-find #"^\w+"))}
            cause)))
