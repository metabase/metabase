(ns metabase.sync.sync-metadata.tables
  "Logic for updating Metabase Table models from metadata fetched from a physical DB."
  (:require
   [clojure.data :as data]
   [clojure.set :as set]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.sync.db :as sync.db]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.interface :as i]
   [metabase.sync.sync-metadata.crufty :as crufty]
   [metabase.sync.sync-metadata.metabase-metadata :as metabase-metadata]
   [metabase.sync.updates :as sync.updates]
   [metabase.sync.util :as sync-util]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.humanization :as warehouse-schema.humanization]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses.models.database :as database]
   [metabase.workspaces.table-remapping :as ws.table-remapping])
  (:import
   (clojure.lang ITransientSet)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ "Crufty" Tables -------------------------------------------------

;; Crufty tables are ones we know are from frameworks like Rails or Django and thus automatically mark as `:cruft`

(def ^:private crufty-table-patterns
  "Regular expressions that match Tables that should automatically given the `visibility-type` of `:cruft`.
   This means they are automatically hidden to users (but can be unhidden in the admin panel).
   These `Tables` are known to not contain useful data, such as migration or web framework internal tables."
  #{;; Django
    #"^auth_group$"
    #"^auth_group_permissions$"
    #"^auth_permission$"
    #"^django_admin_log$"
    #"^django_content_type$"
    #"^django_migrations$"
    #"^django_session$"
    #"^django_site$"
    #"^south_migrationhistory$"
    #"^user_groups$"
    #"^user_user_permissions$"
    ;; Drupal
    #".*_cache$"
    #".*_revision$"
    #"^advagg_.*"
    #"^apachesolr_.*"
    #"^authmap$"
    #"^autoload_registry.*"
    #"^batch$"
    #"^blocked_ips$"
    #"^cache.*"
    #"^captcha_.*"
    #"^config$"
    #"^field_revision_.*"
    #"^flood$"
    #"^node_revision.*"
    #"^queue$"
    #"^rate_bot_.*"
    #"^registry.*"
    #"^router.*"
    #"^semaphore$"
    #"^sequences$"
    #"^watchdog$"
    ;; Rails / Active Record
    #"^schema_migrations$"
    #"^ar_internal_metadata$"
    ;; PostGIS
    #"^spatial_ref_sys$"
    ;; nginx
    #"^nginx_access_log$"
    ;; Liquibase
    #"^databasechangelog$"
    #"^databasechangeloglock$"
    #"^databasechangelog_version$"
    #"^databasechangelog_first_run$"
    ;; Lobos
    #"^lobos_migrations$"
    ;; MSSQL
    #"^syncobj_0x.*"})

;;; ---------------------------------------------------- Syncing -----------------------------------------------------

(def ^:private TableNameAndSchema
  "The `{:name :schema}` identity a Table is keyed on during sync."
  [:map {:closed true}
   [:name   ::lib.schema.common/non-blank-string]
   [:schema [:maybe ::lib.schema.common/non-blank-string]]])

(def ^:private TableMetadata
  "The table map `create-table!`/`create-or-reactivate-table!`/`cruft-dependent-cols` accept: a
  `DatabaseMetadataTable`-ish shape (`:schema` optional, unlike [[i/DatabaseMetadataTable]], since callers can build
  one with just a `:name`), plus the extra keys `create-table!` reads off it before insertion."
  [:map {:closed true}
   [:name                                     ::lib.schema.common/non-blank-string]
   [:schema                   {:optional true} [:maybe ::lib.schema.common/non-blank-string]]
   [:is_writable              {:optional true} [:maybe :boolean]]
   [:estimated_row_count      {:optional true} [:maybe :int]]
   [:database_require_filter {:optional true} [:maybe :boolean]]
   [:description             {:optional true} [:maybe :string]]
   [:visibility_type         {:optional true} [:maybe [:or :keyword :string]]]
   [:display_name            {:optional true} [:maybe :string]]
   [:initial_sync_status     {:optional true} [:maybe :string]]
   [:field_order             {:optional true} [:maybe :keyword]]
   [:data_source             {:optional true} [:maybe :keyword]]
   [:data_authority          {:optional true} [:maybe :keyword]]
   [:table_type              {:optional true} [:maybe [:enum "table" "view" "materialized_view" "dynamic_table" "external_table" "foreign_table" "other"]]]
   [:view_definition         {:optional true} [:maybe :string]]
   [:estimated_bytes         {:optional true} [:maybe :int]]
   [:table_last_altered_at   {:optional true} [:maybe ms/TemporalInstant]]
   [:partition_by            {:optional true} [:maybe :string]]
   [:clustering_columns      {:optional true} [:maybe [:sequential :string]]]])

(def ^:private TableMetadataOrInstance
  "Either a [[TableMetadata]] fresh from the driver or a Table row."
  [:or TableMetadata :metabase.warehouse-schema.schema/table])

(mu/defn- update-database-metadata!
  "If there is a version in the db-metadata update the DB to have that in the DB model"
  [database    :- i/DatabaseInstance
   db-metadata :- i/DatabaseMetadata]
  (log/infof "Found new version for DB: %s" (:version db-metadata))
  (database/update-databases! [{:id (u/the-id database) :details (assoc (:details database) :version (:version db-metadata))}]))

(mu/defn- cruft-dependent-cols :- :map
  [{table-name :name :as table} :- TableMetadataOrInstance
   database                     :- i/DatabaseInstance
   sync-stage                   :- [:enum ::reactivate ::create ::update]]
  (let [is-crufty? (if (and (= sync-stage ::update)
                            (not (:is-attached-dwh database)))
                     ;; TODO: we should add an updated_by column to metabase_table in
                     ;; [[metabase.warehouse-schema-rest.api.table/update-existing-tables!]] to track occasions where the table
                     ;; was updated by an admin, and respect their choices during an update.
                     ;;
                     ;; This will fix the issue where a table is marked as visible, but cruftiness settings keep re-hiding it
                     ;; during update steps. This is also how we handled this before the addition of auto-cruft-tables.
                     ;;
                     ;; Setting it false will be a no-op because we never unhide tables that are already visible via cruft settings.
                     ;;
                     ;; More context: https://metaboat.slack.com/archives/C013N8XL286/p1743707103874849
                     false
                     (crufty/name? table-name (into crufty-table-patterns
                                                    (some-> database :settings :auto-cruft-tables))))]
    {:initial_sync_status (cond
                            ;; if we're updating a table, we don't overwrite the initial sync status, so that it remain
                            ;; "complete" during the sync. See:
                            ;; [[metabase.sync.util-test/initial-sync-status-table-only-test]]
                            (= sync-stage ::update) (:initial_sync_status table)
                            is-crufty?              "complete"
                            :else                   "incomplete")
     :visibility_type     (when is-crufty? :cruft)}))

(mu/defn- new-table-row :- :map
  "The row of a new table in `database`, ready to be synced; `:sample?` is whether `database` is the Sample Database."
  [database          :- i/DatabaseInstance
   table             :- TableMetadata
   {:keys [sample?]} :- [:map {:closed true} [:sample? :boolean]]]
  (merge (cruft-dependent-cols table database ::create)
         {:active                  true
          :db_id                   (:id database)
          :schema                  (:schema table)
          :description             (:description table)
          :database_require_filter (:database_require_filter table)
          :display_name            (or (:display_name table)
                                       (warehouse-schema.humanization/name->human-readable-name (:name table)))
          :name                    (:name table)
          :is_writable             (:is_writable table)}
         (u/select-keys-when table :non-nil #{:estimated_row_count :table_type :view_definition :estimated_bytes
                                              :table_last_altered_at :partition_by :clustering_columns})
         (when (:field_order table)
           {:field_order (:field_order table)})
         (when (:data_source table)
           {:data_source (:data_source table)})
         (when (:data_authority table)
           {:data_authority (:data_authority table)})
         (when sample?
           {:data_authority :ingested
            :data_source    :ingested})))

(mu/defn- insert-table! :- (ms/InstanceOf :model/Table)
  "Inserts a new table in `database`, ready to be synced; `:sample?` is whether `database` is the Sample Database."
  [database :- i/DatabaseInstance
   table    :- TableMetadata
   options  :- [:map {:closed true} [:sample? :boolean]]]
  (first (table/create-tables! [(new-table-row database table options)])))

(mu/defn create-table! :- (ms/InstanceOf :model/Table)
  "Creates a new table in the database, ready to be synced.
   Throws an exception if there is already a table with the same name, schema and database ID."
  [database :- i/DatabaseInstance
   table    :- TableMetadata]
  (insert-table! database table {:sample? (sync.db/database-sample? (:id database))}))

(mu/defn- reactivation-changes :- :map
  "The changes that mark `existing`, an inactive Table instance we already hold, active again and refresh its
  cruft-dependent columns, where `:sample?` is whether `database` is the Sample Database."
  [database          :- i/DatabaseInstance
   existing          :- (ms/InstanceOf :model/Table)
   {:keys [sample?]} :- [:map {:closed true} [:sample? :boolean]]]
  (cond-> (cruft-dependent-cols existing database ::reactivate)
    ;; do not unhide tables w/ cruft settings
    (some? (:visibility_type existing)) (dissoc :visibility_type)
    true                                (assoc :active true)
    sample?                             (assoc :data_authority :ingested
                                               :data_source    :ingested)))

(mu/defn- reactivate-tables!
  "Mark the existing inactive Tables `existing`, Table instances we already hold, active again with one call,
  refreshing their cruft-dependent columns, where `:sample?` is whether `database` is the Sample Database."
  [database :- i/DatabaseInstance
   existing :- [:sequential (ms/InstanceOf :model/Table)]
   options  :- [:map {:closed true} [:sample? :boolean]]]
  (when (seq existing)
    (sync.updates/update-tables-unless-user-set! (mapv (fn [table] [table (reactivation-changes database table options)])
                                                       existing))))

(mu/defn create-or-reactivate-table!
  "Create a single new table in the database, or mark it as active if a matching inactive one exists."
  [database :- i/DatabaseInstance
   {schema :schema table-name :name :as table} :- TableMetadata]
  (if-let [existing (sync.db/inactive-table-by-schema-and-name (u/the-id database) schema table-name)]
    (reactivate-tables! database [existing] {:sample? (sync.db/database-sample? (u/the-id database))})
    (create-table! database table)))

;; TODO - should we make this logic case-insensitive like it is for fields?

(def ^:private table-name-max-length
  "Maximum length of the `metabase_table.name` column in the application DB (a `varchar(256)`). Tables whose name is
  longer than this can't be stored.

  As with Fields, an alternative would be to widen the column, but `name` is part of the `idx_unique_table` unique
  constraint whose key also includes the `varchar(254)` schema helper, so on MySQL/InnoDB there's only room to grow
  `name` to roughly `varchar(512)` — still short of e.g. BigQuery's 1024-character table names. Truncating is not an
  option either: `name` is the real warehouse table name used to generate SQL."
  256)

(def ^:private table-schema-max-length
  "Maximum length of the `metabase_table.schema` column in the application DB (a `varchar(254)`). Tables in a
  schema/dataset whose name is longer than this can't be stored — BigQuery dataset names, for instance, can be up to
  1024 characters."
  254)

(mu/defn- table-name-or-schema-too-long? :- :boolean
  "Whether `table`'s name or schema is too long to store in the application DB (see `table-name-max-length` /
  `table-schema-max-length`)."
  [{table-name :name, table-schema :schema} :- i/DatabaseMetadataTable]
  (boolean
   (or (< table-name-max-length (count table-name))
       (< table-schema-max-length (count (or table-schema ""))))))

