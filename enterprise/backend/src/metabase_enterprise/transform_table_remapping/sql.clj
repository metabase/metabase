(ns metabase-enterprise.transform-table-remapping.sql
  "Points SQL at the replacements of remapped tables."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.transform-table-remapping.db :as transform-table-remapping.db]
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

(def ^:private no-level
  "The value of an identifier level that the driver does not emit."
  "")

(mr/def ::table-spec
  "A warehouse table by the levels of its identifier: `:db` is the catalog, or the database of a driver without schemas
  such as MySQL. A level that the driver does not emit is absent or empty."
  [:map {:closed true}
   [:db     {:optional true} [:maybe :string]]
   [:schema {:optional true} [:maybe :string]]
   [:table  :string]])

(defn prune-no-level
  "Remove map keys whose values are the storage `\"\"` sentinel. Used by callers
   that need to drop absent slots before passing the map to a downstream tool
   (e.g. SQLGlot's `replace-names` matcher, which treats absent keys as wildcards
   but would match an empty string literally)."
  [m]
  (into {} (remove (fn [[_ v]] (= no-level v))) m))

(defn table-spec->sqlglot-key
  "Translate our `::table-spec` (`{:db :schema :table}` with our AST-position vocab,
   where `:db` ↔ `Table.catalog` and `:schema` ↔ `Table.db`) into the slot vocabulary
   [[metabase.sql-tools.core/replace-names]] (SQLGlot) expects: `:schema` for SQLGlot's `db`
   position (the leftmost in `db.tbl`). The catalog position is left out of the key, so a
   key matches a reference in any catalog and the replacement leaves the catalog as written.

   The translation:
     - Our `:schema` -> SQLGlot's `:schema` (same name, same slot — unchanged).
     - Our `:db`     -> dropped *if* `:schema` is also populated
                        (i.e. 3-part SQL Server/BigQuery shape),
                        otherwise SQLGlot's `:schema` (the 2-part MySQL case
                        where our `:db` IS the leftmost qualifier in the SQL).

   `\"\"` sentinels are pruned (`prune-no-level`) so SQLGlot treats absent slots
   as wildcards rather than matching the literal empty string."
  [{:keys [db schema table] :as spec}]
  (let [pruned (prune-no-level spec)
        db?    (contains? pruned :db)
        sch?   (contains? pruned :schema)]
    (cond-> {:table table}
      (and db? sch?) (assoc :schema schema)
      (and db? (not sch?)) (assoc :schema db)
      (and (not db?) sch?) (assoc :schema schema))))

(defn build-table-replacements
  "Convert a `{from-spec to-spec}` remappings map into the format expected by
   [[sql-tools/replace-names]]. SQLGlot handles quoting internally based on the
   dialect, so we pass raw identifiers."
  [remappings]
  (into {}
        (map (fn [[from-spec to-spec]]
               [(table-spec->sqlglot-key from-spec)
                (table-spec->sqlglot-key to-spec)]))
        remappings))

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

