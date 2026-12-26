(ns metabase-enterprise.data-testing.validator
  "May this test run? [[validate]] answers, once, for the whole test: it throws a typed refusal when the answer is no,
  and when it is yes returns the SQL a run executes for each expectation written in SQL. Pure: it parses and rewrites
  SQL, and opens no connection.

  Two guards, run against the test as a whole:

  - Guard A (pre-rewrite): every table the query under test reads must have a declared input, and every declared
    input must be read, and no two inputs may be ones a reference cannot tell apart. A read with no input would leave
    that table reading the real table, since the swap leaves a reference it has no replacement for — a false green
    that reads production data into a passing test. Every table an expectation's SQL reads must likewise be an input's
    table or the output, matched by the same rule ([[table-match?]]).
  - Guard B (post-rewrite): every table the rewritten queries read must be one of the run's temp tables. A leftover
    real table means the swap missed a reference (e.g. a reference shape the parser could not match), and running it
    would hit the real table or error at execution. This covers the query under test and every expectation that
    carries the author's own SQL.

  The parser reports the table an INSERT, UPDATE or DELETE writes among the tables a query reads, so both guards cover
  the tables a subject modifies.

  Both guards and the swap find tables by the SQL parser's reading. SQL of the query under test or of an expectation
  is refused before them when it holds one of two kinds of text that the parser reads differently from some
  database: a comment form ([[check-comments]]), and, once the SQL has parsed, a statement the parser keeps as text
  and reports no table for, such as `CALL` or MySQL's `REPLACE INTO` ([[check-statements]]). A table named in such
  text would be neither replaced nor seen by a guard.

  An input's SQL reads real tables, so no guard covers it and nothing in it is replaced. It is checked in one order:
  it must parse, and then it must hold no statement the parser keeps as text ([[check-statements]]). Its comments
  are not checked.

  The query under test is checked first, then each input's SQL, then each expectation.

  SQL that names one table under two catalogs is refused as well ([[check-catalogs]]): an input stands in for a table
  by schema and name, so both references would read one temp table.

  The query under test of a subject that modifies no table is refused when it holds a top-level statement that
  changes the database, such as `CREATE` or `DROP` ([[check-modifying-statements]]). That check guards against an
  accident and reads only each statement's type. Apart from it, no guard reads what a statement does. An input's SQL
  runs as written, and the query under test and each expectation's SQL run as written apart from their table
  references: what they may do is up to the database connection. The guards see no table inside a procedure, a
  function or SQL text in a string.

  [[table-label]] is here too, and is not validation: it is the one way this module renders a table in a message."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.data-testing.compile :as data-testing.compile]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.util :as data-testing.u]
   [metabase.sql-parsing.core :as sql-parsing]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mu/defn table-match? :- :boolean
  "Do the tables `ref` and `decl` name the same table? Their names must be equal, case aside. Their schemas must be
  equal, case aside, unless `ref` has no schema and `decl` is in `default-schema`; a `decl` without a schema matches
  only a `ref` without one.

  Case is ignored because the parser reports a table name as a bare string: nothing here can tell a quoted
  `\"Orders\"`, which an engine reads literally, from an unquoted `ORDERS`. The rewrite replaces both with the same
  input."
  [{ref-schema :schema ref-name :name} :- ::data-testing.schema/table
   {d-schema :schema d-name :name}     :- ::data-testing.schema/table
   default-schema                      :- [:maybe :string]]
  (and (= (data-testing.u/fold-identifier d-name) (data-testing.u/fold-identifier ref-name))
       (or (= (data-testing.u/fold-identifier d-schema) (data-testing.u/fold-identifier ref-schema))
           (and (nil? ref-schema)
                (= (data-testing.u/fold-identifier d-schema)
                   (data-testing.u/fold-identifier default-schema))))))

(mu/defn table-label :- :string
  "A human/agent-facing name for a table ref: `schema.name`, or just `name` when the schema is
  unknown. For error messages — never surface the raw `{:schema :name}` map."
  [{:keys [schema name]} :- ::data-testing.compile/output-table]
  (if schema (str schema \. name) name))