(mu/defn- remove-tables-with-too-long-names :- [:set i/DatabaseMetadataTable]
  "Drop any tables in `db-metadata-tables` whose name or schema is too long to store in the application DB (see
  `table-name-max-length` / `table-schema-max-length`), logging a warning. A single over-long table name or schema
  would otherwise abort creation of all remaining new tables for the database."
  [database           :- i/DatabaseInstance
   db-metadata-tables :- [:set i/DatabaseMetadataTable]]
  (let [{too-long true, ok false} (group-by table-name-or-schema-too-long? db-metadata-tables)]
    (when (seq too-long)
      (log/warnf "Skipping %d Table(s) in %s whose name or schema is too long to store: %s"
                 (count too-long)
                 (sync-util/name-for-logging database)
                 (pr-str (sort (map (fn [{:keys [schema name]}] (str schema "." name)) too-long)))))
    (set ok)))

(mu/defn- create-tables! :- [:sequential (ms/InstanceOf :model/Table)]
  "Insert brand-new tables for `database`, returning the created `:model/Table` instances. Sorted by
  `[schema name]` so auto-increment ids are assigned deterministically."
  [database            :- i/DatabaseInstance
   new-table-metadatas :- [:set i/DatabaseMetadataTable]
   options             :- [:map {:closed true} [:sample? :boolean]]]
  (doseq [table-metadata new-table-metadatas]
    (log/info "Found new table:"
              (sync-util/name-for-logging (mi/instance :model/Table table-metadata))))
  (let [field-order (some-> (:engine database) driver/default-field-order)]
    (table/create-tables! (mapv (fn [table-metadata]
                                  (new-table-row database (m/assoc-some table-metadata :field_order field-order) options))
                                (sort-by (juxt :schema :name) new-table-metadatas)))))

