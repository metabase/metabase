(ns metabase.sql-parsing.core
  "Stateless SQL parsing via GraalPy or Java SQLGlot.

  This module provides dialect-aware SQL parsing. It uses only the Metabase util, settings and analytics modules.
  All functions take strings and return strings/simple data structures.

  API (`parser` is a [[parser]], chosen by the caller):
    (referenced-tables parser dialect sql) → [[catalog schema table] ...]
    (referenced-fields parser dialect sql) → [[catalog schema table field] ...]

  The parsing itself happens behind the [[metabase.sql-parsing.protocol/SqlParser]] protocol (the
  GraalPy or Java implementation); this namespace owns the JVM-side pre- and post-processing around it."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.sql-parsing.protocol :as protocol]
   [metabase.sql-parsing.results :as results]
   [metabase.sql-parsing.settings :as sql-parsing.settings]
   [metabase.sql-parsing.shadow :as shadow]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.performance :as perf])
  (:import
   (java.util.concurrent TimeoutException)))

(set! *warn-on-reflection* true)

(def ^:private shadow-backends
  "Each shadow backend, as the backend that answers and the backend compared with it in the background."
  {:sqlglot-shadow      [:sqlglot :sqlglot-java]
   :sqlglot-java-shadow [:sqlglot-java :sqlglot]})

