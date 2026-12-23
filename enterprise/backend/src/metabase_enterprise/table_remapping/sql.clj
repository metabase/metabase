(ns metabase-enterprise.table-remapping.sql
  "Points SQL at the copies of tables: replaces each reference to a table that has a copy with the copy."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(mr/def ::table-spec
  "The schema and the name of a warehouse table, as the warehouse has them."
  [:map {:closed true}
   [:schema :string]
   [:table  :string]])

(mr/def ::copies
  "The copy of each table that has one."
  [:map-of ::table-spec ::table-spec])

(mr/def ::replacements
  "What [[rewrite-sql]] replaces in the SQL of one Database: see [[table-replacements]]."
  [:map {:closed true}
   [:tables     [:map-of ::table-spec [:map {:closed true} [:schema {:optional true} :string] [:table :string]]]]
   [:unresolved [:map-of :string [:sequential ::table-spec]]]])

(defn- only-in-default-schema?
  "Whether a table name without a schema, in SQL that runs on `database` in the current connection scope, can name only a
  table of its default schema. See [[driver.sql/unqualified-names-only-in-default-schema?]]."
  [driver {:keys [default_schema] :as database}]
  (and (some? default_schema)
       (driver.sql/unqualified-names-only-in-default-schema?
        driver
        (driver.conn/without-resolution-telemetry
         (driver.conn/effective-details (driver.u/ensure-lib-database database)))
        default_schema)))

(defn- unqualified-tables
  "The `tables` that a table name without a schema can name in `database`, as `{:named [...] :unresolved [...]}`: such a
  name is certainly a table of `:named`, and may be one of `:unresolved`.

  The name is in the default schema, but a warehouse can look in other schemas too (the `search_path` of Postgres) when
  the default one has no table of that name. So a table of another schema is `:unresolved`, unless Metabase knows an
  active Table of its name in the default schema, or the warehouse looks only in the default schema, as ClickHouse
  does. Every table is, when the default schema is not known.

  Case decides which table an unquoted name is, and how differs by warehouse: `orders` is never `Orders` on Postgres,
  and always is on SQL Server. So when a table of the default schema and another one of `tables` have names that differ
  only in case, both are `:unresolved`. So is one of a schema that is the default one in another case."
  [driver {:keys [default_schema] :as database} tables]
  (let [default?     #(= default_schema (:schema %))
        same-name    (vals (group-by (comp u/lower-case-en :table) tables))
        {defaults true others false}  (group-by #(boolean (some default? %)) same-name)
        {named true ambiguous false}  (group-by #(apply = (map :table %)) defaults)
        others       (when-not (only-in-default-schema? driver database)
                       (apply concat others))
        known        (if (and default_schema (seq others))
                       (table-remapping.db/active-table-names-in-schema (:id database) default_schema
                                                                        (into [] (comp (map :table) (distinct)) others))
                       #{})
        known-other? (fn [{:keys [schema table]}]
                       (and (contains? known table)
                            (not= (u/lower-case-en schema) (u/lower-case-en default_schema))))]
    {:named      (filter default? (apply concat named))
     :unresolved (concat (apply concat ambiguous) (remove known-other? others))}))

(mu/defn table-replacements :- ::replacements
  "What [[rewrite-sql]] needs to point the SQL that runs on `database` at `copies`:

    - `:tables`, the replacement of each table reference, as [[sql-tools/replace-names]] takes it.
    - `:unresolved`, a map of placeholder to tables. SQL that holds the placeholder after the replacement names a table
      without its schema, and it is not known whether that is one of the tables.

  Reads the app DB, so call it once for all the SQL of a query."
  [driver   :- :keyword
   database :- :map
   copies   :- ::copies]
  (let [{:keys [named unresolved]} (unqualified-tables driver database (keys copies))
        ;; an empty schema matches only a reference without one
        unqualified                #(assoc % :schema "")
        ;; A stored name is as the warehouse has it, so quote it: unquoted, some warehouses change its case.
        quoted                     (update-vals copies (fn [copy] (update-vals copy #(sql.u/quote-name driver :table %))))
        placeholder->tables        (into {}
                                         (map-indexed (fn [i [_ tables]]
                                                        [(format "__mb_unresolved_%d__" i) (vec tables)]))
                                         (group-by (comp u/lower-case-en :table) unresolved))]
    {:tables     (into quoted
                       (concat
                        (for [table named]
                          [(unqualified table) (get quoted table)])
                        (for [[placeholder tables] placeholder->tables
                              table                tables]
                          [(unqualified table) {:table placeholder}])))
     :unresolved placeholder->tables}))

(defn- check-resolved
  "Throw when `rewritten` SQL holds a placeholder of `unresolved`, see [[table-replacements]]."
  [rewritten unresolved]
  (doseq [[placeholder tables] unresolved
          :when                (str/includes? rewritten placeholder)]
    (throw (ex-info (tru (str "This query names the table {0} without its schema, so Metabase can''t tell whether it "
                              "means a table that has a copy. Add the schema to the name: {1}.")
                         (:table (first tables))
                         (str/join ", " (sort (map #(str (:schema %) "." (:table %)) tables))))
                    {:type qp.error-type/invalid-query}))))

(def ^:private driver->unquoted-case
  "How the warehouse of a driver reads an unquoted table name, as the `:unquoted-case` of [[sql-tools/replace-names]],
  for the drivers where this is certain: Postgres folds the name to lower case, and ClickHouse takes it as written. For
  the others it depends on a setting or on the collation of the server, so a name matches a copied table in any case."
  {:postgres   :lower
   :clickhouse :exact})

(mu/defn rewrite-sql :- :string
  "Parse `sql` and replace every reference to a table that has a copy with the copy, as `replacements` of
  [[table-replacements]] say: a reference whose `(schema, table)`, in any catalog, is that of the table, and one without
  a schema that resolves to the table. An unquoted name is compared as the warehouse reads it, see
  [[driver->unquoted-case]]. Returns the rewritten SQL.

  Never returns SQL that may still read a table that has a copy: throws `ex-info` with `:type qp.error-type/qp` on parse
  failure, and with `:type qp.error-type/invalid-query` when a reference without a schema may name such a table."
  [driver                      :- :keyword
   sql                         :- :string
   {:keys [tables unresolved]} :- ::replacements]
  (let [rewritten (try
                    (sql-tools/replace-names driver sql {:tables tables}
                                             {:allow-unused? true
                                              :unquoted-case (driver->unquoted-case driver)})
                    (catch Exception e
                      (throw (ex-info "Cannot parse the SQL to point it at the copies of its tables"
                                      {:type   qp.error-type/qp
                                       :sql    sql
                                       :driver driver}
                                      e))))]
    (check-resolved rewritten unresolved)
    rewritten))