(mu/defn- retire-tables!
  "Mark the active Tables with `table-ids` as inactive."
  [table-ids :- [:set ::lib.schema.id/table]]
  (when (seq table-ids)
    (log/info "Marking tables as inactive:" (pr-str table-ids))
    (table/update-tables! (for [id (vec table-ids)] {:id id :active false}))))

(def ^:private keys-to-update
  [:description :database_require_filter :estimated_row_count :visibility_type :initial_sync_status :is_writable
   :table_type :view_definition :estimated_bytes :table_last_altered_at :partition_by :clustering_columns])

(defn- temporal-epoch-ms [v]
  (when v
    (try
      (.toEpochMilli (t/instant v))
      (catch Exception _ nil))))

(mu/defn- table-metadata-changes
  "The changes to make to the table metadata if it has changed, as a pair of `metabase-table` and its changes, or nil
  when nothing changes, without writing them."
  [table-metadata :- i/DatabaseMetadataTable
   metabase-table :- (ms/InstanceOf :model/Table)
   metabase-database :- i/DatabaseInstance]
  (let [old-table               (select-keys metabase-table keys-to-update)
        new-table               (-> (zipmap keys-to-update (repeat nil))
                                    (merge table-metadata
                                           (cruft-dependent-cols metabase-table metabase-database
                                                                 ::update))
                                    (select-keys keys-to-update))
        ;; clojure.data/diff diffs sequential values element-by-element ([nil "b"]), so compare clustering_columns and
        ;; temporal instants explicitly and replace whole values when changed.
        scalar-keys             (remove #{:clustering_columns :table_last_altered_at} keys-to-update)
        [_ changes _]           (data/diff (select-keys old-table scalar-keys)
                                           (select-keys new-table scalar-keys))
        old-clustering          (some-> (:clustering_columns old-table) vec)
        new-clustering          (some-> (:clustering_columns new-table) vec)
        old-altered-ms          (temporal-epoch-ms (:table_last_altered_at old-table))
        new-altered-ms          (temporal-epoch-ms (:table_last_altered_at new-table))
        changes                 (cond-> (or changes {})
                                  (not= old-clustering new-clustering)
                                  (assoc :clustering_columns new-clustering)

                                  (not= old-altered-ms new-altered-ms)
                                  (assoc :table_last_altered_at (:table_last_altered_at new-table)))
        changes                 (cond-> changes
                                  ;; we only update the description if the initial state is nil
                                  ;; because don't want to override the user edited description if it exists:
                                  (some? (:description old-table))
                                  (dissoc changes :description)

                                  (or
                                   ;; don't unhide tables that were hidden w/ cruft settings
                                   (some? (:visibility_type old-table))
                                   ;; noop
                                   (= (:visibility_type new-table) (:visibility_type old-table)))
                                  (dissoc changes :visibility_type)

                                  ;; don't mark computed tables as writable — they are derived
                                  ;; and should never be editable, regardless of what the driver reports
                                  (= :computed (:data_authority metabase-table))
                                  (dissoc changes :is_writable))]
    (doseq [[k v] changes]
      (log/infof "%s of %s changed from %s to %s"
                 k
                 (sync-util/name-for-logging metabase-table)
                 (get metabase-table k)
                 v))
    (when (seq changes)
      [metabase-table changes])))

(mu/defn- update-tables-metadata-if-needed! :- :int
  "Update metadata for the tables present in both `table-metadatas` and `metabase-tables`. Returns
  the number of tables actually updated."
  [table-metadatas :- [:set i/DatabaseMetadataTable]
   metabase-tables :- [:set (ms/InstanceOf :model/Table)]
   metabase-database :- i/DatabaseInstance]
  (let [name+schema->table-metadata (m/index-by (juxt :name :schema) table-metadatas)
        name+schema->metabase-table (m/index-by (juxt :name :schema) metabase-tables)
        pairs                       (into []
                                          (keep (fn [name+schema]
                                                  (table-metadata-changes (name+schema->table-metadata name+schema)
                                                                          (name+schema->metabase-table name+schema)
                                                                          metabase-database)))
                                          (set/intersection (set (keys name+schema->table-metadata))
                                                            (set (keys name+schema->metabase-table))))]
    (when (seq pairs)
      (sync.updates/update-tables-unless-user-set! pairs))
    (count pairs)))

(def ^:private table-sync-batch-size
  "How many warehouse tables to reconcile against the app DB at a time. Bounds peak memory so a
  database with tens of thousands of tables doesn't have to be diffed all at once."
  1000)

(mu/defn- ignore-table? :- :boolean
  "Tables we never create `:model/Table` rows for: the special `_metabase_metadata` table (its
  contents are applied to other Tables/Fields instead) and temporary transform output tables."
  [table :- i/DatabaseMetadataTable]
  (boolean
   (or (metabase-metadata/is-metabase-metadata-table? table)
       (sync-util/is-temp-transform-table? table))))