(defn- base-parser
  "The SqlParser for a backend that is not a shadow backend."
  [backend]
  (case backend
    :sqlglot      ((requiring-resolve 'metabase.sql-parsing.graal/parser))
    :sqlglot-java ((requiring-resolve 'metabase.sql-parsing.sqlglot-java/parser))
    (throw (ex-info (str "Unknown SQL parser backend; choose :sqlglot (GraalPy), :sqlglot-java, :sqlglot-shadow or"
                         " :sqlglot-java-shadow.")
                    {:backend backend}))))

(defn- sample?
  [_method]
  (< (rand) (sql-parsing.settings/sql-parsing-shadow-sample-rate)))

(defonce ^:private shadow-difference-recorder
  (atom nil))

(defn set-shadow-difference-recorder!
  "Make `f` receive each difference that a shadow backend finds, on the background thread of the comparison. See
  `record-difference!` in [[metabase.sql-parsing.shadow/parser]] for the argument. Nil removes it."
  [f]
  (reset! shadow-difference-recorder f))

(defn- record-shadow-difference!
  [difference]
  (when-let [f @shadow-difference-recorder]
    (f difference)))

(def ^:private shadow-parsers
  "One parser per shadow backend for the life of the process: each owns the thread pool its comparisons run on."
  (update-vals shadow-backends
               (fn [[primary-backend shadow-backend]]
                 (delay (shadow/parser {:primary-backend    primary-backend
                                        :primary            (base-parser primary-backend)
                                        :shadow-backend     shadow-backend
                                        :shadow             (base-parser shadow-backend)
                                        :sample?            sample?
                                        :record-difference! record-shadow-difference!})))))

(def backends
  "Every backend name [[parser]] accepts."
  (into #{:sqlglot :sqlglot-java} (keys shadow-backends)))

(defn parser
  "The [[metabase.sql-parsing.protocol/SqlParser]] for `backend`: `:sqlglot` (GraalPy), `:sqlglot-java` (the Java
  port), or the shadow backends `:sqlglot-shadow` and `:sqlglot-java-shadow`.
  Every parsing function in this namespace takes it as its first argument."
  [backend]
  (if-let [shadow-parser (shadow-parsers backend)]
    @shadow-parser
    (base-parser backend)))

(defn parse-error?
  "True if `e` is a sqlglot ParseError — the SQL could not be parsed — regardless of which parser
  backend threw it. Other parser failures (and non-sqlglot exceptions) are false."
  [e]
  (let [data (ex-data e)]
    (boolean (and (:sql-parsing/error data)
                  (= "ParseError" (:sql-parsing/python-error-type data))))))

(def ^:private ansi-escape
  "A terminal escape sequence. sqlglot underlines the token it stopped at with one, which reads as an underline in
  a terminal and as raw bytes everywhere else a diagnostic goes."
  #"\u001b\[[0-9;]*[A-Za-z]")

(def ^:private underline-start "\u001b[4m")
(def ^:private underline-end "\u001b[0m")

(defn- caret-line
  "A line of carets under the token `line` underlines, or nil when it underlines none.

  The offsets are into the text with the escapes taken out, which is the `line` its reader will see. The pad keeps
  that text's whitespace, so a tab before the token moves the carets as far as it moves the token."
  [line]
  (when-let [start (str/index-of line underline-start)]
    (let [plain (fn [s] (str/replace s ansi-escape ""))
          after (subs line (+ start (count underline-start)))
          token (plain (if-let [end (str/index-of after underline-end)]
                         (subs after 0 end)
                         after))]
      (when (seq token)
        (str (str/replace (plain (subs line 0 start)) #"\S" " ")
             (apply str (repeat (count token) \^)))))))

(defn- without-parser-internals
  "`detail` with what the parser says about its own workings replaced by what it was reading."
  [detail]
  (-> detail
      (str/replace-first #"^sqlglot call failed: " "")
      (str/replace #" for <class '[^']*'>" "")
      ;; sqlglot >=29 represents end-of-input as a SENTINEL token rather than `None`; the `but got
      ;; None` case below is kept for whichever internal form the caller's sqlglot happens to use.
      (str/replace #"<Token token_type: TokenType\.SENTINEL,[^>]*>" "the end of the query")
      (str/replace #"<Token token_type: \S+, text: (.*?), line: \d+, col: \d+, start: \d+, end: \d+, comments: \[.*?\]>"
                   "'$1'")
      (str/replace #"but got None\b" "but got the end of the query")))

(defn- diagnostic
  "`reported`, the message sqlglot gives for a failure, as the diagnostic [[parse-error-message]] describes."
  [reported]
  (let [[detail & snippet] (str/split-lines reported)]
    (->> snippet
         (mapcat (fn [line] [(str/replace line ansi-escape "") (caret-line line)]))
         (cons (without-parser-internals detail))
         (remove nil?)
         (str/join "\n"))))

(defn parse-error-message
  "The parse failure `e` reports, as a diagnostic its reader can act on: what the parser could not read, where
  (`Line`/`Col`), and the offending SQL with a caret under the token it stopped at.

  What the parser says about its own workings comes out — the Python class it was building, the token object it
  was holding, the escape codes it underlines with, the wrapper the transport adds — and the underline it drew
  becomes the caret line, an underline being what an escape code is only in a terminal.

  For handing a parse failure to whoever wrote the SQL, or to a model writing it. Returns nil when `e` carries no
  message of its own."
  [e]
  (when-let [reported (or (some-> (ex-cause e) ex-message) (ex-message e))]
    (diagnostic reported)))

;;; ------------------------------------- Large literal-list stripping -----------------------------------------

;; Large literal lists — VALUES clauses, IN lists (flat or tuple), and ARRAY literals with
;; thousands of items — cause GraalPy OOM/timeouts due to ~114KB per AST node (vs ~1-2KB on
;; CPython). We strip them on the JVM side before passing SQL to Python, because GraalPy is too
;; slow at character-by-character string scanning over multi-MB inputs.

(def ^:private ^:const literal-list-strip-threshold
  "Strip VALUES clauses with more than this many tuples, and IN lists / ARRAY literals with at
   least this many commas. Tuned for the fail-soft *analysis* callers, which run in bulk background
   passes over stored queries: over-stripping is free there (they never need the literal values), so a
   low cutoff — far below the thousands of items where GraalPy actually OOMs — is the safe default."
  100)

(def ^:private ^:const executable-literal-list-ceiling
  "The literal-list ceiling for a caller that will execute what it validates."
  2000)

(def ^:private literal-list-keyword-pattern
  "Pattern to find a VALUES, IN, or ARRAY keyword followed by its opening delimiter."
  (re-pattern "(?i)\\b(?:VALUES\\s*\\(|IN\\s*\\(|ARRAY\\s*\\[)"))

(defn- skip-whitespace
  "Return the first non-whitespace position at or after `pos`."
  ^long [^String sql ^long pos ^long n]
  (loop [p pos]
    (if (and (< p n) (Character/isWhitespace (.charAt sql p)))
      (recur (inc p))
      p)))

(defn- skip-string-literal
  "Starting at an opening quote (single or double), advance past the matching closing quote,
   treating a doubled quote as an escape. Returns the position immediately after the closing quote."
  ^long [^String sql ^long pos ^long n]
  (let [q (.charAt sql pos)]
    (loop [i (inc pos)]
      (if (>= i n)
        i
        (if (= (.charAt sql i) q)
          (if (and (< (inc i) n) (= (.charAt sql (inc i)) q))
            (recur (+ i 2)) ; escaped (doubled) quote
            (inc i))
          (recur (inc i)))))))

(defn- skip-balanced-parens
  "Starting at an opening `(`, advance past the matching `)`.
   Handles nested parens and SQL string literals. Returns the position immediately after the closing `)`."
  ^long [^String sql ^long pos ^long n]
  (loop [pos pos, depth 0]
    (if (>= pos n)
      pos
      (let [ch (.charAt sql pos)]
        (cond
          (or (= ch \') (= ch \")) (recur (skip-string-literal sql pos n) depth)
          (= ch \()                (recur (inc pos) (inc depth))
          (= ch \))                (if (= depth 1)
                                     (inc pos) ; done
                                     (recur (inc pos) (dec depth)))
          :else                    (recur (inc pos) depth))))))

(defn- count-top-level-commas
  "Count top-level comma-separated items inside a tuple's content string.
   `(1, 'a', 3)` → inner content `1, 'a', 3` → 3 items."
  ^long [^String content]
  (let [n (.length content)]
    (loop [i 0, depth 0, items 1]
      (if (>= i n)
        items
        (let [ch (.charAt content i)]
          (cond
            (or (= ch \') (= ch \"))    (recur (skip-string-literal content i n) depth items)
            (= ch \()                   (recur (inc i) (inc depth) items)
            (= ch \))                   (recur (inc i) (dec depth) items)
            (and (= ch \,) (= depth 0)) (recur (inc i) depth (inc items))
            :else                       (recur (inc i) depth items)))))))

(defn- count-and-skip-tuples
  "Starting after the first tuple, count how many more `, (...)` tuples follow.
   Returns [total-tuple-count position-after-last-tuple]."
  [^String sql ^long pos ^long n]
  (loop [pos pos, count (int 1)]
    (let [pos (skip-whitespace sql pos n)]
      (if (or (>= pos n) (not= (.charAt sql pos) \,))
        [count pos]
        (let [pos (skip-whitespace sql (inc pos) n)]
          (if (or (>= pos n) (not= (.charAt sql pos) \())
            [count pos]
            (recur (skip-balanced-parens sql pos n) (inc count))))))))

(defn- make-null-placeholder
  "Build `VALUES (NULL, NULL, ...)` preserving the original keyword casing."
  ^String [^String original-keyword ^long col-count]
  (let [nulls (str/join ", " (repeat col-count "NULL"))]
    (str original-keyword " (" nulls ")")))

(defn- extract-keyword
  "Extract just the keyword text from a regex match like `VALUES (`, `IN (`, or `ARRAY [`."
  ^String [^String sql ^long match-start ^long match-end]
  (-> (.substring sql match-start match-end)
      str/trimr
      (str/replace #"[\(\[]$" "")
      str/trimr))

(defn- strip-values-at
  "Decide whether to strip the VALUES clause whose `VALUES (` match spans [match-start, match-end).
   Returns [replacement resume-pos]: a single-row NULL placeholder (column count taken from the
   first tuple) covering the SQL up to resume-pos, or [nil match-end] to leave the clause untouched.

   Takes `threshold` rather than reading a var so the impersonation validator can ask for its own, much
   higher ceiling; `n` is derived rather than passed because a fn carrying primitive hints is capped at
   four args."
  [^String sql ^long match-start ^long match-end ^long threshold]
  (let [n           (.length sql)
        paren-start (dec match-end)
        first-end   (skip-balanced-parens sql paren-start n)
        [tuple-count end-pos] (count-and-skip-tuples sql first-end n)]
    (if (and (> (long tuple-count) threshold)
             (> first-end (inc paren-start)))
      [(make-null-placeholder (extract-keyword sql match-start match-end)
                              (count-top-level-commas (.substring sql (inc paren-start) (dec first-end))))
       end-pos]
      [nil match-end])))

(defn- simple-list-end
  "Scan the list opening at `open-pos` (`(` or `[`). If it contains only numbers, single-quoted
   strings, signs, commas, whitespace, and balanced parens (VALUES-style tuples), return
   [comma-count end-pos] with end-pos just past the matching closing delimiter. Any other
   character — subqueries, column references, casts, bind parameters — returns nil, leaving the
   list untouched."
  [^String sql ^long open-pos ^long n]
  (let [close-ch (char (if (= (.charAt sql open-pos) \[) \] \)))]
    (loop [i (inc open-pos), depth 1, commas 0]
      (when (< i n)
        (let [ch (.charAt sql i)]
          (cond
            (and (= ch close-ch) (= depth 1)) [commas (inc i)]
            (= ch \')                         (recur (skip-string-literal sql i n) depth commas)
            (= ch \()                         (recur (inc i) (inc depth) commas)
            (= ch \))                         (when (> depth 1) (recur (inc i) (dec depth) commas))
            (= ch \,)                         (recur (inc i) depth (inc commas))
            (or (Character/isDigit ch)
                (Character/isWhitespace ch)
                (= ch \.) (= ch \-) (= ch \+))
            (recur (inc i) depth commas)

            :else nil))))))

(defn- strip-list-at
  "Decide whether to strip the IN list or ARRAY literal whose keyword match spans
   [match-start, match-end). Returns [replacement resume-pos]: `IN (NULL)` / `ARRAY[NULL]`
   covering the whole list, or [nil match-end] to leave it untouched (resuming just inside the
   delimiter, so a large list nested in a subquery — `IN (SELECT ... WHERE x IN (...))` — is
   still found).

   Takes `threshold` rather than reading a var, and derives `n`, for the reasons
   on [[strip-values-at]]."
  [^String sql ^long match-start ^long match-end ^long threshold]
  (let [open-pos         (dec match-end)
        [commas end-pos] (simple-list-end sql open-pos (.length sql))]
    (if (and commas (>= (long commas) threshold))
      [(str (extract-keyword sql match-start match-end)
            (if (= (.charAt sql open-pos) \[) "[NULL]" " (NULL)"))
       end-pos]
      [nil match-end])))

(defn- strip-large-literal-lists*
  "Single pass over `sql`, replacing every literal list larger than `threshold` — VALUES clause
   or literal-only IN list — with a NULL placeholder. Returns `sql` itself when nothing was stripped."
  ^String [^String sql ^long threshold]
  (let [matcher (re-matcher literal-list-keyword-pattern sql)
        n       (.length sql)]
    (if-not (.find matcher)
      sql
      (let [sb (StringBuilder.)]
        (loop [i 0, stripped? false, match? true]
          (if-not match?
            (if stripped?
              (-> sb (.append sql (int i) (int n)) .toString)
              sql)
            (let [match-start (.start matcher)
                  match-end   (.end matcher)
                  [replacement resume] (let [ch (.charAt sql match-start)]
                                         (if (or (= ch \V) (= ch \v))
                                           (strip-values-at sql match-start match-end threshold)
                                           (strip-list-at sql match-start match-end threshold)))]
              (if replacement
                (-> sb (.append sql (int i) (int match-start)) (.append ^String replacement))
                (.append sb sql (int i) (int resume)))
              (recur (long resume)
                     (or stripped? (some? replacement))
                     (.find matcher (int resume))))))))))

(defn strip-large-literal-lists
  "Replace large literal lists with NULL placeholders: VALUES clauses with more than `threshold`
   tuples become a single-row NULL tuple (preserving the column count from the first tuple), and simple
   IN lists / ARRAY literals — numbers, single-quoted strings, and VALUES-style tuples of them — with at
   least `threshold` commas become `IN (NULL)` / `ARRAY[NULL]`. All surrounding SQL structure is preserved.
   `threshold` defaults to [[literal-list-strip-threshold]] (the analysis default).

   This runs on the JVM side (fast) before passing SQL to GraalPy (slow at char scanning).
   On any error, returns the original SQL unchanged so parsing can proceed normally.

   Best-effort by design: stripping feeds fail-soft *analysis* (lineage, referenced tables/fields, returned
   columns), so edge cases like keyword-shaped text inside string literals or comments are deliberately not
   guarded against. A caller that needs its answer to hold for the string it goes on to run must NOT use
   the rewrite: [[validate-executable-stmt]] and [[classify-stmt]] parse the original SQL and call this
   only to find out whether a list is over their ceiling, refusing outright when it is rather than
   answering about a rewrite — those same unguarded edge cases are what make a rewrite unsound to reason
   about."
  (^String [^String sql] (strip-large-literal-lists sql literal-list-strip-threshold))
  (^String [^String sql ^long threshold]
   (try
     (strip-large-literal-lists* sql threshold)
     (catch Exception e
       (log/warnf "Error stripping large literal lists, passing SQL through unchanged: %s" (ex-message e))
       sql))))

;;; -------------------------------------------------- Public API --------------------------------------------------

(defn referenced-tables
  "Extract table references from SQL.

   Returns a vector of [catalog schema table] 3-tuples:
   [[nil nil \"users\"] [nil \"public\" \"orders\"] [\"myproject\" \"analytics\" \"events\"]]

   This is the pure parsing layer - it returns what's literally in the SQL.
   Default schema resolution happens in the matching layer (core.clj)."
  [parser dialect sql]
  (protocol/referenced-tables parser dialect (strip-large-literal-lists sql)))

(defn referenced-fields
  "Extract field references from SQL, returning only fields from actual database tables.

   Returns a vector of [catalog schema table field] 4-tuples:
   [[nil nil \"users\" \"id\"] [nil \"public\" \"orders\" \"total\"]]

   Includes:
   - Wildcards as [catalog schema table \"*\"]
   - All specific column references

   Excludes:
   - Fields from CTEs or subqueries
   - Table aliases (returns actual table names)

   Examples:
   (referenced-fields parser \"postgres\" \"SELECT id FROM users\")
   => [[nil nil \"users\" \"id\"]]

   (referenced-fields parser \"postgres\" \"SELECT * FROM public.users\")
   => [[nil \"public\" \"users\" \"*\"]]

   (referenced-fields parser \"bigquery\" \"SELECT * FROM myproject.analytics.events\")
   => [[\"myproject\" \"analytics\" \"events\" \"*\"]]"
  [parser dialect sql]
  (protocol/referenced-fields parser dialect (strip-large-literal-lists sql)))

(defn simple-query?
  "Check if SQL is a simple SELECT without LIMIT, OFFSET, or CTEs.

   Used by Workspaces to determine if automatic checkpoints can be inserted.

   Parameters:
   - dialect: SQLGlot dialect string (e.g., \"postgres\", \"mysql\"), or nil for default
   - sql: The SQL query string to check

   Returns a map with:
   - :is_simple - boolean indicating if query is simple
   - :reason - string explaining why query is not simple (when false)

   Examples:
   (simple-query? parser \"postgres\" \"SELECT * FROM users\")
   => {:is_simple true}

   (simple-query? parser nil \"SELECT * FROM users LIMIT 10\")
   => {:is_simple false :reason \"Contains a LIMIT\"}"
  [parser dialect sql]
  (protocol/simple-query parser dialect (strip-large-literal-lists sql)))

(defn add-into-clause
  "Add an INTO clause to a SELECT statement for SQL Server SELECT INTO syntax.

   Transforms: 'SELECT * FROM products'
   Into:       'SELECT * INTO \"TABLE\" FROM products'

   Used by SQL Server compile-transform which requires SELECT INTO syntax
   instead of CREATE TABLE AS SELECT.

   Parameters:
   - dialect: SQLGlot dialect string (e.g., \"tsql\" for SQL Server)
   - sql: The SELECT SQL query string
   - table-name: The target table name (already formatted/quoted)

   Returns: Modified SQL string with INTO clause"
  [parser dialect sql table-name]
  (protocol/add-into-clause parser dialect sql table-name))

(defn add-insert-clause
  "Make an INSERT INTO statement from a SELECT statement, with any WITH clause before INSERT INTO.

   Transforms: 'WITH c AS (SELECT 1 AS x) SELECT x FROM c'
   Into:       'WITH c AS (SELECT 1 AS x) INSERT INTO \"TABLE\" SELECT x FROM c'

   Used by SQL Server compile-insert, because SQL Server does not allow `INSERT INTO ... WITH`.

   Parameters:
   - dialect: SQLGlot dialect string (e.g., \"tsql\" for SQL Server)
   - sql: The SELECT SQL query string
   - table-name: The target table name (already formatted/quoted)

   Returns: The INSERT INTO SQL string"
  [parser dialect sql table-name]
  (protocol/add-insert-clause parser dialect sql table-name))

(def ^{:arglists '([cache k compute])} cached-by-identity!
  "Same as [[results/cached-by-identity!]]."
  results/cached-by-identity!)

(defn field-references
  "Extract field references from SQL, returning used and returned fields.

   This is the SQLGlot equivalent of Macaw's field-references function.
   Returns a map with:
   - :used-fields - set of field specs from WHERE, JOIN ON, GROUP BY, ORDER BY
   - :returned-fields - vector of field specs from SELECT clause (ordered)
   - :errors - set of validation errors

   Each field spec has:
   - :type - :single-column, :all-columns, :custom-field, :composite-field, or :unknown-columns
   - :column - column name (for single-column)
   - :alias - column alias (nil if none)
   - :source-columns - nested list of possible source columns
   - :table - table info (for all-columns)
   - :member-fields - list of fields (for composite-field)

   On timeout, returns an error map instead of throwing, consistent with the
   'fail soft' pattern used for parsing failures."
  [parser dialect sql]
  (try
    (results/field-references (protocol/field-references parser dialect (strip-large-literal-lists sql)))
    (catch TimeoutException e
      {:used-fields #{}
       :returned-fields []
       :errors #{{:type :timeout :message (.getMessage e)}}})))

(defn replace-names
  "Replace schema, table, and column names in SQL.

   Parameters:
   - dialect: SQLGlot dialect string (e.g., \"postgres\", \"mysql\"), or nil
   - sql: The SQL query string
   - replacements: A map with optional keys:
     - :schemas - map of old-schema-name -> new-schema-name
     - :tables - seq of [[{:schema s :table t} new-name] ...]
     - :columns - seq of [[{:schema s :table t :column c} new-name] ...]
     - :unquoted_case - \"lower\" or \"exact\", how the database reads an unquoted table name. The keys of :tables are
       then stored names, and match only the references that name them.

   Returns modified SQL string.

   SECURITY: Replacement values are injected into the SQL AST as identifier names
   without sanitization. Callers MUST ensure replacement values are system-generated.
   See sql_tools.py replace_names for details.

   Examples:
   (replace-names parser \"postgres\" \"SELECT * FROM people\" {:tables [[{:table \"people\"} \"users\"]]})
   => \"SELECT * FROM users\""
  [parser dialect sql replacements]
  (protocol/replace-names parser dialect sql replacements))

(defn swap-tables
  "`sql` with each table reference that [[replace-names]] would replace under the `:tables` of `replacements` written
  as its replacement, and every other character as given. A replaced table in FROM or a JOIN that has no alias takes
  its own name as alias, so `orders.id` still resolves; `public.orders.id` loses its schema. A name the dialect
  reserves is quoted in both places. A replaced table with no alias that is not in FROM or a JOIN, such as the table
  a statement writes, is given no alias, since not every dialect takes one there; no unaliased reference to a table
  of that name then takes an alias in that statement, and `orders.id` and `public.orders.id` become
  `<replacement>.id`. A name after a lock's `OF`, as in `FOR UPDATE OF orders`, stays as written, or becomes
  `<replacement>` when it names a table given no alias.

  Returns `{:sql swapped}`, or `{:reason reason :detail detail}` when a reference cannot be replaced in the text:
  `\"reference-not-located\"`, with the table as detail, or nil when two replaced spans overlap;
  `\"ambiguous-table-name\"`, when two unaliased references share a table name and have different replacements, and
  one alias or one qualifier would have to name both; or `\"unaliased-name-reused\"`, when `orders.id` would become
  `<replacement>.id` and the statement also has an alias, a CTE or an unreplaced table named `orders`.

  SECURITY: as for [[replace-names]], replacement values must be system-generated."
  [parser dialect sql replacements]
  (let [{:keys [reason reason_detail] swapped :sql} (protocol/swap-tables parser dialect sql replacements)]
    (if reason
      {:reason reason :detail reason_detail}
      {:sql swapped})))

(defn ambiguous-comment
  "The comment form in `sql` that sqlglot and some database read differently, so that text is a comment to one and SQL
  to the other, or nil when `sql` holds none. In every dialect, `:lone-carriage-return`: a carriage return with no
  newline after it, where sqlglot ends a `--` or `#` comment and MySQL does not. It is reported also for a dialect
  whose database ends the comment there, as Postgres does. In the MySQL family, `:executable-comment` (`/*!` or
  `/*M!`, whose body the server runs) and `:bare-dash-comment` (`--` before anything but ASCII whitespace or the end
  of `sql`; the server does not read such a `--` as the start of a comment, except before a control character, which
  is reported too). In every dialect, `:nested-comment`: a `/* ... */` comment that holds a `/*`. Some databases nest
  comments, and sqlglot does not end every such comment where they do. It is reported also for a dialect whose
  database ends the comment at the first `*/`, and outside the `\"postgres\"` dialect for a `/*` in a line comment
  that has another `/*` before the next `*/`. The tables that sqlglot reads in such SQL may not be those the database
  reads. A form inside a string literal or a quoted name does not count."
  [parser dialect sql]
  (some-> (protocol/ambiguous-comment parser dialect sql) keyword))

(defn mutants
  "The one-edit mutants of `sql`, one statement in `dialect`, for measuring how many planted bugs a test catches, as a
  map of `:original`, `sql` rendered from its parsed tree; `:total`, the number of one-edit mutations of the tree; and
  `:mutants`, at most `max-mutants` of them, each with `:id`, `:operator`, `:sql` and `:diff`.

  A mutant edits one node of the parsed tree: it flips a comparison or its boundary, swaps `AND` and `OR`, drops a
  `NOT` (not that of a `NOT LIKE`, a `NOT ILIKE` or an `IS NOT DISTINCT FROM`), a conjunct of a `WHERE` or `HAVING`
  (each conjunct of a chain of `AND`s once), or the whole `WHERE`, flips `IS NULL`, drops a `COALESCE`, adds 1 to a
  number literal (`-1` is the negation of `1`, so it becomes `-2`), flips a join with an `ON` between `LEFT` and inner
  (not a join of another kind, such as ClickHouse's `ANTI`, `ANY` and `ASOF`), drops a conjunct of a join's `ON`,
  changes an aggregate (`MIN` to `MAX` and back, `SUM` to `AVG`, `COUNT(x)` to `COUNT(DISTINCT x)`), drops the
  `DISTINCT` of a select or of a `COUNT` of one expression, drops a `GROUP BY` key that the select list reads, swaps
  `+` and `-` or `*` and `/`, or flips `UNION` and `UNION ALL`.

  Nothing inside a recursive `WITH` is edited, since the mutant could run without end. A mutant elsewhere can still take
  far longer than `sql`, for example when `generate_series(1, n / m)` becomes `generate_series(1, n * m)`, or when a
  `LIMIT` that ends a recursion is no longer reached. Run each with a time limit.

  For a dropped key, each select-list item that is the key, bare or under an alias, becomes `MIN` of the key under the
  same name, quoted as before. A key is not dropped when the select list does not read it or writes it otherwise (`a`
  and `t.a`), when it is given by position or by a select-list alias, when it is inside parentheses, `ROLLUP`, `CUBE`
  or `GROUPING SETS`, when a select-list item that is the key is an expression without an alias (the database names
  that column, and would give its `MIN` another name), when the select reads it after grouping anywhere else, or when
  it is the only key beside a `WITH ROLLUP`, `WITH CUBE` or `WITH TOTALS`. The database can still reject a dropped
  key: when it has no `MIN` for the key's type, or when another select-list item depends on the key as a primary key.

  A number in a `LIMIT`, an `OFFSET`, a `FETCH` or a type is not edited. These edits, which mostly cannot change the
  rows, are not made either: a number that is a select-list position in `ORDER BY`, `GROUP BY` or `DISTINCT ON` (also
  inside parentheses, `ROLLUP`, `CUBE` or `GROUPING SETS`), the number of `COUNT(1)`, a number that is itself an
  unaliased select-list item of an `EXISTS` subquery, a `UNION` under `IN` or `EXISTS`, and the `DISTINCT` of a select
  that lists every key of its `GROUP BY`. Some mutants still cannot change the rows, for example `LEFT JOIN` to `JOIN`
  when `WHERE` rejects the rows with nulls it adds; a dropped key that `WHERE` sets to a constant beside another key
  (`WHERE k = 1 ... GROUP BY k, a`); and a dropped key that a join makes equal to another key
  (`ON t.k = u.k ... GROUP BY t.k, u.k`).

  A mutant's `:id` is `<operator>@<n>`, n the edited node's index in a pre-order walk of the tree, with `.<k>` when
  one operator edits one node in more than one way (a dropped conjunct's `k` is its position), so the same SQL gives
  the same ids in the same order. The mutants are taken round-robin across operators; a mutation that renders as
  `:original` is left out. `:diff` is a unified diff of `:original` against the mutant's `:sql`, both rendered by one
  pretty printer, so it shows only the edit. The work grows with `max-mutants` and with the size of the query.

  Always made by the Java port of sqlglot, whatever the parser backend. Throws a parse error when `sql` does not
  parse, and another error when the parser cannot write it with each string literal of `sql`. It can add strings, such
  as the separator of `GROUP_CONCAT`. A date unit that is the first argument of `date_part`, `dateDiff`, `DATEDIFF`,
  `DATE_DIFF` or `DATEADD` can become a keyword: `date_part('month', d)` is written as `EXTRACT(MONTH FROM d)`, which
  gives a number of another type (VER-293)."
  [dialect sql max-mutants]
  ;; Loaded on first use, as the parser backends are in [[base-parser]].
  ((requiring-resolve 'metabase.sql-parsing.sqlglot-java/mutants) dialect sql max-mutants))

(defn unparsed-commands
  "The command word of each unparsed command in `sql`, in order, as a vector of strings; empty when `sql` holds none.
  An unparsed command is a statement, or a part of one, that sqlglot keeps as text and does not read: it lists no
  table for it, whatever tables the text names. `CALL` is one in every dialect, as are MySQL's `REPLACE INTO`,
  `RENAME TABLE`, `LOCK TABLES` and `OPTIMIZE TABLE`, and Postgres's `LOCK TABLE`, `REFRESH MATERIALIZED VIEW`,
  `REINDEX`, `VACUUM` and `DO`. The word is as sqlglot gives it, in upper case: `\"REPLACE\"`, `\"LOCK TABLES\"`.
  Throws a parse error when `sql` does not parse."
  [parser dialect sql]
  (vec (protocol/unparsed-commands parser dialect sql)))

(defn statement-types
  "The sqlglot expression type of each statement in `sql`, in order, as a vector of names such as `\"Select\"`,
  `\"Insert\"` and `\"Drop\"`. Empty statements, and a comment after the last semicolon, are left out. Throws a
  parse error when `sql` does not parse."
  [parser dialect sql]
  (vec (protocol/statement-types parser dialect sql)))

;;; --------------------------------------- Single-statement classification ----------------------------------------

;; Parsing time and memory grow with the length of the SQL, whatever it holds.
;; As of 2026-10-10, the densest SQL that fits, a list of about 8,000 one-character items, takes about a second to
;; check, and six such checks at once complete on a 1 GB heap. At 60,000 characters one check took 1 to 3 seconds.
(def ^:private ^:const max-gate-sql-chars
  "The longest SQL, in characters, that [[classify-stmt]] parses. A cheap ceiling on work spent for a
   caller that is only gating, and whose SQL a user or a model wrote."
  (* 16 1024))

(def ^:private executable-limits
  "Limits for a caller that will execute the `:sql` the verdict carries — [[validate-executable-stmt]].

   Such a caller needs the verdict to hold for the exact string it goes on to run, so a known `dialect` is
   required: `nil` makes SQLGlot parse in its generic dialect and hand back a confident verdict plus a
   generically-regenerated `:sql`, which is not the string that was checked."
  {:max-sql-chars        nil
   :literal-list-ceiling executable-literal-list-ceiling
   :require-dialect?     true
   ;; The caller runs the rebuild.
   :check-rebuild?       true})

(def ^:private gate-limits
  "Limits for a caller that only reads the verdict and never executes its `:sql` — [[classify-stmt]]."
  {:max-sql-chars        max-gate-sql-chars
   :literal-list-ceiling literal-list-strip-threshold
   :require-dialect?     false
   :check-rebuild?       false})

(defn- unknown
  "A verdict that `sql` could not be checked, for `reason`."
  [sql reason]
  {:verdict :unknown, :reason reason, :sql sql})

(defn- verdict
  "Turn the parser's raw result for `sql` into a verdict map."
  [sql raw]
  (let [{:keys [is-single-stmt? allowed-stmt-type? error reason reason-detail] parsed-sql :sql}
        (perf/update-keys raw (comp keyword u/->kebab-case-en))]
    (cond
      ;; SQL that does not parse is SQL we know nothing about. `:error` carries the parser's message, which
      ;; a caller may want to word differently from the refusals it *can* explain.
      error              (assoc (unknown sql "unparseable") :error error)
      allowed-stmt-type? {:verdict :allowed, :single-stmt? true, :sql parsed-sql}
      :else              (cond-> {:verdict :disallowed, :single-stmt? (boolean is-single-stmt?)}
                           reason        (assoc :reason reason)
                           reason-detail (assoc :detail reason-detail)
                           parsed-sql    (assoc :sql parsed-sql)))))

(defn- classify-single-stmt
  "Classify `sql` as a single statement of `stmt-type` for `dialect` with `parser`, spending no more than `limits` allow.
   Applies `limits` as given; it does not infer them from `stmt-type`."
  [parser dialect sql stmt-type {:keys [max-sql-chars literal-list-ceiling require-dialect? check-rebuild?]}]
  (cond
    ;; The length is checked before anything scans the SQL: stripping literal lists is itself work that
    ;; grows with it.
    (and max-sql-chars (< (long max-sql-chars) (count sql)))
    (unknown sql "too-long")

    (and require-dialect? (nil? dialect))
    (unknown sql "unknown-dialect")

    ;; Stripping is only ever a size guard: if it would collapse a list, parsing that list could OOM the
    ;; shared JVM, so refuse rather than parse the collapsed form and answer about that instead. Stripping
    ;; also does not skip comments, so a collapsed list can swallow a second statement into a comment.
    ;; Under the ceiling nothing is stripped, so we parse exactly the string the caller holds.
    (not= sql (strip-large-literal-lists sql literal-list-ceiling))
    (unknown sql "large-literal-list")

    :else
    (verdict sql (protocol/single-stmt-of-type parser dialect sql stmt-type check-rebuild?))))

(defn validate-executable-stmt
  "Whether `sql` is a single statement of `stmt-type` for `dialect`, for a caller that will **execute** the
  `:sql` the verdict carries: `\"read\"` = SELECT, `\"write\"` = INSERT, UPDATE, or DELETE,
  `\"read-only\"` = a read statement that also holds nothing that writes or locks anywhere in its tree.

  The `:sql` is reconstructed from the parsed AST, and only ever from `sql` itself — SQL that cannot be
  parsed as it stands comes back `:verdict :unknown` rather than parsed in a collapsed form and vouched
  for in its original one. See [[executable-limits]] for what that costs, and [[classify-stmt]] for the
  same question asked by a caller that only needs a verdict.

  The `:sql` must itself pass the same checks; otherwise the verdict is `:disallowed` with `:reason
  \"rebuild-differs\"`, and with the reconstruction's own reason, when it has one, as `:detail`. On Postgres, it must
  also read as one statement with `standard_conforming_strings` on, its default (else `:reason \"rebuild-differs\"`
  with `:detail \"multiple-statements\"`)."
  [parser dialect sql stmt-type]
  (classify-single-stmt parser dialect sql stmt-type executable-limits))

(defn classify-stmt
  "Whether `sql` is a single statement of `stmt-type` for `dialect` (see [[validate-executable-stmt]] for
  the `stmt-type` values), for a caller that only reads the verdict and never executes its `:sql`.

  Cheaper and more permissive about `dialect` than [[validate-executable-stmt]] — see [[gate-limits]].
  Do not execute the `:sql` this returns: with no `dialect` it is a generic-dialect regeneration, not the
  string that was checked."
  [parser dialect sql stmt-type]
  (classify-single-stmt parser dialect sql stmt-type gate-limits))

;;;; Transpile sql

(defn- normalize-transpilation-result
  [result]
  (-> result
      (perf/update-keys (comp keyword u/->kebab-case-en))
      (m/update-existing :status (comp keyword u/->kebab-case-en))
      (m/update-existing :reason (comp keyword u/->kebab-case-en))
      (m/update-existing :error-message diagnostic)))

(defn transpile-sql
  "Transpiles sql string from one dialect to another. An `:error-message` is cleaned of the parser's internals as
  [[parse-error-message]] cleans a parse failure."
  [parser sql from-dialect to-dialect]
  (normalize-transpilation-result
   (protocol/transpile-sql parser sql from-dialect to-dialect)))
