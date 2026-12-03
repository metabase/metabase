(ns metabase.sync.sync-metadata.metabase-metadata
  "Logic for syncing the special `_metabase_metadata` table, which is a way for datasets such as the Sample Database to
  specific properties such as semantic types that should be applied during sync.

  Currently, this is only used by the Sample Database, but theoretically in the future we could add additional sample
  datasets and preconfigure them by populating this Table; or 3rd-party applications or users can add this table to
  their database for an enhanced Metabase experience out-of-the box."
  (:require
   [clojure.string :as str]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.db :as sync.db]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.schema :as sync.schema]
   [metabase.sync.updates :as sync.updates]
   [metabase.sync.util :as sync-util]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]
   [metabase.warehouses.models.database :as database]))

(def ^:private KeypathComponents
  [:map {:closed true}
   [:table-name [:maybe ms/NonBlankString]]
   [:field-name [:maybe ms/NonBlankString]]
   [:k          :keyword]])

(mu/defn- parse-keypath :- KeypathComponents
  "Parse a `keypath` into components for easy use."
  ;; TODO: this does not support schemas in dbs :(
  [keypath :- ms/NonBlankString]
  ;; keypath will have one of three formats:
  ;; property (for database-level properties)
  ;; table_name.property
  ;; table_name.field_name.property
  (let [[first-part second-part third-part] (str/split keypath #"\.")]
    {:table-name (when second-part first-part)
     :field-name (when third-part second-part)
     :k          (keyword (or third-part second-part first-part))}))

(def ^:private settable-properties
  "The properties `_metabase_metadata` may set, by the kind of object the keypath names."
  {:database #{:description :caveats :points_of_interest}
   :table    #{:description :caveats :points_of_interest :display_name}
   :field    #{:description :caveats :points_of_interest :display_name :semantic_type}})

(mu/defn- set-property! :- :boolean
  "Set a property for a Field or Table in `database`. Returns `true` if a property was successfully set."
  [database                          :- ::lib.schema.metadata/database
   {:keys [table-name field-name k]} :- KeypathComponents
   value                             :- [:maybe :string]]
  (boolean
   ;; properties outside the allowlist (including the legacy `field_type`) are ignored
   (when (contains? (settable-properties (cond field-name :field, table-name :table, :else :database)) k)
     ;; fetch the corresponding Table, then set the Table or Field property
     (if table-name
       ;; TODO: this needs to support schemas
       (when-let [table-id (sync.db/active-table-id-by-name (u/the-id database) table-name)]
         (if field-name
           (when-let [field-id (sync.db/field-id-by-name table-id field-name)]
             (sync.updates/update-field-unless-user-set!
              field-id (lib/normalize ::warehouse-schema.schema/field.update {k value})))
           (sync.updates/update-table-unless-user-set!
            table-id (lib/normalize ::warehouse-schema.schema/table.update {k value}))))
       (do (database/update-databases! [{:id (u/the-id database) k value}])
           true)))))

(mu/defn- sync-metabase-metadata-table!
  "Databases may include a table named `_metabase_metadata` (case-insensitive) which includes descriptions or other
  metadata about the `Tables` and `Fields` it contains. This table is *not* synced normally, i.e. a Metabase `Table`
  is not created for it. Instead, *this* function is called, which reads the data it contains and updates the relevant
  Metabase objects.

  The table should have the following schema:

    column  | type    | example
    --------+---------+-------------------------------------------------
    keypath | varchar | \"products.created_at.description\"
    value   | varchar | \"The date the product was added to our catalog.\"

  `keypath` is of the form `key`, `table-name.key`, or `table-name.field-name.key`, where `key` is one of the
  descriptive properties in [[settable-properties]] for the Database, Table, or Field. Other keys are ignored.

  This functionality is currently only used by the Sample Database. In order to use this functionality, drivers *must*
  implement optional fn `:table-rows-seq`."
  [driver                  :- :keyword
   database                :- ::lib.schema.metadata/database
   metabase-metadata-table :- ::sync.schema/database-metadata-table]
  (let [unmatched (volatile! [])]
    (doseq [{:keys [keypath value]} (driver/table-rows-seq driver database metabase-metadata-table)]
      (sync-util/with-error-handling (format "Error handling metabase metadata entry: set %s -> %s" keypath value)
        (when-not (set-property! database (parse-keypath keypath) value)
          (vswap! unmatched conj keypath))))
    ;; usually stale rows for tables that no longer exist, so one line per sync rather than one per row
    (when-let [keypaths (seq @unmatched)]
      (log/warnf "Ignoring %d _metabase_metadata row(s) whose keypath matches nothing or isn't settable: %s"
                 (count keypaths) (str/join ", " (take 20 keypaths))))))

(mu/defn is-metabase-metadata-table?
  "Is this TABLE the special `_metabase_metadata` table?"
  [table :- ::sync.schema/database-metadata-table]
  (= "_metabase_metadata" (u/lower-case-en (:name table))))

(mu/defn sync-metabase-metadata!
  "Sync the `_metabase_metadata` table, a special table with Metabase metadata, if present.
   This table contains information about type information, descriptions, and other properties that
   should be set for Metabase objects like Tables and Fields."
  ([database :- ::lib.schema.metadata/database]
   ;; Standalone entry point: no `sync-tables` step ran to capture the `_metabase_metadata` table(s),
   ;; so scan the freshly fetched metadata here and hand the 2-arity the same `:metabase-metadata-tables`
   ;; holder it gets during a full sync. (`:tables` may be a reduce-only reducible, so reduce, don't `seq`.)
   (let [db-metadata (fetch-metadata/db-metadata database)
         captured    (into [] (filter is-metabase-metadata-table?) (:tables db-metadata))]
     (sync-metabase-metadata! database (assoc db-metadata :metabase-metadata-tables (volatile! captured)))))

  ([database    :- ::lib.schema.metadata/database
    db-metadata :- ::sync.schema/database-metadata]
   (sync-util/with-error-handling (format "Error syncing _metabase_metadata table for %s"
                                          (sync-util/name-for-logging database))
     (let [driver (driver.u/database->driver database)]
       ;; `sync-metabase-metadata-table!` relies on `driver/table-rows-seq` being defined
       (when (get-method driver/table-rows-seq driver)
         ;; The `sync-tables` step captured any `_metabase_metadata` table(s) while streaming `:tables`,
         ;; so we don't re-scan them here. If there's more than one (in different schemas) we sync each in
         ;; turn.
         (doseq [table @(:metabase-metadata-tables db-metadata)]
           (sync-metabase-metadata-table! driver database table)))
       {}))))