(mu/defn- table-name+schema :- TableNameAndSchema
  "The `{:name :schema}` identity a Table is keyed on during sync."
  [table :- TableMetadataOrInstance]
  (select-keys table [:name :schema]))

(mu/defn- existing-tables-by-name+schema :- :map
  "The `:model/Table` rows (active *and* inactive) for `database` matching any name in `tables`,
  indexed by `{:name :schema}`. Queries by name only -- not schema -- since `:schema` can be `nil`
  and `IN (NULL, ...)` wouldn't match; the exact `(name, schema)` match falls out of the index key."
  [database :- i/DatabaseInstance
   tables   :- [:set TableMetadataOrInstance]]
  (let [names (into [] (comp (map :name) (distinct)) tables)]
    (if (seq names)
      (m/index-by table-name+schema
                  (sync.db/tables-by-name (into [:model/Table :id :name :schema :data_authority :active] keys-to-update)
                                          (u/the-id database)
                                          names))
      {})))

(mu/defn- adjusted-schemas :- [:maybe [:map-of :string :string]]
  "Returns a map of `{old-schema new-schema}` for the app-DB schemas the driver re-qualifies. Streams
  the distinct schemas straight from the DB (selecting only `:schema`) so we never materialize every
  table just to read their schemas."
  [driver   :- :keyword
   database :- i/DatabaseInstance]
  (transduce
   (comp (map :schema) (distinct))
   (completing
    (fn [accum schema]
      (let [new-schema (driver/adjust-schema-qualification driver database schema)]
        (cond-> accum
          (not= schema new-schema) (assoc schema new-schema)))))
   nil
   (sync.db/table-schemas-reducible (u/the-id database))))