(defn- unqualified-from-specs
  "The from-specs of `remappings` that a table name without a namespace in front can name in `database`, as
  `{:named [...] :unresolved [...]}`: such a name is certainly a table of `:named`, and may be one of `:unresolved`.

  A name without a namespace is in the database that the connection opens for a driver without schemas, such as MySQL.
  For any other driver it is in the default schema, but a warehouse can look in other schemas too (the `search_path` of
  Postgres) when the default one has no table of that name. So a remapped table of another schema is `:unresolved`,
  unless Metabase knows an active Table of its name in the default schema, or the warehouse looks only in the default
  schema, as ClickHouse does. Every remapped table is, when the default schema is not known.

  Case decides which table an unquoted name is, and how differs by warehouse: `orders` is never `Orders` on Postgres,
  and always is on SQL Server. So when a remapped table of the default schema and another remapped table have names that
  differ only in case, both are `:unresolved`. So is one of a schema that is the default one in another case."
  [driver database remappings]
  (if (= :table-qualification-style/db-table (driver.sql/table-qualification-style driver))
    {:named (filter #(= (:db %) (driver.sql/db-slot-value driver database)) (keys remappings))}
    (let [default-schema (:default_schema database)
          default?       #(= default-schema (:schema %))
          same-name      (->> (keys remappings)
                              (remove #(= no-level (:schema %)))
                              (group-by (comp u/lower-case-en :table))
                              vals)
          {defaults true others false} (group-by #(boolean (some default? %)) same-name)
          {named true ambiguous false} (group-by #(apply = (map :table %)) defaults)
          others         (when-not (only-in-default-schema? driver database)
                           (apply concat others))
          known          (if (and default-schema (seq others))
                           (transform-table-remapping.db/active-table-names-in-schema
                            (:id database) default-schema (into [] (comp (map :table) (distinct)) others))
                           #{})
          known-other?   (fn [{:keys [schema table]}]
                           (and (contains? known table)
                                (not= (u/lower-case-en schema) (u/lower-case-en default-schema))))]
      {:named      (filter default? (apply concat named))
       :unresolved (concat (apply concat ambiguous) (remove known-other? others))})))

(mr/def ::replacements
  "What [[rewrite-sql]] replaces in the SQL of one Database: see [[table-replacements]]."
  [:map {:closed true}
   [:tables     [:map-of :map :map]]
   [:unresolved [:map-of :string [:sequential ::table-spec]]]])

(mu/defn table-replacements :- ::replacements
  "What [[rewrite-sql]] needs to point the SQL that runs on `database` at the replacements in `remappings`, a
  `{from-spec to-spec}` map of `::table-spec`s:

    - `:tables`, the replacement of each table reference, as [[sql-tools/replace-names]] takes it.
    - `:unresolved`, a map of placeholder to from-specs. SQL that holds the placeholder after the replacement names a
      table without its schema, and it is not known whether that is one of the from-specs.

  Reads the app DB, so call it once for all the SQL of a query."
  [driver     :- :keyword
   database   :- [:maybe :map]
   remappings :- [:map-of ::table-spec ::table-spec]]
  (let [{:keys [named unresolved]} (unqualified-from-specs driver database remappings)
        ;; an empty schema matches only a reference without one
        unqualified-key            (fn [from-spec] {:schema "" :table (:table from-spec)})
        ;; A stored name is as the warehouse has it, so quote it: unquoted, some warehouses change its case.
        quoted                     (fn [table-key] (update-vals table-key #(sql.u/quote-name driver :table %)))
        placeholder->from-specs    (into {}
                                         (map-indexed (fn [i [_ from-specs]]
                                                        [(format "__mb_unresolved_%d__" i) from-specs]))
                                         (group-by (comp u/lower-case-en :table) unresolved))]
    {:tables     (into (update-vals (build-table-replacements remappings) quoted)
                       (concat
                        (for [from-spec named]
                          [(unqualified-key from-spec) (quoted (table-spec->sqlglot-key (get remappings from-spec)))])
                        (for [[placeholder from-specs] placeholder->from-specs
                              from-spec                from-specs]
                          [(unqualified-key from-spec) {:table placeholder}])))
     :unresolved placeholder->from-specs}))

(defn- check-resolved
  "Throw when `rewritten` SQL holds a placeholder of `unresolved`, see [[table-replacements]]."
  [rewritten unresolved]
  (doseq [[placeholder from-specs] unresolved
          :when                    (str/includes? rewritten placeholder)]
    (throw (ex-info (tru (str "This query names the table {0} without its schema, so Metabase can''t tell which table "
                              "it means. Add the schema of the table you mean. For these tables of that name, "
                              "Metabase reads a replacement: {1}.")
                         (:table (first from-specs))
                         (str/join ", " (sort (map #(str (:schema %) "." (:table %)) from-specs))))
                    {:type qp.error-type/invalid-query}))))

(def ^:private driver->unquoted-case
  "How the warehouse of a driver reads an unquoted table name, as the `:unquoted-case` of [[sql-tools/replace-names]],
  for the drivers where this is certain: Postgres folds the name to lower case, and ClickHouse takes it as written. For
  the others it depends on a setting or on the collation of the server, so a name matches a remapped table in any case."
  {:postgres   :lower
   :clickhouse :exact})

(mu/defn rewrite-sql :- :string
  "Parse `sql` and replace every reference to a remapped table with its replacement, as `replacements` of
  [[table-replacements]] say: a reference whose `(schema, table)`, in any catalog, is that of the table, and one without
  a schema that resolves to the table. An unquoted name is compared as the warehouse reads it, see
  [[driver->unquoted-case]]. Returns the rewritten SQL.

  Throws `ex-info` with `:type qp.error-type/qp` when `sql` can't be parsed, and with `:type
  qp.error-type/invalid-query` when a reference without a schema may name a remapped table.

  The returned SQL can still read a remapped table in ways that the parser doesn't see, such as a view, SQL in a string,
  or a statement that the parser keeps as text (`EXPLAIN`). It can also when the app DB has an active Table of the same
  name in the default schema that the warehouse no longer has."
  [driver                      :- :keyword
   sql                         :- :string
   {:keys [tables unresolved]} :- ::replacements]
  (let [rewritten (try
                    (sql-tools/replace-names driver sql {:tables tables}
                                             {:allow-unused? true
                                              :unquoted-case (driver->unquoted-case driver)})
                    (catch Exception e
                      (throw (ex-info (tru (str "Metabase can''t find the remapped tables in this SQL, so it didn''t "
                                                "run the SQL. Check it for syntax errors, or simplify it."))
                                      {:type   qp.error-type/qp
                                       :sql    sql
                                       :driver driver}
                                      e))))]
    (check-resolved rewritten unresolved)
    rewritten))
