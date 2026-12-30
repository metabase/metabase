(ns metabase.metabot.table-utils
  "Shared table utilities for enterprise modules."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.query-analyzer :as query-analyzer]
   [metabase.util :as u]
   [toucan2.core :as t2]
   [toucan2.realize :as t2.realize])
  (:import
   (java.io StringWriter Writer)
   (org.apache.commons.text.similarity LevenshteinDistance)))

(set! *warn-on-reflection* true)

;; some arbitrary limits
(def ^:private max-database-tables
  "If the number of tables in the database doesn't exceed this number, we send them all to the agent."
  100)

(def ^:private max-schema-sample-tables
  "If the number of tables in the database doesn't exceed this number, we send them all to the agent."
  10)

(defn database-tables
  "Get database tables formatted for AI context, with proper permissions filtering.

  Options:
  - :all-tables-limit - Maximum number of tables to return (default: 100)
  - :priority-tables - Collection of tables to prioritize (will be included first)
  - :exclude-table-ids - Set of table IDs to exclude from the results

  Returns tables formatted with :name, :schema, :description, and :columns."
  ([database-id]
   (database-tables database-id nil))
  ([database-id {:keys [all-tables-limit priority-tables exclude-table-ids]
                 :or {all-tables-limit max-database-tables
                      priority-tables []
                      exclude-table-ids #{}}}]
   (let [priority-table-ids (set (map :id priority-tables))
         ;; Fetch most viewed tables, excluding priority tables and excluded tables
         fill-tables (metabot.db/most-viewed-tables-visible-to-current-user database-id all-tables-limit)
         fill-tables (remove #(or (priority-table-ids (:id %))
                                  (exclude-table-ids (:id %))) fill-tables)
         fill-tables (t2/hydrate fill-tables :fields)
         priority-tables (t2/hydrate priority-tables :fields)
         all-tables (concat priority-tables fill-tables)
         all-tables (take all-tables-limit all-tables)]
     (mapv (fn [{:keys [fields] :as table}]
             (merge (select-keys table [:id :name :schema :description])
                    {:columns (mapv (fn [{:keys [database_type] :as field}]
                                      (merge (select-keys field [:id :name :description])
                                             {:data_type database_type}))
                                    fields)}))
           all-tables))))

(defn get-tables
  "Get information about the tables in a given database.

  Returns a map with :structured-output containing :database and :tables info.
  This is the handler for the /get-tables tool endpoint."
  [{:keys [database-id]}]
  {:structured-output
   {:database (metabot.db/database-summary database-id)
    :tables   (database-tables database-id)}})

(defn similar?
  "Check if two strings are similar using Levenshtein distance with a max distance of 4."
  [left right]
  (cond
    ;; One empty, one non-empty are not similar
    (not= (empty? left) (empty? right)) false
    ;; Use Levenshtein distance for other cases
    :else
    (let [max-distance 4
          matcher (LevenshteinDistance. (int max-distance))]
      (nat-int? (.apply matcher (u/lower-case-en left) (u/lower-case-en right))))))

(defn matching-tables?
  "Check if two table maps match based on name similarity and optionally schema similarity.

  Uses fuzzy string matching (Levenshtein distance) to determine if two table references
  likely refer to the same table, even with typos or case differences.

  Args:
  - First table map with :name and :schema keys
  - Second table map with :name and :schema keys
  - Options map with :match-schema? boolean flag

  Returns:
  Boolean indicating whether the tables are considered a match."
  [{tschema :schema, tname :name} {uschema :schema, uname :name} {:keys [match-schema?]}]
  (and (similar? uname tname)
       (or (not match-schema?)
           (nil? uschema)
           (nil? tschema)
           (similar? uschema tschema))))

(defn find-matching-tables
  "Find tables in the database that are similar to the unrecognized tables using fuzzy matching.

  This function performs fuzzy string matching using Levenshtein distance to find tables
  that might be referenced with typos or slight variations in name. It respects user
  permissions and only returns tables the current user can view.

  Args:
  - database-id: ID of the database to search in
  - unrecognized-tables: Collection of table maps with :name and :schema keys that need matching
  - used-ids: Collection of table IDs to exclude from results (already recognized tables)

  Returns:
  A vector of realized Table model instances that match the unrecognized tables."
  [database-id unrecognized-tables used-ids]

  (into []
        (keep (fn [table]
                (when (some #(matching-tables? table % {:match-schema? false}) unrecognized-tables)
                  (t2.realize/realize table))))
        (metabot.db/visible-tables-excluding database-id used-ids)))

(defn used-tables-from-ids
  "Return table info for `table-ids` in the same shape as [[used-tables]].

  Useful for cases where you don't have a native query (e.g. python transforms), but do have a seq of used table ids."
  [database-id table-ids]
  (if-not (seq table-ids)
    []
    (metabot.db/visible-table-summaries-for-current-user database-id table-ids)))

(defn used-tables
  "Return all tables used in the query, including fuzzy-matched ones.

  This function analyzes a native SQL query to identify all referenced tables.
  It handles two types of table references:
  1. Recognized tables - Tables that already exist as model instances in Metabase
  2. Unrecognized tables - Table names from the query that need fuzzy matching

  For unrecognized tables, it performs fuzzy string matching using Levenshtein distance
  to find similar table names in the database (handling typos, case differences, etc.).
  All results respect user permissions - only tables the current user can view are returned.

  Args:
  - query: A query map containing :database key and native SQL content
  - Options map with :fail-on-parse-error? boolean flag: throw when the parser cannot read the SQL, instead of
    returning no tables

  Returns:
  A sequence of table model instances representing all tables used in the query,
  both directly recognized and fuzzy-matched ones."
  ([query]
   (used-tables query nil))
  ([{:keys [database] :as query} {:keys [fail-on-parse-error?]}]
   (let [analysis-result (query-analyzer/tables-for-native query
                                                           :all-drivers-trusted? true
                                                           :fail-on-parse-error? (boolean fail-on-parse-error?))
         queried-tables (->> analysis-result
                             :tables
                             (map #(set/rename-keys % {:table :name, :table-id :id})))
         {recognized-tables true, unrecognized-tables false} (group-by t2/instance? queried-tables)
         recognized-tables (used-tables-from-ids database (keep :id recognized-tables))]
     (concat recognized-tables
             (find-matching-tables database unrecognized-tables (map :id recognized-tables))))))

(def ^:private max-named-tables
  "Maximum number of tables that [[tables-named-in-sql]] returns. The LLM gets the columns of each one."
  10)

(def ^:private max-table-references
  "Maximum number of possible table names from one SQL text that one look-up reads from the app DB."
  500)

(def ^:private sql-name-pattern
  "One SQL name: `\"my table\"`, `` `my table` `` or `my_table`."
  "(?:\"(?:\"\"|[^\"]++)*+\"|`(?:``|[^`]++)*+`|[\\p{L}_][\\p{L}\\p{N}_$]*+)")

(def ^:private bracket-name-pattern
  "One SQL Server name in brackets: `[my table]`."
  ;; https://learn.microsoft.com/en-us/sql/relational-databases/databases/database-identifiers#bracket-delimited-identifiers
  ;; Does not support a bracket inside a name, such as `[a]]b]`. Metabase uses `[[ ]]` for optional clauses:
  ;; `[[JOIN [orders]]]` has the name `[orders]`, not `[orders]]]`. The lookbehind skips the second `[` of `[[`.
  "(?<!\\[)\\[[^\\[\\]]++\\]")

(def ^:private sql-name-regex
  "Matches each part of a name that [[sql-token-regex]] found, in the SQL of any driver."
  (re-pattern (str bracket-name-pattern "|" sql-name-pattern)))

(defn- line-comment-start
  "The pattern for the start of a comment that ends with the line, such as `-- a comment`, in the SQL of `driver`."
  [driver]
  (let [driver-is? #(isa? driver/hierarchy driver %)]
    (cond
      ;; https://dev.mysql.com/doc/refman/8.4/en/comments.html
      ;; https://docs.cloud.google.com/bigquery/docs/reference/standard-sql/lexical#comments
      (some driver-is? [:mysql :bigquery-cloud-sdk])
      "(?:--|#)"

      ;; https://clickhouse.com/docs/sql-reference/syntax#comments
      (driver-is? :clickhouse)
      "(?:--|//|#)"

      ;; From the Snowflake dialect of sqlglot: `COMMENTS = ["--", "//", ("/*", "*/")]`.
      ;; https://github.com/tobymao/sqlglot/blob/v30.20.0/sqlglot/dialects/snowflake.py
      (driver-is? :snowflake)
      "(?:--|//)"

      ;; https://www.postgresql.org/docs/current/sql-syntax-lexical.html#SQL-SYNTAX-COMMENTS
      :else
      "--")))

(defn- name-pattern
  "The pattern for one name in the SQL of `driver`. Only SQL Server names can be in brackets."
  [driver]
  (if (isa? driver/hierarchy driver :sqlserver)
    (str "(?:" bracket-name-pattern "|" sql-name-pattern ")")
    sql-name-pattern))

(defn- backslash-escapes?
  "Whether a backslash in a text value is an escape in the SQL of `driver` by default: `'it\\'s'` is one text value."
  [driver]
  (boolean
   (some #(isa? driver/hierarchy driver %)
         [;; https://dev.mysql.com/doc/refman/8.4/en/string-literals.html
          :mysql
          ;; https://docs.cloud.google.com/bigquery/docs/reference/standard-sql/lexical#escape_sequences
          :bigquery-cloud-sdk
          ;; https://clickhouse.com/docs/sql-reference/syntax#string
          :clickhouse
          ;; https://docs.snowflake.com/en/sql-reference/data-types-text#escape-sequences-in-single-quoted-string-constants
          :snowflake
          ;; The parent of Databricks and Spark SQL.
          ;; https://docs.databricks.com/aws/en/sql/language-manual/data-types/string-type#literals
          ;; https://spark.apache.org/docs/latest/sql-ref-literals.html#string-literal
          :hive-like
          ;; Not as its parent Postgres: a text value needs `\\` for one backslash.
          ;; https://docs.aws.amazon.com/redshift/latest/dg/pattern-matching-conditions-posix.html
          :redshift])))

(defn- text-value-pattern
  "The pattern for one text value, such as `'paid'`, in the SQL of `driver`."
  [driver]
  (if (backslash-escapes? driver)
    ;; The last part, `\\.`, is for an escape outside of a text value. Without it, after a quote that is not closed, each
    ;; `\'` starts a new search to the end of the SQL. 50,000 of them take more than 10 seconds.
    "'(?:''|\\\\.|[^'\\\\]++)*+'|\\\\."
    ;; https://www.postgresql.org/docs/current/sql-syntax-lexical.html#SQL-SYNTAX-STRINGS
    "'(?:''|[^']++)*+'"))

(defn- sql-token-regex
  "Matches one token of a SQL text for `driver`. Group 1 is a comment. Group 2 is a name, with its dots:
  `schema.table`."
  ;; `FROM a.b -- it's` has three tokens: `FROM`, `a.b` and the comment. The first token that starts wins, so `'` in a
  ;; comment and `--` in a text value are safe. Keep the possessive quantifiers (`*+`): they do not backtrack, and the
  ;; SQL can be very long. https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/regex/Pattern.html
  ;; `{{ #` is one token, so the `#` of a template tag that is not closed does not start a comment.
  [driver]
  (re-pattern (str "(?s)(" (line-comment-start driver) "[^\r\n]*+|/\\*.*?(?:\\*/|\\z))"
                   "|" (text-value-pattern driver)
                   "|\\{\\{[^{}]*+\\}\\}"
                   "|\\{\\{\\s*+#"
                   "|(" (name-pattern driver) "(?:\\s*+\\.\\s*+" (name-pattern driver) ")*+)"
                   "|\\S")))

(defn- split-backticks
  "Split a name in backticks at its dots, as BigQuery does: `` `project.schema.table` `` has three parts.
  Return other names unchanged, in a vector."
  ;; https://docs.cloud.google.com/bigquery/docs/reference/standard-sql/lexical#table_names
  [sql-name]
  (if (str/starts-with? sql-name "`")
    (map #(str "`" % "`")
         (str/split (subs sql-name 1 (dec (count sql-name))) #"\."))
    [sql-name]))

(defn- drop-brackets
  "`[my table]` -> `my table`. Return other names unchanged."
  ;; Without quotes, the look-up ignores case. SQL Server does too, unless the collation of the database is
  ;; case-sensitive. https://learn.microsoft.com/en-us/sql/relational-databases/databases/database-identifiers
  [sql-name]
  (if (str/starts-with? sql-name "[")
    (subs sql-name 1 (dec (count sql-name)))
    sql-name))

(defn- next-slot
  "The slot after `token` in a list of tables such as `FROM orders AS o, products p`, or nil outside of such a list.
  `slot` is the slot of `token` itself.

    FROM -> :table    orders -> :alias    AS -> :alias-name    o -> :comma    the comma -> :table"
  ;; Do not rely on a clause keyword to end the list, because it can have a typo. In `FROM orders GRUOP BY a, b`, `BY`
  ;; ends the list: it is not a comma. FORM is a typo of FROM.
  [slot [token _ dotted-name]]
  (let [word (u/lower-case-en token)]
    (cond
      (#{"from" "form" "join"} word)                 :table
      (and (= "," word) (#{:alias :comma} slot))     :table
      (and (= "as" word) (= :alias slot))            :alias-name
      (and dotted-name (= :table slot))              :alias
      (and dotted-name (#{:alias :alias-name} slot)) :comma)))

(defn- table-reference
  "The `{:schema … :table …}` that `dotted-name` can mean, or nil.

  A name without a schema counts only when `table-slot?`: it is in the place of a table, as after FROM."
  [table-slot? dotted-name]
  (let [parts  (->> (re-seq sql-name-regex dotted-name)
                    (mapcat split-backticks)
                    (map drop-brackets))
        table  (last parts)
        schema (last (butlast parts))]
    (when (and table (or schema table-slot?))
      {:schema schema, :table table})))

(defn- table-reference-without-schema
  "Like [[table-reference]], but only for a name in the place of a table, and with a nil `:schema`:
  `FROM shop.orders` gives the table `orders`."
  [table-slot? dotted-name]
  (when table-slot?
    (some-> (table-reference table-slot? dotted-name)
            (assoc :schema nil))))

(defn- possible-table-references
  "The names in `sql` that can be tables, in the order of the SQL. Most of them are not tables: `o.status` is one too.

  `->reference` makes the reference from a name and whether it is in the place of a table: [[table-reference]] or
  [[table-reference-without-schema]]."
  [driver sql ->reference]
  (let [tokens (remove second (re-seq (sql-token-regex driver) sql))
        slots  (reductions next-slot nil tokens)]
    (into []
          (comp (keep (fn [[slot [_ _ dotted-name]]]
                        (when dotted-name
                          (->reference (= :table slot) dotted-name))))
                (distinct)
                (take max-table-references))
          (map vector slots tokens))))

(defn- comparable-name
  "`sql-name` without quotes and in lower case. Use it only to sort: it is not an exact match."
  [sql-name]
  (some-> sql-name (str/replace #"[\"`]" "") u/lower-case-en))

(defn- reference-key
  [{:keys [schema table]}]
  [(comparable-name schema) (comparable-name table)])

(defn- matching-table-ids
  "The IDs of the tables that match `references` exactly, in the order of `references`. Checks no permissions."
  [database-id references]
  (let [key->position (zipmap (distinct (map reference-key references)) (range))
        last-position (count references)
        ;; A reference without a schema matches a table in any schema.
        position      (fn [row]
                        (min (key->position (reference-key row) last-position)
                             (key->position (reference-key {:table (:table row)}) last-position)))]
    (->> (metabot.db/query-table-references database-id references)
         (sort-by (juxt position :table-id))
         (mapv :table-id))))

(defn- table-ids-named-in-sql
  "The IDs of the tables that `sql` names, in the order of the SQL. Checks no permissions.

  Ignores the schemas in the SQL when no table matches with its schema, as [[used-tables]] does for a table that it
  does not recognize."
  [database-id driver sql]
  (let [matching-ids #(matching-table-ids database-id (possible-table-references driver sql %))]
    ;; The schema in the SQL can differ from the schema that we store. For `FROM shop.orders`, MySQL tables have a nil
    ;; schema. For `FROM sales.orders`, Databricks tables can have the schema `cat.sales`: see `:multi-level-schema`.
    (or (not-empty (matching-ids table-reference))
        (matching-ids table-reference-without-schema))))

(defn- limit-named-tables
  "At most [[max-named-tables]] of `tables`, in the same order.

  Takes one table per name in turn, so that a name in many schemas does not use up the limit. With a limit of 3:

    a.orders, b.orders, c.orders, a.products   ->   a.orders, b.orders, a.products"
  [tables]
  (let [table-name   (comp u/lower-case-en :name)
        name->tables (group-by table-name tables)
        ;; A map does not keep the order of its keys, so take the names from `tables`.
        table-groups (map name->tables (distinct (map table-name tables)))
        kept         (into #{} (take max-named-tables) (apply m/interleave-all table-groups))]
    (filterv kept tables)))

(defn tables-named-in-sql
  "Return the tables that the text of the native `query` names, in the same shape as [[used-tables]].

  Does not parse the SQL, so it also works for SQL with a syntax error:

    SELECT status, COUNT(* FROM orders   ->   the table `orders`

  Finds exact table names only, and only tables that the current user can query. Returns at most [[max-named-tables]]
  tables, in the order of the SQL, chosen as in [[limit-named-tables]]. Can return a table that the SQL does not use,
  such as one with the name of a CTE, or one from another schema when no table matches with its schema.
  Returns nil when the query is not SQL."
  [{:keys [database] :as query}]
  (let [sql    (lib/raw-native-query query)
        driver (driver.u/database->driver database)]
    (when (and (string? sql)
               (isa? driver/hierarchy driver :sql))
      (let [table-ids (table-ids-named-in-sql database driver sql)
            id->table (u/index-by :id (used-tables-from-ids database table-ids))]
        (limit-named-tables (keep id->table table-ids))))))

(defn- format-escaped
  [^String identifier ^Writer writer]
  (if (re-matches #"[\p{Alpha}_][\p{Alnum}_]*" identifier)
    (.append writer identifier)
    (do
      (.append writer \")
      (doseq [^Character c identifier]
        (when (= c \")
          (.append writer c))
        (.append writer c))
      (.append writer \"))))

(defn- format-field-ddl
  [{:keys [^String database_type], fname :name} ^Writer writer]
  (format-escaped fname writer)
  (.append writer " ")
  (.append writer database_type))

(defn- format-column-ddl
  [{:keys [^String data_type], fname :name} ^Writer writer]
  (format-escaped fname writer)
  (.append writer " ")
  (.append writer data_type))

(defn- format-table-ddl
  [{:keys [schema fields columns], tname :name} ^Writer writer]
  (.append writer "CREATE TABLE ")
  (when (seq schema)
    (format-escaped schema writer)
    (.append writer \.))
  (format-escaped tname writer)
  (.append writer " (")
  (when (seq fields)
    (.append writer "\n  ")
    (format-field-ddl (first fields) writer)
    (doseq [field (rest fields)]
      (.append writer ",\n  ")
      (format-field-ddl field writer)))
  (when (seq columns)
    (.append writer "\n  ")
    (format-column-ddl (first columns) writer)
    (doseq [column (rest columns)]
      (.append writer ",\n  ")
      (format-column-ddl column writer)))
  (.append writer "\n);"))

(defn- format-schema-ddl
  [tables]
  (let [sw (StringWriter.)]
    (doseq [table tables]
      (format-table-ddl table sw)
      (.append sw \newline))
    (str sw)))

(defn schema-sample
  "Returns the DDL for the tables available in the given schema"
  ([query]
   (schema-sample query nil))
  ([{:keys [database] :as query} {:keys [all-tables-limit] :or {all-tables-limit max-schema-sample-tables}}]
   (let [tables (metabot.db/table-names database (inc all-tables-limit))
         tables (if (> (count tables) all-tables-limit)
                  (used-tables query)
                  tables)
         tables (t2/hydrate tables :fields)]
     (format-schema-ddl tables))))

(defn schema-full
  "Returns the DDL for all tables in a database."
  [database-id]
  ;; Do not hydrate `:fields`: `database-tables` gives `:columns`, and both make the DDL list each column twice.
  (format-schema-ddl (database-tables database-id)))