(mu/defn- adjust-table-schemas!
  "Apply the `{old-schema new-schema}` renames from [[adjusted-schemas]] to the app-DB Table rows."
  [database          :- i/DatabaseInstance
   schemas-to-update :- [:maybe [:map-of :string :string]]]
  (when schemas-to-update
    (log/infof "Renaming schemas: %s" (pr-str schemas-to-update)))
  (when (seq schemas-to-update)
    (table/update-tables! (for [[schema new-schema] schemas-to-update
                                id                  (sync.db/table-ids-with-schema (:id database) schema)]
                            {:id id :schema new-schema}))))

(def ^:private
  ^{:doc "threshold after which deactivated tables will be archived"}
  archive-tables-threshold [-14 :day])

(mu/defn- archive-tables! :- :int
  "Archive the Tables deactivated for longer than the configured threshold, suffixing their names and skipping
  provisional transform targets, with one update call, or one Table at a time when it fails so that a name clash fails
  only its own Table, and return the number archived."
  [database :- i/DatabaseInstance]
  (let [;; we use UTC offset time for suffix, may not match db time but
        ;; it doesn't matter much, the source of time truth is `archived_at`,
        ;; we're just using this as a cheap namespace
        suffix (str "__mbarchiv__" (.toEpochSecond (t/offset-date-time)))
        [amount unit] archive-tables-threshold
        tables-to-archive (sync.db/tables-to-archive (u/the-id database) amount unit)
        archive-row       (fn [table] {:id (:id table) :archived_at (t/offset-date-time) :name (str (:name table) suffix)})
        rows              (into []
                                (keep (fn [table]
                                        (let [{new-name :name :as row} (archive-row table)]
                                          (if (> (count new-name) 256)
                                            (log/warnf "Cannot archive table %s, name too long" (:name table))
                                            (do
                                              (log/infof "Archiving table %s (deactivated at %s, new-name %s)"
                                                         (sync-util/name-for-logging table)
                                                         (:deactivated_at table)
                                                         new-name)
                                              [table row])))))
                                tables-to-archive)
        archive-one!      (fn [[table row]]
                            (try
                              ;; in the extremely unlikely case that there already exists a table with our
                              ;; archived name, we let it fail from hitting the unique constraints violation
                              ;; and just report the failure
                              (table/update-tables! [row])
                              1
                              (catch Throwable t
                                (log/errorf "Failed archiving table %s: %s" (sync-util/name-for-logging table) (ex-message t))
                                0)))]
    (if (empty? rows)
      0
      (try
        (table/update-tables! (mapv second rows))
        (count rows)
        (catch Throwable _
          (transduce (map archive-one!) + 0 rows))))))

