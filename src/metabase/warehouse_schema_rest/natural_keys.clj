(ns metabase.warehouse-schema-rest.natural-keys
  "Tables and Fields named by their natural keys, the references serialization and remote sync name them by: a Table by
  `[db-name schema table-name]` and a Field by `[db-name schema table-name & field-names]`, root Field first.

  A name resolves among the rows the current user can read, so a row they cannot read is not found, as a row that does
  not exist is. Neither is a row of a Database they cannot read. Routing destinations and defective duplicates have no
  name. When several rows have the name, as when
  several Databases share one, a read names the row of the oldest Database, then the oldest row; a write refuses the
  name."
  (:require
   [malli.util :as mut]
   [metabase.api.common :as api]
   [metabase.models.interface :as mi]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema-rest.db :as warehouse-schema-rest.db]))

;; Plain `def`s rather than `mr/def`s: a registered query schema documents no params in the OpenAPI spec. A route
;; taking more params adds these entries to its own query schema with `into`.

(def table-entries
  "The entries of the query params naming a Table: `db`, its Database's name; `schema`, its schema, which when left
  out or empty names the Table with no schema or an empty one; and `table`, its name."
  [[:db     ms/NonBlankString]
   [:schema {:optional true} [:maybe :string]]
   [:table  ms/NonBlankString]])

(def ^:private max-field-path-length
  "The most names the `field` query param takes. A lookup runs one query for each name, so this bounds them."
  50)

(def field-entries
  "The entries of the query params naming a Field: those naming its Table, and `field`, its name, repeated for a nested
  Field to name each of its ancestors, root first."
  (conj table-entries [:field (mut/update-properties (ms/QueryVectorOf ms/NonBlankString)
                                                     assoc :max max-field-path-length)]))

(def TableQuery
  "The query params naming a Table, and nothing else."
  (into [:map {:closed true}] table-entries))

(def FieldQuery
  "The query params naming a Field, and nothing else."
  (into [:map {:closed true}] field-entries))

(defn- no-schema?
  "Whether the `schema` query param names no schema: it is left out or empty. A schema of whitespace is a schema, as in
  serialization."
  [schema]
  (contains? #{nil ""} schema))

(defn- in-parent-order
  "`rows` ordered by the position in `parent-ids` of the parent their `parent-key` names, then oldest first."
  [parent-ids parent-key rows]
  (let [position (zipmap parent-ids (range))]
    (sort-by (juxt (comp position parent-key) :id) rows)))

;; The app DB's collation decides which rows a query by name returns. That of a MySQL or MariaDB app DB ignores
;; trailing spaces, and for the name of a Database also case. So each lookup below keeps only the rows with exactly
;; the name asked for.

(defn- named
  "Those of `rows` whose `:name` is exactly `row-name`."
  [row-name rows]
  (filterv #(= row-name (:name %)) rows))

(defn- tables
  "The Tables that `db`, `schema` and `table` name in the Databases the current user can read, those of the oldest
  Database first."
  [db schema table]
  (when-let [database-ids (->> (warehouse-schema-rest.db/databases-named db)
                               (named db)
                               mi/readable
                               (mapv :id)
                               not-empty)]
    (let [schemas (if (no-schema? schema) #{nil ""} #{schema})]
      (->> (warehouse-schema-rest.db/tables-named database-ids (vec schemas) table)
           (filter #(and (= table (:name %)) (contains? schemas (:schema %))))
           (in-parent-order database-ids :db_id)))))

(defn- fields
  "The Fields that `db`, `schema`, `table` and `field-names`, root first, name, those of the first of [[tables]] first."
  [db schema table [root & nested]]
  (reduce (fn [parents field-name]
            (if (empty? parents)
              (reduced [])
              (let [parent-ids (mapv :id parents)]
                (->> (warehouse-schema-rest.db/child-fields-named parent-ids field-name)
                     (named field-name)
                     (in-parent-order parent-ids :parent_id)))))
          (when-let [table-ids (not-empty (mapv :id (tables db schema table)))]
            (->> (warehouse-schema-rest.db/top-level-fields-named table-ids root)
                 (named root)
                 (in-parent-order table-ids :table_id)))
          nested))

(defn table-id
  "The id of the Table that the query params `db`, `schema` and `table` name. See [[api/read-check-named]] for `write?`
  and what it throws."
  [{:keys [db schema table]} write?]
  (:id (api/read-check-named (tables db schema table) write? (tru "More than one Table has this name."))))

(defn field-id
  "The id of the Field that the query params `db`, `schema`, `table` and `field` name. See [[api/read-check-named]] for
  `write?` and what it throws."
  [{:keys [db schema table field]} write?]
  (:id (api/read-check-named (fields db schema table field) write? (tru "More than one Field has this name."))))
