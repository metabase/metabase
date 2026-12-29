(ns metabase.metabot.query-analyzer
  "Integration with `sql-tools`, which parses native SQL queries. All SQL-specific logic is in `sql-tools,
  the purpose of this namespace is to:

  1. Translate Metabase-isms into generic SQL that `sql-tools` can understand.
  2. Encapsulate Metabase-specific business logic."
  (:require
   [clojure.string :as str]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.query-analyzer.parameter-substitution :as nqa.sub]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.util :as u]))

;; NOTE: be careful when adding square braces, as the rules for nesting them are different.
(def ^:private quotes "\"`")

(defn- quote-stripper
  "Construct a function which unquotes values which use the given character as their quote."
  [quote-char]
  (let [doubled (str quote-char quote-char)
        single  (str quote-char)]
    #(-> (subs % 1 (dec (count %)))
         (str/replace doubled single))))

(def ^:private quote->stripper
  "Pre-constructed lambdas, to save some memory allocations."
  (zipmap quotes (map quote-stripper quotes)))

(defn- strip-quotes [value]
  (if-let [f (quote->stripper (first value))]
    (f value)
    value))

(defn- normalized-key [value]
  (u/lower-case-en (strip-quotes value)))

(defn table-reference
  "Used by tests"
  ([db-id table]
   (table-reference db-id nil table))
  ([db-id schema table]
   (metabot.db/query-table-reference db-id (some-> schema name) (name table))))

(defn- strip-redundant-table-refs
  "Strip out duplicate references, and unqualified references that are shadowed by found or qualified ones."
  [references]
  (let [qualified? (into #{} (comp (filter :schema) (map :table)) references)]
    (into #{}
          (filter (fn [{:keys [schema table]}]
                    (or schema (not (qualified? table)))))
          references)))

(defn- consolidate-tables [analyzed-tables database-tables]
  (let [->schema-key          (comp u/lower-case-en :schema)
        ->table-key           (comp u/lower-case-en :table)
        table->records        (group-by ->table-key database-tables)
        schema+table->records (group-by (juxt ->schema-key ->table-key) database-tables)]
    (strip-redundant-table-refs
     (mapcat (fn [{:keys [schema table] :as reference}]
               (or (if schema
                     (schema+table->records [(normalized-key schema) (normalized-key table)])
                     (table->records (normalized-key table)))
                   [(update-vals reference strip-quotes)]))
             analyzed-tables))))

(defn- table-refs-for-query
  "Given the results of query analysis, return references to the corresponding tables and cards."
  [tables db-id]
  (consolidate-tables
   tables
   (when (seq tables)
     (metabot.db/query-table-references db-id tables))))

(defn- tables-via-sql-tools
  "Returns a set of table identifiers that (may) be referenced in the given card's query.
  Errs on the side of optimism: i.e., it may return tables that are *not* in the query, and is unlikely to fail
  to return tables that are in the query."
  [driver query opts]
  (let [db-id (:database query)
        sql-str (:query (nqa.sub/replace-tags query))
        tables (sql-tools/referenced-tables-raw driver sql-str (select-keys opts [:fail-on-parse-error?]))]
    {:tables (table-refs-for-query tables db-id)}))

;; Keeping this multimethod private for now, need some hammock time on what to expose to drivers.
(defmulti ^:private tables-for-native*
  "Returns a set of table identifiers that (may) be referenced in the given card's query.
  Errs on the side of optimism: i.e., it may return tables that are *not* in the query, and is unlikely to fail
  to return tables that are in the query.

  If it is unable to analyze the query, it should return an error of the form `:query-analysis.error/...`"
  {:arglists '([driver query opts])}
  (fn [driver _query _opts] driver)
  :hierarchy #'driver/hierarchy)

(defmethod tables-for-native* :default
  [_driver _query _opts]
  :query-analysis.error/driver-not-supported)

(defmethod tables-for-native* :sql
  [driver query opts]
  (if (or (:all-drivers-trusted? opts)
          (driver.u/trusted-for-table-permissions? driver))
    (tables-via-sql-tools driver query opts)
    {:error :query-analysis.error/driver-not-supported}))

(defn tables-for-native
  "Returns a set of table identifiers that (may) be referenced in the given card's query.
  Takes an options :mode option, which determines the complexity of queries it can handle, and what types of false
  positives it may return.
  With `:fail-on-parse-error?`, throws when the parser cannot read the SQL, instead of returning no tables."
  [query & {:as opts}]
  (let [driver (driver.u/database->driver (:database query))]
    (tables-for-native* driver query opts)))