(def ^:private SyncContext
  "State threaded through [[sync-table-batch!]] across the single reconcile pass."
  [:map {:closed true}
   [:created           :int]                                  ; running count of created/reactivated tables
   [:updated           :int]                                  ; running count of metadata-updated tables
   [:complete?         :boolean]                              ; false once any batch fails -- then we don't retire
   [:sample?           :boolean]                              ; whether the database is the Sample Database
   [:seen              (ms/InstanceOfClass ITransientSet)]     ; transient set of reconciled `:model/Table` ids
   [:metabase-metadata [:vector i/DatabaseMetadataTable]]])   ; captured `_metabase_metadata` table

(mu/defn- sync-table-batch! :- SyncContext
  "Reconcile one batch of warehouse tables against the app DB, threading the sync `context`.

  Captures any `_metabase_metadata` table(s) from the raw batch (for the downstream metabase-metadata
  step), then narrows the batch -- dropping tables we never sync, collapsing duplicate `(name, schema)`,
  dropping names too long for the app DB, and dropping workspace-isolated tables (they back canonical
  Tables via remap, so they get no `:model/Table` of their own) -- and creates/reactivates new tables
  and updates metadata on existing ones. The reconcile is error-handled per batch: on failure we log,
  skip the batch, and mark the sync incomplete so retirement is skipped."
  [database :- i/DatabaseInstance
   db-name  :- :string
   context  :- SyncContext
   batch    :- [:sequential i/DatabaseMetadataTable]]
  (letfn [(reconcile! []
            (let [tables         (as-> batch <>
                                   (into #{} (comp (remove ignore-table?) (m/distinct-by table-name+schema)) <>)
                                   (remove-tables-with-too-long-names database <>)
                                   (ws.table-remapping/filter-workspace-side-tables <> (u/the-id database)))
                  existing       (existing-tables-by-name+schema database tables)
                  existing-row   #(get existing (table-name+schema %))
                  already-active (into #{} (filter #(:active (existing-row %))) tables)
                  to-create      (into #{} (remove existing-row) tables)
                  to-reactivate  (into #{} (filter #(and (existing-row %) (not (:active (existing-row %))))) tables)
                  created        (when (seq to-create)
                                   (create-tables! database to-create (select-keys context [:sample?])))]
              (reactivate-tables! database (mapv existing-row to-reactivate) (select-keys context [:sample?]))
              (when (seq to-reactivate)
                (let [rows (existing-tables-by-name+schema database to-reactivate)]
                  (update-tables-metadata-if-needed! to-reactivate
                                                     (into #{} (keep #(get rows (table-name+schema %))) to-reactivate)
                                                     database)))
              {:created (+ (count to-create) (count to-reactivate))
               :updated (if (seq already-active)
                          (update-tables-metadata-if-needed! already-active
                                                             (into #{} (keep existing-row) already-active)
                                                             database)
                          0)
               :seen    (-> []
                            (into (map :id) created)
                            (into (keep (comp :id existing-row)) to-reactivate)
                            (into (keep (comp :id existing-row)) already-active))}))
          (conj-metabase-metadata [acc table]
            (cond-> acc
              (metabase-metadata/is-metabase-metadata-table? table) (conj table)))]
    (let [result (sync-util/with-error-handling (format "Error creating/reactivating tables for %s" db-name)
                   (reconcile!))]
      (if (map? result)
        (-> context
            (update :created + (:created result))
            (update :updated + (:updated result))
            (update :seen (fn [acc] (reduce conj! acc (:seen result))))
            (update :metabase-metadata (fn [acc] (reduce conj-metabase-metadata acc batch))))
        (assoc context :complete? false)))))

(mu/defn- retire-unseen-tables! :- :int
  "Retire active app-DB tables the warehouse no longer reports. `seen` holds the `:model/Table` id of
  every table reconciled this sync (accumulated by [[sync-table-batch!]], including the injected
  workspace-canonical tuples). Streams the active app-DB table ids and retires, a batch at a time, the
  ones not in `seen` -- so we never hold either the full active set or the full retire set in memory.
  Returns the number retired."
  [database :- i/DatabaseInstance
   seen     :- [:set ::lib.schema.id/table]]
  (transduce
   (comp (map :id) (remove seen) (partition-all table-sync-batch-size))
   (completing (fn [retired batch]
                 (retire-tables! (set batch))
                 (+ retired (count batch))))
   0
   (sync.db/active-table-ids-reducible (u/the-id database))))

(mu/defn sync-tables-and-database!
  "Sync the `:model/Table` rows for `database` against its driver's `describe-database`, and the DB
  metadata (e.g. version) if present.

  Reconciles the warehouse tables against the app DB one batch at a time (see [[table-sync-batch-size]]),
  then retires the active app-DB tables the warehouse no longer reports -- so a database with tens of
  thousands of tables never has to be held or `clojure.data/diff`ed all at once. Returns
  `{:updated-tables <n> :total-tables <n>}`."
  ([database :- i/DatabaseInstance]
   (sync-tables-and-database! database (fetch-metadata/db-metadata database)))

  ([database    :- i/DatabaseInstance
    db-metadata :- i/DatabaseMetadata]
   (let [driver               (driver.u/database->driver database)
         db-name              (sync-util/name-for-logging database)
         multi-level-support? (driver.u/supports? driver :multi-level-schema database)
         schemas-to-update    (when multi-level-support?
                                (adjusted-schemas driver database))]
     (sync-util/with-error-handling (format "Error updating table schemas for %s" db-name)
       (adjust-table-schemas! database schemas-to-update))
     (when (some? (:version db-metadata))
       (sync-util/with-error-handling (format "Error updating database metadata for %s" db-name)
         (update-database-metadata! database db-metadata)))
     (let [reconcile-batch (fn reconcile-batch [context batch]
                             (sync-table-batch! database db-name context batch))
           context  (transduce (partition-all table-sync-batch-size)
                               (completing reconcile-batch)
                               {:created 0, :updated 0, :complete? true
                                :sample? (sync.db/database-sample? (:id database))
                                :seen (transient #{}), :metabase-metadata []}
                               (:tables db-metadata))
           context  (reconcile-batch context (ws.table-remapping/inject-workspace-canonical-tuples [] (u/the-id database)))
           {:keys [created updated complete?]} context]
       (when-let [holder (:metabase-metadata-tables db-metadata)]
         (vreset! holder (:metabase-metadata context)))
       (let [retired  (when complete?
                        (sync-util/with-error-handling (format "Error retiring tables for %s" db-name)
                          (retire-unseen-tables! database (persistent! (:seen context)))))
             archived (sync-util/with-error-handling (format "Error archiving tables for %s" db-name)
                        (archive-tables! database))]
         {:updated-tables (cond-> (+ created updated)
                            (int? retired)  (+ retired)
                            (int? archived) (+ archived))
          :total-tables   (sync.db/active-table-count (u/the-id database))})))))