(defn- unmatched
  "The tables of `refs` that match none of `tables`, as [[table-match?]] matches a reference with a declared table."
  [refs tables default-schema]
  (remove (fn [ref] (some #(table-match? ref % default-schema) tables)) refs))

(mu/defn- missing-inputs :- [:sequential ::data-testing.schema/table]
  "The tables in `referenced-tables` with no matching declared input — reads that would fall
  through to a real table. Empty means every read is faked (the safety-critical direction)."
  [inputs            :- ::data-testing.schema/inputs
   referenced-tables :- [:set ::data-testing.schema/table]
   default-schema    :- [:maybe :string]]
  (let [declared (into #{} (map :table) inputs)]
    (vec (unmatched referenced-tables declared default-schema))))

(mu/defn- unused-inputs :- [:sequential ::data-testing.schema/table]
  "The declared inputs the query under test does not read — a fake for a table the query never touches
  (usually a stale or mistyped input). Empty means the suite declares nothing extraneous. Together
  with `missing-inputs`, this makes the declared set exactly the referenced set: every read faked,
  no fake unused."
  [inputs            :- ::data-testing.schema/inputs
   referenced-tables :- [:set ::data-testing.schema/table]
   default-schema    :- [:maybe :string]]
  (into [] (comp (map :table)
                 (remove (fn [decl] (some #(table-match? % decl default-schema) referenced-tables))))
        inputs))

(mu/defn- surviving-references :- [:sequential :string]
  "Guard B: the real-table references still in the *rewritten* query, as labels for the author.
  After the rewrite every reference should be a temp table we created; a leftover means
  the swap missed a reference and running it would read the real table or error at
  execution. Two ways a reference survives, both caught here:

  - a real *table* reference (`rewritten-tables` not in `temp-tables`) — a relation the rewrite
    missed entirely;
  - a *column qualified by a name* that is no table or alias of its query (`dangling-qualifiers`,
    from the parser's `:missing-table-alias` errors) — e.g. `customers.id` in a query that reads
    no `customers`, which the table-level parse does not see as a reference.

  Empty means the rewrite was total. Deduplicated, sorted, rendered as names for the 400 message."
  [rewritten-tables    :- [:set ::data-testing.schema/table]
   temp-tables         :- [:set :string]
   dangling-qualifiers :- [:set :string]]
  (->> (concat (->> rewritten-tables
                    (remove (fn [{:keys [name]}] (contains? temp-tables name)))
                    (map table-label))
               dangling-qualifiers)
       distinct
       sort
       vec))

(mu/defn- colliding-inputs :- [:sequential :string]
  "The labels of the declared `inputs` that a query cannot tell apart, and so would be replaced by one another's temp
  table.

  Two inputs collide when a reference could resolve to either: the same table declared twice, once in either case, or
  the same table declared once bare and once in the default schema. The rewrite maps each reference to one temp table,
  so a collision would silently drop one input's fixture and read the other's.

  Names are compared case-agnostically, which refuses a pair an engine could tell apart — Postgres can hold both
  `orders` and `\"Orders\"`. Refusing a test whose author can rename its way out is the better failure than running one
  whose second fixture is never read."
  [inputs         :- ::data-testing.schema/inputs
   default-schema :- [:maybe :string]]
  (let [fold-key   (fn [{:keys [schema table]}]
                     {:schema (data-testing.u/fold-identifier schema)
                      :table  (data-testing.u/fold-identifier table)})
        input-keys (fn [{{:keys [schema name]} :table}]
                     (into #{} (map fold-key) (data-testing.compile/table-keys schema name default-schema)))
        colliding  (->> (map input-keys inputs)
                        (mapcat identity)
                        frequencies
                        (keep (fn [[table-key n]] (when (< 1 n) table-key)))
                        set)]
    (into []
          (comp (filter (fn [input] (some colliding (input-keys input))))
                (map (comp table-label :table)))
          inputs)))

(mr/def ::sql-source
  "Whose SQL a refusal names: nil for the query under test, `[:expectation name]`, or `[:input table]` for the input
  that stands in for `table`."
  [:maybe [:or
           [:tuple [:= :expectation] :string]
           [:tuple [:= :input] ::data-testing.schema/table]]])

(defn- sql-source-label
  "`source`, a [[::sql-source]], as a message names it."
  [[kind x :as source]]
  (case (when source kind)
    nil          (tru "the query under test")
    :expectation (tru "expectation {0}" (pr-str x))
    :input       (tru "the test input for {0}" (table-label x))))

(defn- sql-source-data
  "The entry that the data of a refusal holds for `source`, a [[::sql-source]]: the expectation's name under
  `:expectation`, or the label of the input's table under `:input`. Empty for the query under test."
  [[kind x :as source]]
  (case (when source kind)
    nil          {}
    :expectation {:expectation x}
    :input       {:input (table-label x)}))

(mu/defn check-comments :- :nil
  "Throw `::data-testing.errors/ambiguous-comment` when `sql`, the SQL of `source`, holds a comment form that the SQL
  parser and some database read differently ([[sql-tools/ambiguous-comment]]): a lone carriage return and a
  comment inside a comment on every database, and the MySQL forms on `driver`'s MySQL-family database. The refusal
  names the form, and gives it under `:form` in its data, and names `source`."
  [driver :- :keyword
   source :- ::sql-source
   sql    :- :string]
  (when-let [form (sql-tools/ambiguous-comment driver sql)]
    (let [whose (sql-source-label source)]
      (throw (data-testing.errors/ex
              ::data-testing.errors/ambiguous-comment
              (case form
                :executable-comment
                (tru "The SQL of {0} holds a comment that opens with `/*!` or `/*M!`. The test reads it as a comment, and the database runs its body as SQL, so the test cannot tell which tables the SQL names. Write the body outside the comment, or remove it."
                     whose)
                :bare-dash-comment
                (tru "The SQL of {0} holds `--` with no space after it. The test reads the text after it as a comment, and the database reads it as SQL, so the test cannot tell which tables the SQL names. Write a space after `--` for a comment, and spaces around each `-` otherwise."
                     whose)
                :lone-carriage-return
                (tru "The SQL of {0} holds a carriage return with no line feed after it. The test and the database can disagree on whether a comment ends there, so the test cannot tell which tables the SQL names. End each line with a line feed."
                     whose)
                :nested-comment
                (tru "The SQL of {0} holds a comment inside a comment. The test and the database can disagree on where such a comment ends, so the test cannot tell which tables the SQL names. Remove the inner comment, from its `/*` to its `*/`, or close the outer comment before the inner one opens."
                     whose))
              (merge {:form          (name form)
                      :response/keys #{:form}}
                     (sql-source-data source)))))))

(mu/defn check-statements :- :nil
  "Throw `::data-testing.errors/unreadable-statement` when `sql`, the SQL of `source`, holds a statement, or a part of
  one, that the SQL parser keeps as text ([[sql-tools/unparsed-commands]]). The parser lists no table for such a
  statement, so no guard sees the tables it names and the swap does not replace them. The refusal names `source` and
  each such statement by its command word, and gives the words under `:statements` in its data; for an input, its
  message leaves out the test tables, which never replace a table in an input's SQL. Throws the parser's own error
  when `sql` does not parse."
  [driver :- :keyword
   source :- ::sql-source
   sql    :- :string]
  (when-let [commands (seq (sql-tools/unparsed-commands driver sql))]
    (let [words  (into [] (comp (remove str/blank?) (distinct)) commands)
          whose  (sql-source-label source)
          input? (= :input (first source))]
      (throw (data-testing.errors/ex
              ::data-testing.errors/unreadable-statement
              (cond
                (and input? (seq words))
                (tru "The SQL of {0} holds statement(s) that the test cannot read: {1}. A test cannot run such a statement; remove it."
                     whose (str/join ", " words))

                input?
                (tru "The SQL of {0} holds a statement that the test cannot read. A test cannot run such a statement; remove it."
                     whose)

                (seq words)
                (tru "The SQL of {0} holds statement(s) that the test cannot read: {1}. The test cannot find the tables that such a statement names, so it cannot put test tables in their place. A test cannot run such a statement; remove it."
                     whose (str/join ", " words))

                :else
                (tru "The SQL of {0} holds a statement that the test cannot read. The test cannot find the tables that such a statement names, so it cannot put test tables in their place. A test cannot run such a statement; remove it."
                     whose))
              (merge {:statements    words
                      :response/keys #{:statements}}
                     (sql-source-data source)))))))

(def ^:private modifying-statement-words
  "The sqlglot type of each statement that changes the database, with the command word that a refusal names it by."
  {"Insert"        "INSERT"
   "Update"        "UPDATE"
   "Delete"        "DELETE"
   "Merge"         "MERGE"
   "Create"        "CREATE"
   "Drop"          "DROP"
   "Alter"         "ALTER"
   "TruncateTable" "TRUNCATE"
   "Copy"          "COPY"
   "Grant"         "GRANT"
   "Revoke"        "REVOKE"})

(mu/defn check-modifying-statements :- :nil
  "Throw `::data-testing.errors/modifying-statement` when `sql`, the SQL of the query under test of a subject that
  modifies no table, holds a top-level statement that changes the database, such as `CREATE`, `DROP` or `INSERT`. The
  refusal names each such statement by its command word, and gives the words under `:statements` in its data. SQL
  that does not parse is accepted.

  A safety check against an accident, not a security boundary: it reads only the type of each top-level statement, so
  a write inside a query, a function or a string passes."
  [driver :- :keyword
   sql    :- :string]
  (let [types (try
                (sql-tools/statement-types driver sql)
                (catch InterruptedException e
                  (throw e))
                (catch Exception _
                  nil))]
    (when-let [words (seq (into [] (comp (keep modifying-statement-words) (distinct)) types))]
      (throw (data-testing.errors/ex
              ::data-testing.errors/modifying-statement
              (tru "The SQL of the query under test holds statement(s) that change the database: {0}. A test runs this SQL as written, so it cannot hold such a statement; remove it."
                   (str/join ", " words))
              {:statements    (vec words)
               :response/keys #{:statements}})))))

(mu/defn- tables-in-several-catalogs :- [:map-of :string [:sequential :string]]
  "The tables that `sql` names under two or more catalogs: each table's label, with its catalogs in order. Two
  references name one table when their schemas and names are equal, case aside, a reference without a schema being in
  `default-schema`. Two catalogs are one when they are equal, case aside."
  [driver         :- :keyword
   sql            :- :string
   default-schema :- [:maybe :string]]
  (into (sorted-map)
        (keep (fn [references]
                (let [catalogs (->> references (map :catalog) sort (m/distinct-by data-testing.u/fold-identifier))]
                  (when (next catalogs)
                    [(first (sort (map #(table-label (dissoc % :catalog)) references))) (vec catalogs)]))))
        (vals (group-by #(data-testing.u/table-key default-schema %)
                        (data-testing.compile/referenced-catalogs driver sql)))))

(mu/defn check-catalogs :- :nil
  "Throw `::data-testing.errors/ambiguous-catalog` when `sql`, the SQL of `source`, names one table under two or more
  catalogs, a catalog being the name written before a table's schema. Two references name one table when their
  schemas and names are equal, case aside, a reference without a schema being in `default-schema`; two catalogs are
  one when they are equal, case aside. The refusal names `source`, and each such table with its catalogs, which its
  data gives under `:tables` and `:catalogs`.

  A reference that writes no catalog counts for no catalog: SQL that names a table under one catalog and also
  without one is not refused. Throws the parser's own error when `sql` does not parse."
  [driver         :- :keyword
   source         :- ::sql-source
   sql            :- :string
   default-schema :- [:maybe :string]]
  (when-let [table->catalogs (not-empty (tables-in-several-catalogs driver sql default-schema))]
    (throw (data-testing.errors/ex
            ::data-testing.errors/ambiguous-catalog
            (tru "The SQL of {0} reads one table from more than one catalog, the name written before the schema: {1}. A test input stands in for a table by its schema and name alone, so the test cannot tell which tables the SQL names. Read each table from one catalog."
                 (sql-source-label source)
                 (str/join "; " (for [[table catalogs] table->catalogs]
                                  (str table " (" (str/join ", " catalogs) ")"))))
            (merge {:tables        (vec (keys table->catalogs))
                    :catalogs      (into {} table->catalogs)
                    :response/keys #{:tables :catalogs}}
                   (sql-source-data source))))))

(mu/defn- unremapped-reference :- (ms/InstanceOfClass clojure.lang.ExceptionInfo)
  "The `::data-testing.errors/unremapped-reference` refusal of the SQL of `source`, which reads `references`, labels
  of tables that the test does not stand in for."
  [source     :- ::sql-source
   references :- [:sequential :string]]
  (data-testing.errors/ex
   ::data-testing.errors/unremapped-reference
   (if source
     (tru "The SQL of {0} reads table(s) this test does not stand in for: {1}. An expectation may only read the declared inputs of its test and, when the query under test has an output, that output."
          (sql-source-label source) (str/join ", " references))
     (tru "The test could not point the query under test at test tables; these reference(s) remain: {0}. A column qualifier must name a table or alias that the query reads in FROM or a JOIN. Give each table an alias and qualify its columns by the alias (e.g. `FROM my_table t ... t.col`)."
          (str/join ", " references)))
   (merge {:references (vec references)}
          (sql-source-data source))))

(mu/defn- check-rewrite
  "Throw unless every table that `rewritten` reads is one of `temp-tables`. `rewritten` is the rewritten SQL of
  `source`: nil for the query under test, or an expectation."
  [driver      :- :keyword
   rewritten   :- :string
   temp-tables :- [:set :string]
   source      :- ::sql-source]
  (when-let [surviving (seq (surviving-references
                             (data-testing.compile/referenced-tables driver rewritten)
                             temp-tables
                             (data-testing.compile/dangling-qualifiers driver rewritten)))]
    (throw (unremapped-reference source (vec surviving)))))

(mu/defn- check-expectation-tables
  "Throw unless every table that `sql` reads is one that a key of `replacements` names, as [[table-match?]] matches a
  reference with a declared table. `sql` is the SQL of the expectation named `expectation-name`. A key without a
  schema names a table that only a reference without a schema reads."
  [driver           :- :keyword
   expectation-name :- :string
   sql              :- :string
   replacements     :- ::data-testing.compile/table-replacements
   default-schema   :- [:maybe :string]]
  (let [replaced (map (fn [{:keys [schema table]}] {:schema schema :name table}) (keys replacements))]
    (when-let [others (seq (unmatched (data-testing.compile/referenced-tables driver sql) replaced default-schema))]
      (throw (unremapped-reference [:expectation expectation-name] (vec (sort (map table-label others))))))))

(mu/defn- check-expectation-sql :- :string
  "The SQL the run executes for the expectation named `expectation-name`, whose SQL is `sql`: `sql` reading the temp
  tables of `replacements` and `output-token`, otherwise as written. Throws, in this order, when `sql` holds a comment
  form that [[check-comments]] refuses, when it holds a statement that [[check-statements]] refuses, when it reads a
  table that no key of `replacements` names (matched as [[table-match?]] matches), when it names one table under two
  catalogs ([[check-catalogs]]), or when the SQL the run executes reads a table outside `temp-tables`. Its SQL is the
  author's, so SQL the parser cannot read is a refusal naming the expectation rather than the parser's own escape."
  [driver           :- :keyword
   expectation-name :- :string
   sql              :- :string
   replacements     :- ::data-testing.compile/table-replacements
   output-token     :- [:maybe ::data-testing.compile/output-token]
   temp-tables      :- [:set :string]
   default-schema   :- [:maybe :string]]
  (try
    (check-comments driver [:expectation expectation-name] sql)
    (let [sql (cond-> sql
                output-token (data-testing.compile/replace-output-token output-token))]
      (check-statements driver [:expectation expectation-name] sql)
      (check-expectation-tables driver expectation-name sql replacements default-schema)
      (check-catalogs driver [:expectation expectation-name] sql default-schema)
      (let [query (data-testing.compile/replace-tables driver sql replacements nil
                                                       (sql-source-label [:expectation expectation-name]))]
        (check-rewrite driver query temp-tables [:expectation expectation-name])
        query))
    (catch Exception e
      (cond
        (sql-parsing/parse-error? e)
        (throw (data-testing.errors/ex
                ::data-testing.errors/unparseable-source
                (tru "The SQL of {0} could not be parsed: {1}"
                     (sql-source-label [:expectation expectation-name]) (sql-parsing/parse-error-message e))
                {:expectation expectation-name}))

        (= ::data-testing.errors/unreplaceable-reference (:error-type (ex-data e)))
        (throw (ex-info (ex-message e) (assoc (ex-data e) :expectation expectation-name)))

        :else
        (throw e)))))

(mu/defn- check-input-sql :- :nil
  "Throw when `sql`, the SQL of the input that stands in for `table`, does not parse, and then when it holds a
  statement that [[check-statements]] refuses. Each refusal names the input."
  [driver :- :keyword
   table  :- ::data-testing.schema/table
   sql    :- :string]
  (try
    (check-statements driver [:input table] sql)
    (catch Exception e
      (if (sql-parsing/parse-error? e)
        (throw (data-testing.errors/ex
                ::data-testing.errors/unparseable-source
                (tru "The SQL of {0} could not be parsed: {1}"
                     (sql-source-label [:input table]) (sql-parsing/parse-error-message e))
                (sql-source-data [:input table])))
        (throw e)))))

(mu/defn check-single-select :- :nil
  "Throw `::data-testing.errors/impersonation-statement` unless `sql`, the SQL of `source`, is one SELECT, or one set
  operation of SELECTs, that the parser can check: what the native SQL of a user who is not an admin must be on a
  Database with a connection impersonation policy. Only the parser's verdict is read; the SQL runs as written."
  [driver :- :keyword
   source :- ::sql-source
   sql    :- :string]
  (when-not (= :allowed (:verdict (sql-tools/classify-stmt driver sql "read")))
    (throw (data-testing.errors/ex
            ::data-testing.errors/impersonation-statement
            (tru "The SQL of {0} must be a single SELECT statement that Metabase can check, as a native query on this database must be: the database uses connection impersonation."
                 (sql-source-label source))
            (sql-source-data source)))))

(def ^:private placeholder
  "A `{{...}}` placeholder, with the name inside its braces as the group, whitespace around it excluded."
  #"\{\{\s*([^{}]*?)\s*\}\}")

(mu/defn- check-placeholders :- :nil
  "Throw unless every placeholder in the SQL of expectation `expectation-name` is `output-token`. Whitespace inside
  the braces does not matter and case does, as in [[data-testing.compile/replace-tables]]."
  [expectation-name :- :string
   sql              :- :string
   output-token     :- ::data-testing.compile/output-token]
  (let [token-name (second (re-find placeholder output-token))]
    (when-let [unknown (seq (into []
                                  (comp (remove (fn [[_ placeholder-name]] (= token-name placeholder-name)))
                                        (map first)
                                        (distinct))
                                  (re-seq placeholder sql)))]
      (throw (data-testing.errors/ex
              ::data-testing.errors/unknown-placeholder
              (tru "Expectation \"{0}\" uses placeholders a test does not know: {1}. Write {2} for the output of the query under test."
                   expectation-name (str/join ", " unknown) output-token)
              {:placeholders  (vec unknown)
               :response/keys #{:placeholders}})))))

(def ^:private compares-output
  "The expectation types that compare the output of the query under test."
  #{:equals})

(mr/def ::column-read
  "A column that SQL reads, with the schema and name of its table, all three spelled as Metabase's metadata spells
  them."
  [:map {:closed true}
   [:schema [:maybe :string]]
   [:name   :string]
   [:column :string]])

(mr/def ::column-labels
  [:sequential [:tuple :string [:sequential :string]]])

(mu/defn missing-input-columns-message :- :string
  "The refusal of a test whose inputs lack the columns `column-labels`, each a table's label and the labels of its
  columns. With `max-length`, it names only as many columns as keep it within `max-length` characters, then the count
  of the rest."
  ([column-labels :- ::column-labels]
   (missing-input-columns-message column-labels nil))
  ([column-labels :- ::column-labels
    max-length    :- [:maybe pos-int?]]
   (let [render  (fn [listed]
                   (str/join "; " (for [group (partition-by first listed)]
                                    (str (ffirst group) ": " (str/join ", " (map second group))))))
         message (fn [columns-text]
                   (tru "Test input(s) lack column(s) that the query under test reads: {0}. Declare each in the input for its table, spelled as the table spells it."
                        columns-text))
         pairs   (vec (for [[table columns] column-labels, column columns] [table column]))
         whole   (message (render pairs))]
     (if (or (nil? max-length) (<= (count whole) max-length))
       whole
       (or (some (fn [n]
                   (let [shown (message (if (pos? n)
                                          (tru "{0}, and {1} more column(s)" (render (subvec pairs 0 n))
                                               (- (count pairs) n))
                                          (tru "{0} column(s)" (count pairs))))]
                     (when (<= (count shown) max-length)
                       shown)))
                 (range (dec (count pairs)) -1 -1))
           whole)))))

(mu/defn- missing-input-columns :- [:sequential [:map
                                                 [:table    ::data-testing.schema/table]
                                                 [:columns  [:sequential :string]]
                                                 [:declared [:map-of :string :string]]]]
  "For each rows input, the columns that it lacks, spelled as their table spells them; an input that lacks none is
  left out. An input lacks a column of `columns-read` when the input's table matches the column's table, as
  [[table-match?]] matches with the input's table as `ref`, and no name that the input declares has the same
  [[data-testing.u/column-key]] as the column.
  `:declared` maps a column the input lacks to the input's spelling of it, when the two differ only in case."
  [inputs         :- ::data-testing.schema/inputs
   columns-read   :- [:set ::column-read]
   default-schema :- [:maybe :string]
   ignore-case?   :- :boolean]
  (into []
        (keep (fn [{:keys [table columns format]}]
                (when (= :rows format)
                  (let [declared (into #{} (map #(data-testing.u/column-key ignore-case? (:name %))) columns)
                        missing  (into (sorted-set)
                                       ;; The input is `ref`, so an input without a schema stands for its table in the
                                       ;; default schema; Guard A has already refused one for a qualified reference.
                                       (comp (filter #(table-match? table (select-keys % [:schema :name]) default-schema))
                                             (map :column)
                                             (remove #(contains? declared (data-testing.u/column-key ignore-case? %))))
                                       columns-read)]
                    (when (seq missing)
                      {:table    table
                       :columns  (vec missing)
                       :declared (into {}
                                       (keep (fn [column]
                                               (some #(when (= (data-testing.u/fold-identifier %)
                                                               (data-testing.u/fold-identifier column))
                                                        [column %])
                                                     (map :name columns))))
                                       missing)})))))
        inputs))

(mu/defn validate :- [:map-of :string :string]
  "Refuse the test unless it is complete against the query it tests, the query under test and each expectation name
  only the run's temp tables as the parser reads them, the SQL of each input given as SQL parses and holds no
  statement that [[check-statements]] refuses, and it has at least one expectation. When nothing is refused, returns,
  by expectation name, the SQL a run executes for each expectation written in SQL; otherwise throws a typed refusal
  from [[metabase-enterprise.data-testing.errors]].

  `referenced-tables` are the tables the query under test reads, parsed before any replacement; `rewritten-query`
  is that query after it; `replacements` is the map both it and the expectations are rewritten with, whose values name
  the temp tables everything may read; `output-token`, when given, is the placeholder for the output that expectation
  SQL may write; `default-schema` is the schema an unqualified reference resolves to in the database under test;
  `writes?` says that the query under test modifies existing tables and has no output for an expectation to compare.

  `columns-read`, when given, are the columns of tables that the query under test reads; a rows input is refused when
  its table has a column among them that the input does not declare. `ignore-case?` says whether the database ignores
  case in column names."
  [driver :- :keyword
   {:keys [inputs expectations referenced-tables rewritten-query replacements output-token default-schema writes?
           columns-read ignore-case?]}
   :- [:map {:closed true}
       [:inputs              ::data-testing.schema/inputs]
       [:expectations        ::data-testing.schema/expectations]
       [:referenced-tables   [:set ::data-testing.schema/table]]
       [:rewritten-query :string]
       [:replacements        ::data-testing.compile/table-replacements]
       [:output-token        {:optional true} [:maybe ::data-testing.compile/output-token]]
       [:default-schema      [:maybe :string]]
       [:writes?             {:optional true} :boolean]
       [:columns-read        {:optional true} [:maybe [:set ::column-read]]]
       [:ignore-case?        {:optional true} :boolean]]]
  (when-let [missing (seq (missing-inputs inputs referenced-tables default-schema))]
    (throw (data-testing.errors/ex
            ::data-testing.errors/missing-inputs
            (tru "The query under test reads or modifies table(s) with no declared test input: {0}. Add an input for each."
                 (str/join ", " (map table-label missing)))
            {:tables (mapv table-label missing)
             :response/keys #{:tables}})))
  (when-let [unused (seq (unused-inputs inputs referenced-tables default-schema))]
    (throw (data-testing.errors/ex
            ::data-testing.errors/unused-inputs
            (tru "Test input(s) declared for table(s) the query under test neither reads nor modifies: {0}. Remove them."
                 (str/join ", " (map table-label unused)))
            {:tables (mapv table-label unused)
             :response/keys #{:tables}})))
  (when-let [colliding (seq (colliding-inputs inputs default-schema))]
    (throw (data-testing.errors/ex
            ::data-testing.errors/duplicate-input-table
            (tru "Duplicate test inputs; each input table may be declared only once: {0}"
                 (str/join ", " colliding))
            {:tables (vec colliding)
             :response/keys #{:tables}})))
  (when-let [{expectation-name :name} (and writes? (first (filter (comp compares-output :type) expectations)))]
    (throw (data-testing.errors/ex
            ::data-testing.errors/no-output
            (tru "Expectation {0} compares the output of the query under test, which modifies existing tables and has no output. Use an `empty` expectation whose SQL reads the tables the query under test modifies."
                 (pr-str expectation-name))
            {:expectation expectation-name})))
  (when-let [missing (seq (missing-input-columns inputs (or columns-read #{}) default-schema
                                                 (boolean ignore-case?)))]
    (let [column-labels (vec (for [{:keys [table columns declared]} missing]
                               [(table-label table)
                                (vec (for [column columns]
                                       (if-let [spelled (declared column)]
                                         (tru "{0} (declared as {1}, which differs in case)" column spelled)
                                         column)))]))]
      (throw (data-testing.errors/ex
              ::data-testing.errors/missing-input-columns
              (missing-input-columns-message column-labels)
              {:tables        (mapv (comp table-label :table) missing)
               :columns       (into {} (map (juxt (comp table-label :table) :columns)) missing)
               :column-labels column-labels
               :response/keys #{:tables :columns}}))))
  (let [temp-tables        (into #{} (map :table) (vals replacements))
        _                  (check-rewrite driver rewritten-query temp-tables nil)
        _                  (doseq [{:keys [table format sql]} inputs
                                   :when                      (= :sql format)]
                             (check-input-sql driver table sql))
        expectation->query (into {}
                                 (keep (fn [{:keys [name sql]}]
                                         (when sql
                                           (when output-token
                                             (check-placeholders name sql output-token))
                                           [name (check-expectation-sql driver name sql replacements output-token
                                                                        temp-tables default-schema)])))
                                 expectations)]
    (when (empty? expectations)
      (throw (data-testing.errors/ex
              ::data-testing.errors/no-expectations
              (tru "The test has no expectations, so it checks nothing. Add at least one.")
              {})))
    expectation->query))
