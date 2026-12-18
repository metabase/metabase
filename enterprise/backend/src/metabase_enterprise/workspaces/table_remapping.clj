(ns metabase-enterprise.workspaces.table-remapping
  "Internal API for table-to-table remapping. Used by workspace isolation to redirect
   queries from production tables to workspace tables.

   A remapping is a single row in the app-db `table_remapping` table, consulted by the
   query processor middleware at query time.

   ## Public writers

   - [[add-mapping!]] — the writer. Takes `db-id` and two `::table-spec` maps
     (`{:schema, :table}`). Idempotent on the unique constraint.
   - [[add-transform-target-mapping!]] — transform-hook integration for rewriting a
     transform target to a workspace schema. Resolves the workspace output schema from
     the database's provisioned `WorkspaceDatabase` row and delegates to [[add-mapping!]].

   ## Table identifiers

   A `:model/TableRemapping` row names each side by schema and table name. The schema is
   what sync stores on the `:model/Table` row: the dataset on BigQuery, and the warehouse
   database on ClickHouse. Both sides are in the catalog that the Database connects to, so
   a row stores no catalog.

   Empty string (`\"\"`) is the sentinel for a table without a schema. It is preferred over
   `nil` because Postgres/MySQL/H2 treat NULL as not-equal-to-NULL in unique indexes — using
   `\"\"` keeps the `(database_id, schema, table_name)` unique constraints enforceable. The
   QP rewriter filters `\"\"` out before handing keys to SQLGlot."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

;;; ----------------------------------------- Schemas + sentinel -----------------------------------------

(def ^:private no-level
  "Sentinel string stored in `from_schema` / `to_schema` for a table without a schema. See
   namespace docstring."
  "")

(defn- normalize-level
  "Coerce a possibly-nil schema to the empty-string sentinel."
  [v]
  (or v no-level))

(mr/def ::table-spec
  "A table identifier. `:table` is required; `:schema` defaults to the empty-string sentinel
   when absent. Consumed by [[add-mapping!]]."
  [:map {:closed true}
   [:table  :string]
   [:schema {:optional true} [:maybe :string]]])

(defn- short-hash
  "Short, stable, identifier-safe hash of `s`. Used as a disambiguating suffix
   when [[remapped-table-name]] must truncate to fit a driver's identifier limit.

   Uses base36 (`0-9a-z`) over the leading bytes of SHA-1: ~5.17 bits per character,
   versus hex's 4. Eight base36 chars carry ~41 bits of entropy; 2^41 inputs are
   needed for a ~50% birthday collision, which is well past any realistic per-database
   table count. The alphabet is unquoted-identifier-safe on every supported warehouse
   (base64 / base64-url include `+`, `/`, or `-` which are not)."
  [^String s]
  (let [md     (java.security.MessageDigest/getInstance "SHA-1")
        bytes  (.digest md (.getBytes s "UTF-8"))
        ;; First 8 bytes -> non-negative BigInteger (sign byte = 1).
        bi     (java.math.BigInteger. 1 ^bytes (java.util.Arrays/copyOfRange bytes 0 8))
        b36    (.toString bi 36)
        padded (str "00000000" b36)]
    ;; Take the rightmost 8 chars so leading-zero values still produce 8 chars.
    (subs padded (- (count padded) 8))))

(defn remapped-table-name-with-limit
  "Implementation of [[remapped-table-name]] taking an explicit `max-bytes`. Exposed so
   tests can exercise the truncation path with a small limit without driver dispatch.
   Production callers should use [[remapped-table-name]] which derives `max-bytes` from
   the driver. Counts and truncates by UTF-8 *bytes*, not characters -- Postgres et al.
   measure their identifier limits in bytes, and a multi-byte schema name (emoji,
   kanji) would overflow under naive char-based truncation. Truncation is codepoint-safe:
   we never split a multi-byte char in the middle."
  [from-spec max-bytes]
  (let [{:keys [schema table]} from-spec
        raw       (str (or schema "") "__" table)
        new-table (if (<= (u/string-byte-count raw) max-bytes)
                    raw
                    (let [suffix    (str "_" (short-hash raw))
                          head-room (max 0 (- max-bytes (u/string-byte-count suffix)))]
                      (str (u/truncate-string-to-byte-count raw head-room) suffix)))]
    (assoc from-spec :table new-table)))

(mu/defn remapped-table-name :- ::table-spec
  "Rewrite `:table` of `from-spec` into a deterministic, collision-resistant
   name suitable for the workspace schema on `driver`. Concatenates
   `:schema` + '__' + `:table` so two source tables with the same `:table`
   under different `:schema` values land at distinct identifiers in the
   single workspace schema (e.g. `schemaA.orders` and `schemaB.orders`
   become `schemaA__orders` and `schemaB__orders`).

   Honors `(driver/table-name-length-limit driver)` -- when the
   concatenation exceeds the limit (measured in UTF-8 bytes, since that is
   what every supported warehouse counts), truncates and appends an 8-char
   base36 SHA-1 suffix of the full original concatenation so distinct
   inputs stay distinct after truncation. Truncation is codepoint-safe.
   `:schema` is not modified here; callers `assoc` the workspace schema
   themselves.

   A table without a schema gets the empty prefix: `\"__<table>\"`."
  [driver    :- :keyword
   from-spec :- ::table-spec]
  (remapped-table-name-with-limit
   from-spec
   (or (driver/table-name-length-limit driver) Integer/MAX_VALUE)))

;;; -------------------------------------------- Read API --------------------------------------------
;;;
;;; All reads route through the active store ([[ws.remapping/*remapping-store*]]) so tests
;;; can swap in a [[ws.remapping/map-store]] without app-DB access. The store returns
;;; `{from-spec to-spec}` maps; consumer-facing helpers below project them into the
;;; `:model/Table`-row vocabulary (`{:schema :name}` with nil for an absent schema) where needed.

(defn denormalize-level
  "Inverse of `normalize-level`: `\"\"` (the storage sentinel for a table without a
   schema) becomes `nil` (what `:model/Table` rows actually carry). Anything else passes through unchanged.

   Public so consumers outside the storage layer (the QP middleware) can apply the
   same `\"\"`/`nil` equivalence without redefining it."
  [v]
  (when-not (or (nil? v) (= no-level v)) v))

(defn prune-no-level
  "Remove map keys whose values are the storage `\"\"` sentinel. Used by callers
   that need to drop absent slots before passing the map to a downstream tool
   (e.g. SQLGlot's `replace-names` matcher, which treats absent keys as wildcards
   but would match an empty string literally)."
  [m]
  (into {} (remove (fn [[_ v]] (= no-level v))) m))

;;; ----------------------------------------- SQL rewriting -----------------------------------------
;;;
;;; Pure SQL rewrite primitives keyed off `::table-spec`. Pure relative to a `{from-spec to-spec}`
;;; remappings map -- fetched from the active store and passed in. Shared between the QP
;;; middleware Phase 2 rewriter and the native-transform exec hook.

(defn table-spec->sqlglot-key
  "Translate our `::table-spec` (`{:schema :table}`) into the key that
   [[metabase.sql-tools.core/replace-names]] (SQLGlot) expects. The key names no catalog, so it
   matches a reference in any catalog and the replacement leaves the catalog as written.

   A `\"\"` schema is pruned (`prune-no-level`) so SQLGlot treats the absent slot
   as a wildcard rather than matching the literal empty string."
  [spec]
  (prune-no-level spec))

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

  Such a name is in the default schema, but a warehouse can look in other schemas too (the `search_path` of Postgres)
  when the default one has no table of that name. So a copied table of another schema is `:unresolved`, unless Metabase
  knows an active Table of its name in the default schema, or the warehouse looks only in the default schema, as
  ClickHouse does. Every copied table is, when the default schema is not known.

  Case decides which table an unquoted name is, and how differs by warehouse: `orders` is never `Orders` on Postgres,
  and always is on SQL Server. So when a copied table of the default schema and another copied table have names that
  differ only in case, both are `:unresolved`. So is one of a schema that is the default one in another case."
  [driver database remappings]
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
                         (ws.db/active-table-names-in-schema (:id database) default-schema
                                                             (into [] (comp (map :table) (distinct)) others))
                         #{})
        known-other?   (fn [{:keys [schema table]}]
                         (and (contains? known table)
                              (not= (u/lower-case-en schema) (u/lower-case-en default-schema))))]
    {:named      (filter default? (apply concat named))
     :unresolved (concat (apply concat ambiguous) (remove known-other? others))}))

(mr/def ::replacements
  "What [[rewrite-sql]] replaces in the SQL of one Database: see [[table-replacements]]."
  [:map {:closed true}
   [:tables     [:map-of :map :map]]
   [:unresolved [:map-of :string [:sequential ::ws.db/table-spec]]]])

(mu/defn table-replacements :- ::replacements
  "What [[rewrite-sql]] needs to point the SQL that runs on `database` at the copies in `remappings`, a
  `{from-spec to-spec}` map of `::table-spec`s (typically of [[ws.remapping/remappings-for-db]]):

    - `:tables`, the replacement of each table reference, as [[sql-tools/replace-names]] takes it.
    - `:unresolved`, a map of placeholder to from-specs. SQL that holds the placeholder after the replacement names a
      table without its schema, and it is not known whether that is one of the from-specs.

  Reads the app DB, so call it once for all the SQL of a query."
  [driver     :- :keyword
   database   :- [:maybe :map]
   remappings :- [:map-of ::ws.db/table-spec ::ws.db/table-spec]]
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
    (throw (ex-info (tru (str "This query names the table {0} without its schema, so Metabase can''t tell whether it "
                              "means a table that has a copy in this workspace. Add the schema to the name: {1}.")
                         (:table (first from-specs))
                         (str/join ", " (sort (map #(str (:schema %) "." (:table %)) from-specs))))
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

  Fail-closed, since a workspace child must not silently pass canonical refs through to the warehouse: throws `ex-info`
  with `:type qp.error-type/qp` on parse failure, and with `:type qp.error-type/invalid-query` when a reference without
  a schema may name a table that has a copy."
  [driver                      :- :keyword
   sql                         :- :string
   {:keys [tables unresolved]} :- ::replacements]
  (let [rewritten (try
                    (sql-tools/replace-names driver sql {:tables tables}
                                             {:allow-unused? true
                                              :unquoted-case (driver->unquoted-case driver)})
                    (catch Exception e
                      (throw (ex-info "Workspace table remapping failed: cannot parse SQL"
                                      {:type   qp.error-type/qp
                                       :sql    sql
                                       :driver driver}
                                      e))))]
    (check-resolved rewritten unresolved)
    rewritten))

(defn- spec->consumer-shape
  "Project a storage `::table-spec` (`{:schema :table}` with a `\"\"` sentinel) into the
   consumer-shaped `{:schema :name}` map (with a `nil` schema when absent). The storage
   sentinel stays below this line; consumers (`:model/Table` predicates, transform
   targets, sync's describe-fields lookups) work with `nil`."
  [{:keys [schema table]}]
  {:schema (denormalize-level schema)
   :name   table})

(defn- consumer-shape->spec
  "Project a `{:schema :name}` consumer-shape map into a storage `::table-spec`,
   normalizing a nil schema to the empty-string sentinel."
  [{:keys [schema name]}]
  {:schema (normalize-level schema)
   :table  name})

(defn table-remapper
  "A function of a canonical `from-spec` to the `{:schema :name}` of its workspace destination, or nil, built from
  the remappings of `database-id`, read once."
  [database-id]
  (let [remappings (ws.remapping/remappings-for-db database-id)]
    (fn [from-spec]
      (some-> (get remappings (consumer-shape->spec from-spec))
              spec->consumer-shape))))

(defn remap-table
  "Returns `{:schema :name}` for the workspace destination of canonical `from-spec` on the Database with
  `database-id`, or nil if no remapping exists, as [[table-remapper]] does for one Table."
  [database-id from-spec]
  ((table-remapper database-id) from-spec))

(defenterprise workspace-remap-schema+name
  "Enterprise impl of the sync hook. Returns `{:schema :name}` for the
   isolated warehouse table when a `TableRemapping` row exists — sync asks the
   driver there, while app-db rows keep their logical identity. Deliberately
   ungated on premium features: if rows exist they must be respected, regardless
   of current token state."
  :feature :none
  [db-id from-spec]
  (remap-table db-id from-spec))

(defenterprise workspace-table-remapper
  "The [[table-remapper]] of the Database with `db-id`, ungated on premium features like
  [[workspace-remap-schema+name]]."
  :feature :none
  [db-id]
  (table-remapper db-id))

(defn all-mappings-for-db
  "Return all remappings for a given database as a map of `from-spec` to `to-spec`,
   each a `::table-spec` (`{:schema :table}`).

   An empty-string `:schema` is the sentinel for a table without a schema and should be
   dropped before being handed to SQLGlot — see
   [[metabase-enterprise.workspaces.query-processor.middleware]]."
  [database-id]
  (ws.remapping/remappings-for-db database-id))

(defenterprise table-remappings-exist?
  "Enterprise impl of the sync predicate. Like the other sync hooks, deliberately ungated on premium features:
   if rows exist they must be respected, regardless of current token state."
  :feature :none
  [db-id]
  ;; The store's `exists?` check, not [[ws.remapping/enabled-for-db?]]: sync must not honour `*skip-remapping?*`.
  (boolean (ws.remapping/enabled-for-db?* ws.remapping/*remapping-store* db-id)))

(defenterprise filter-workspace-side-tables
  "Enterprise impl of the table-list filter. Drops tuples whose `(schema, name)`
   matches the to-side of any active `TableRemapping` row for `db-id`. Workspace
   isolation tables show up in `describe-database` because the connection has
   GRANT on the isolation schema, but they must not become `:model/Table` rows —
   canonical Tables back them via remap. Like the read-side hook, deliberately
   ungated on premium features: if rows exist, the filter must apply. See DEV-1898."
  :feature :none
  [tuples db-id]
  ;; Storage rows carry the `""` sentinel for absent slots; sync tuples carry
  ;; `nil`. Denormalize both sides so the comparison matches across the boundary.
  (let [to-pairs (into #{}
                       (map (fn [to-spec] [(denormalize-level (:schema to-spec)) (:table to-spec)]))
                       (vals (all-mappings-for-db db-id)))]
    (if (empty? to-pairs)
      tuples
      (into #{} (remove (fn [t] (contains? to-pairs [(denormalize-level (:schema t)) (:name t)]))) tuples))))

(defenterprise expand-schema-names-with-workspace
  "Enterprise impl: augment a `:schema-names` list with `to_schema` values for
   any active remap row whose `from_schema` matches one of the input schemas.
   Lets sync's FK fetch reach the workspace-isolated warehouse tables that
   physically back canonical Tables on a workspace child."
  :feature :none
  [schema-names db-id]
  (if (empty? schema-names)
    schema-names
    (let [from->to (into {}
                         (map (fn [[from-spec to-spec]]
                                [(:schema from-spec) (:schema to-spec)]))
                         (all-mappings-for-db db-id))
          extras   (into #{} (keep from->to) schema-names)]
      (vec (distinct (concat schema-names extras))))))

(defenterprise inject-workspace-canonical-tuples
  "Enterprise impl: augment a `describe-database` result with synthetic
   canonical-side `(from_schema, from_table_name)` tuples for every active
   remap row. Without this, `sync-tables-and-database!` would diff app-db's
   canonical Table rows against a `describe-database` result that excludes
   them (the canonical name only exists virtually, backed by the workspace
   warehouse table). The diff would then retire those rows on every sync.

   Adds one synthetic tuple per remap row, whether or not the canonical
   tuple is already present (`into` deduplicates; tuples are equal by value).
   Tuples carry only `:schema` and `:name` -- the only fields the
   `sync-tables-and-database!` diff keys on."
  :feature :none
  [tuples db-id]
  ;; Storage rows carry the `""` sentinel for absent slots; the sync diff
  ;; matches against `nil` for a table without a schema. Use
  ;; `denormalize-level` so synthetic tuples match the diff key shape.
  (let [mappings (all-mappings-for-db db-id)]
    (if (empty? mappings)
      tuples
      (let [synthetic (into #{}
                            (map (fn [[from-spec _]]
                                   {:schema (denormalize-level (:schema from-spec))
                                    :name   (:table from-spec)}))
                            mappings)]
        (into tuples synthetic)))))

(defenterprise rewrite-fk-result-canonical
  "Enterprise impl: walk an FK-result collection, rewriting workspace-side
   `(schema, name)` pairs back to canonical `(from_schema, from_table_name)`
   on both fk-side and pk-side. Rows whose pairs don't match any active
   `to_*` tuple pass through unchanged — used for FKs to non-remapped tables
   and for the legacy `describe-table-fks` fallback whose fk-side is already
   canonical."
  :feature :none
  [rows db-id]
  ;; Storage `:schema` is the `""` sentinel for absent slots; FK-result rows
  ;; carry `nil` for a table without a schema. Denormalize on both sides of
  ;; the lookup so the rewrite matches across the boundary. Output `:schema`
  ;; values come from the canonical from-spec — also denormalized.
  (let [to->from (into {}
                       (map (fn [[from-spec to-spec]]
                              [[(denormalize-level (:schema to-spec)) (:table to-spec)]
                               [(denormalize-level (:schema from-spec)) (:table from-spec)]]))
                       (all-mappings-for-db db-id))]
    (if (empty? to->from)
      rows
      (mapv (fn [row]
              (let [fk-key [(denormalize-level (:fk-table-schema row)) (:fk-table-name row)]
                    pk-key [(denormalize-level (:pk-table-schema row)) (:pk-table-name row)]]
                (cond-> row
                  (contains? to->from fk-key)
                  (assoc :fk-table-schema (first (to->from fk-key))
                         :fk-table-name   (second (to->from fk-key)))
                  (contains? to->from pk-key)
                  (assoc :pk-table-schema (first (to->from pk-key))
                         :pk-table-name   (second (to->from pk-key))))))
            rows))))

(defenterprise canonical-schema+name
  "Enterprise impl: invert an active workspace remapping. Given a workspace-side
   `to-spec` (`{:schema :name}`), return a `{:schema :name}` map for the
   canonical table if a TableRemapping row records that pair as the destination
   of a canonical table; nil otherwise. Mirror of `workspace-remap-schema+name`
   for write-side paths that already have the rewritten target on hand and need
   the canonical slot before touching `:model/Table` rows.

   The schema is nil for a table without one, so the empty-string sentinel never
   leaks above this boundary."
  :feature :none
  [db-id to-spec]
  (some-> (get (set/map-invert (all-mappings-for-db db-id)) (consumer-shape->spec to-spec))
          spec->consumer-shape))

(defenterprise call-with-display-context
  "Enterprise impl: bind `ws.remapping/*skip-remapping?*` true around `thunk` so Phase 1
   (metadata override) and Phase 2 (SQLGlot rewrite) both short-circuit. For display
   paths that want users to see canonical SQL instead of the isolation schema.
   Deliberately ungated on premium features."
  :feature :none
  [thunk]
  (binding [ws.remapping/*skip-remapping?* true]
    (thunk)))

;;; -------------------------------------------- Write API --------------------------------------------
;;;
;;; The convenience layer over [[metabase-enterprise.workspaces.remapping.core]]. Accepts
;;; `::table-spec` maps, normalizes a `nil`/missing schema to the `""` sentinel, hands them
;;; to the active store. The store handles persistence (Toucan2 against
;;; `:model/TableRemapping` in production, atom in tests).
;;;
;;; Public callers should reach for these wrappers, NOT the raw store -- the wrappers
;;; enforce the `::table-spec` contract and the sentinel normalization at the boundary.

(defn- normalize-spec
  "Coerce a nil `:schema` to the empty-string sentinel so storage rows carry the
   canonical shape the unique constraint expects."
  [spec]
  (update spec :schema normalize-level))

(mu/defn add-mapping!
  "Idempotently ensure a remapping row exists, via the active store.

   Idempotent on the unique key `(database_id, from_schema, from_table_name)`:
   a duplicate is a no-op, and a row from `from-spec` that points elsewhere is updated to
   `to-spec`, so a run repairs a row a schema change left behind. Concurrent-insert races
   are handled portably by [[metabase.app-db.core/update-or-insert!]]. Returns truthy when
   the remapping is in place after the call.

   `from-spec` and `to-spec` are `::table-spec` maps. A nil/missing schema is
   normalized to the empty-string sentinel before insert.

     (add-mapping! 6
       {:schema \"my-schema\" :table \"my-table\"}
       {:schema \"new-schema\" :table \"new-table-name\"})"
  [database-id :- :int
   from-spec   :- ::table-spec
   to-spec     :- ::table-spec]
  (ws.remapping/insert-mapping! database-id (normalize-spec from-spec) (normalize-spec to-spec)))

(mu/defn remove-mapping!
  "Remove a remapping row by source `from-spec`. Returns the number of rows removed (0 or 1)."
  [database-id :- :int
   from-spec   :- ::table-spec]
  (ws.remapping/remove-mapping! database-id (normalize-spec from-spec)))

(defn clear-mappings-for-db!
  "Remove all remappings for a given database. Returns the number of rows removed."
  [database-id]
  (ws.remapping/clear-for-db! database-id))

(defn- transform-target-specs
  "The `{:from-spec :to-spec}` storage specs for remapping transform `target` on workspaced
   database `db-id`. Reads the workspace config and the database row; records nothing.
   Throws when the database is not workspaced."
  [db-id target]
  (let [workspace-schema (or (:schema (ws/db-workspace-namespace db-id))
                             (throw (ex-info "Cannot remap transform target: database is not workspaced"
                                             {:db-id db-id :target target})))
        engine           (ws.db/database-engine db-id)
        from-spec        (consumer-shape->spec target)]
    {:from-spec from-spec
     ;; renamed, so that two source tables with one name in different schemas (schemaA.orders and schemaB.orders) get
     ;; distinct names in the single workspace schema
     :to-spec   (assoc (remapped-table-name engine from-spec) :schema workspace-schema)}))

(defn- check-copy-not-taken!
  "Throw a 409 when a remapping from a different source already points at `to-spec`.

   The copy's name is `schema__table` with no escaping, so two sources can share it: `a__b.c` and
   `a.b__c` both become `a__b__c`. This guards the sequential case only. Two colliding transforms
   whose first runs overlap both pass, because neither has a row yet; the unique constraint then
   fails the second run's record, after its write."
  [db-id from-spec to-spec]
  (when-let [other (some (fn [[other-from other-to]]
                           (when (and (= other-to to-spec)
                                      (not= other-from from-spec))
                             other-from))
                         (ws.remapping/remappings-for-db db-id))]
    (throw (ex-info (tru "Another table''s workspace copy already uses the name {0}." (:table to-spec))
                    {:status-code 409
                     :db-id       db-id
                     :from        from-spec
                     :to          to-spec
                     :taken-by    other}))))

(defn transform-target-remapping
  "The to-side [[add-transform-target-mapping!]] would record for `target` on workspaced
   database `db-id`, as a denormalized `{:schema :name}` map, without recording it.
   Throws when the database is not workspaced, and a 409 when another source table's copy already
   has that name (see [[check-copy-not-taken!]])."
  [db-id target]
  (let [{:keys [from-spec to-spec]} (transform-target-specs db-id target)]
    (check-copy-not-taken! db-id from-spec to-spec)
    (spec->consumer-shape to-spec)))

(defn add-transform-target-mapping!
  "Register a remapping for a transform target on a workspaced database.
   Delegates to [[add-mapping!]] (idempotent on the unique constraint).

   Inputs:
   - `db-id` -- the canonical `:model/Database` id.
   - `target` -- the transform's target map, with `:schema` and `:name` for the canonical
     identifier the transform was configured to write to. Same shape `workspace-transform-target`
     already passes around.

   The to-side schema comes from [[ws/db-workspace-namespace]].

   Returns the to-side as a denormalized `{:schema :name}` map. The storage layer's
   `\"\"` sentinel never leaks above this boundary.

   Throws when the database is not workspaced -- reaching this with a non-workspaced
   db is a programming error; gate on [[ws/db-workspace-namespace]] first."
  [db-id target]
  (let [{:keys [from-spec to-spec]} (transform-target-specs db-id target)]
    (add-mapping! db-id from-spec to-spec)
    (spec->consumer-shape to-spec)))
