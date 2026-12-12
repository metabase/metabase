(ns metabase-enterprise.search.semantic.db.migration.impl
  (:require
   [clojure.string :as str]
   [honey.sql :as sql]
   [honey.sql.pg-ops :as sql.pg-ops]
   [metabase-enterprise.search.semantic.db :as semantic-search.db]
   [metabase-enterprise.search.semantic.index :as semantic.index]
   [metabase-enterprise.search.semantic.index-metadata :as semantic.index-metadata]
   [metabase-enterprise.search.semantic.util :as semantic.util]
   [metabase.collections.curation :as collections.curation]
   [metabase.config.core :as config]
   [metabase.search.embeddings.provider :as embeddings.provider]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [next.jdbc :as jdbc]
   [next.jdbc.result-set :as jdbc.rs]))

(def schema-version
  "Version to compare the [[metabase-enterprise.search.semantic.db.migration/db-version]] with. If this is higher,
  schema migration will be performed."
  3)

(def ^:private app-db-sentinel-tables
  "Tables specific to a Metabase application database, chosen to avoid generic names (e.g. Liquibase's
  `databasechangelog`) that a genuinely dedicated pgvector database might also carry.
  Their presence in a to-be-wiped dedicated database means MB_PGVECTOR_DB_URL was pointed at an app db."
  #{"core_user" "metabase_database"})

(def ^:private dlq-table-pattern
  "One dead-letter queue per index, `dlq_<index-id>`
  (see [[metabase-enterprise.search.semantic.dlq/dlq-table-name-kw]])."
  #"\Adlq_\d+\z")

(def ^:private repair-table-pattern
  "Repair's scratch tables, `repair_<millis>_<6 chars>`
  (see [[metabase-enterprise.search.semantic.repair/repair-table-name]])."
  #"\Arepair_\d+_[a-z0-9]{6}\z")

(defn- semantic-search-table?
  "Whether a bare table name is one this module creates: a control table, an index table, a DLQ, or a
  repair scratch table.
  Name *shapes*, not prefixes — a dedicated store's default schema is shared, and a cohabitant is free to
  call something `index_history`. [[semantic.index/index-table-name?]] is the same contract orphan
  cleanup uses to decide what it may drop."
  [index-metadata {:keys [tablename]}]
  (boolean
   (or (contains? (into #{} (map #(semantic.util/table-name-part (index-metadata %)))
                        [:metadata-table-name :control-table-name :gate-table-name])
                  tablename)
       (semantic.index/index-table-name? tablename)
       (re-matches dlq-table-pattern tablename)
       (re-matches repair-table-pattern tablename))))

(defn- drop-all-but-migration-table
  "Destructive: clears out semantic-search storage ahead of recreating it from scratch.
  When index-metadata carries a `:schema` (shared app-db mode) ONLY tables inside that schema may be
  dropped — the application's tables live in other schemas and must never be touched here.
  Without a `:schema` the database is assumed dedicated to semantic search and its default schema is
  swept, but only for tables [[semantic-search-table?]] recognizes — the schema is shared, and an index
  library retrieval built before it had a schema of its own still sits there until adoption moves it.
  Refuses outright when the database looks like a Metabase app db (MB_PGVECTOR_DB_URL pointed at the
  application database would otherwise destroy it here, on first init)."
  [index-metadata tx]
  (let [schema (:schema index-metadata)
        tables (jdbc/execute! tx
                              (sql/format
                               {:select [:schemaname :tablename]
                                :from   [:pg_tables]
                                :where  (if schema
                                          [:and
                                           [:= :schemaname [:inline schema]]
                                           [:<> :tablename ^:allow-raw-sql [:inline "migration"]]]
                                          ;; dedicated mode only ever creates tables in the default
                                          ;; schema, so the reset has no business outside it
                                          [:and
                                           [:= :schemaname ^:allow-raw-sql [:raw "current_schema()"]]
                                           [:<> :tablename  ^:allow-raw-sql [:inline "migration"]]])})
                              {:builder-fn jdbc.rs/as-unqualified-lower-maps})]
    ;; the sentinel scan reads every table in scope, not just ours: an app db is recognized by tables we
    ;; would never drop
    (when (and (nil? schema)
               (some (comp app-db-sentinel-tables :tablename) tables))
      (throw (ex-info (str "Refusing to reset the semantic search database: it contains Metabase application"
                           " tables. Point MB_PGVECTOR_DB_URL at a dedicated pgvector database, or unset it to"
                           " share the application database in the isolated semantic_search schema.")
                      {:type ::refused-app-db-wipe})))
    (doseq [{:keys [schemaname tablename]}
            (cond->> tables
              ;; the module's own schema holds nothing else, so a reset there is free to clear leftovers
              ;; from older naming schemes. A dedicated store's default schema is shared.
              (nil? schema) (filter (partial semantic-search-table? index-metadata)))]
      (jdbc/execute! tx
                     (sql/format
                      {:drop-table [[[:raw (str (semantic.util/quote-ident schemaname) "."
                                                (semantic.util/quote-ident tablename))]]]})))))

(defn- quoted-table-name
  [table-name]
  (->> (semantic.util/qualified-table-parts table-name)
       (remove nil?)
       (map semantic.util/quote-ident)
       (str/join ".")))

(defn- add-embedding-space-metadata!
  "Migration 3: preserve existing semantic indexes and add immutable embedding-space metadata."
  [tx index-metadata]
  (let [table-name        (:metadata-table-name index-metadata)
        control-table-name (:control-table-name index-metadata)
        table             (keyword table-name)]
    (jdbc/execute! tx [(format "ALTER TABLE %s ADD COLUMN IF NOT EXISTS embedding_space_id TEXT"
                               (quoted-table-name table-name))])
    ;; Legacy rows have no trustworthy revision provenance. Keep this nullable and let their backfilled
    ;; embedding-space ID represent the old, explicitly unspecified revision.
    (jdbc/execute! tx [(format "ALTER TABLE %s ADD COLUMN IF NOT EXISTS model_revision TEXT"
                               (quoted-table-name table-name))])
    (doseq [{:keys [id provider model_name vector_dimensions]}
            (jdbc/execute! tx
                           (sql/format {:select [:id :provider :model_name :vector_dimensions]
                                        :from   [table]})
                           {:builder-fn jdbc.rs/as-unqualified-lower-maps})]
      (let [space-id (:embedding-space-id
                      (embeddings.provider/legacy-resolved-model
                       {:provider provider :model-name model_name :vector-dimensions vector_dimensions}))]
        (jdbc/execute! tx
                       (sql/format {:update table
                                    :set    {:embedding_space_id space-id}
                                    :where  [:= :id id]}))))
    (jdbc/execute! tx [(format "ALTER TABLE %s ALTER COLUMN embedding_space_id SET NOT NULL"
                               (quoted-table-name table-name))])
    (jdbc/execute! tx
                   (sql/format {:update (keyword control-table-name)
                                :set    {:version (:version index-metadata)}
                                :where  [:= :id 0]}
                               :quoted true))))

(defn migrate-schema!
  "Migrate schema (control, metadata, gate, ...). Migration author is responsible for removing leftovers if necessary
  and in general leaving schema in desired state."
  [tx {:keys [index-metadata from-version] :as _opts}]
  (if (= 2 from-version)
    (add-embedding-space-metadata! tx index-metadata)
    (do
      ;; Older versions retain the existing reset migration. Only v2 has enough metadata to backfill safely.
      (drop-all-but-migration-table index-metadata tx)
      (semantic.index-metadata/create-tables-if-not-exists! tx index-metadata)
      (semantic.index-metadata/ensure-control-row-exists! tx index-metadata))))

(defn ensure-schema-compatibility!
  "Apply non-destructive additions that existing databases at the current schema version also need."
  [tx {:keys [index-metadata]}]
  (semantic.index-metadata/ensure-health-metric-columns! tx index-metadata))

(def dynamic-schema-version
  "Code version of dynamic schema (the index_<provider>_<model>_<dims> index tables). If higher than what's found in
  db dynamic schema migration will be attempted."
  9)

(defn- alter-index-tables!
  "Run `alter-fn` against each existing index table whose `index_version` is below `target-version`, then bump those
   rows' `index_version` to `target-version`. `alter-fn` is `(fn [execute! table-name])`. Tables listed in
   `index_metadata` but missing from the database (e.g. dropped externally) are skipped — leaving the metadata row
   in place to be cleaned up or re-created elsewhere."
  [tx index-metadata target-version alter-fn]
  (let [metadata-table  (keyword (:metadata-table-name index-metadata))
        schema          (:schema index-metadata)
        execute!        (fn [q] (jdbc/execute! tx (sql/format q)))
        candidate-names (->> (execute! {:select-distinct [:table_name]
                                        :from            [metadata-table]
                                        :where           [[:< :index_version target-version]]})
                             (mapcat vals))
        ;; stored table_name values are schema-qualified in app-db mode; pg_tables lists bare names
        existing-bare   (when (seq candidate-names)
                          (->> (execute! {:select [:tablename]
                                          :from   [:pg_tables]
                                          :where  (cond-> [:and [:in :tablename (mapv semantic.util/table-name-part candidate-names)]]
                                                    schema (conj [:= :schemaname [:inline schema]]))})
                               (mapcat vals)
                               set))
        table-names     (filter (comp existing-bare semantic.util/table-name-part) candidate-names)]
    (when (seq table-names)
      (doseq [table-name table-names]
        (alter-fn execute! table-name))
      (execute! {:update metadata-table
                 :set    {:index_version target-version}
                 :where  [[:in :table_name (vec table-names)]]}))))

(defn- add-personal-owner-id-column!
  "Migration 2: Add `personal_owner_id` column to index tables for SQL-level personal collection filtering."
  [tx index-metadata]
  (alter-index-tables! tx index-metadata 2
                       (fn [execute! table-name]
                         (execute! {:alter-table [(keyword table-name)]
                                    :add-column  [[:personal_owner_id :int :if-not-exists]]}))))

(defn- add-collection-type-and-data-layer-columns!
  "Migration 3: Add `collection_type` and `data_layer` columns to index tables.
  `collection_type` is surfaced for downstream consumers (e.g. `metabase.search.impl/serialize`);
  `data_layer` powers the `:data-layer` scorer (per-tier weights under `:data-layer/*`).
  The `:library` scorer was reworked in migration 4 to read `root_collection_type` instead."
  [tx index-metadata]
  (alter-index-tables! tx index-metadata 3
                       (fn [execute! table-name]
                         (execute! {:alter-table [(keyword table-name)]
                                    :add-column  [[:collection_type :text :if-not-exists]]})
                         (execute! {:alter-table [(keyword table-name)]
                                    :add-column  [[:data_layer :text :if-not-exists]]}))))

(defn- library-root-type-by-collection-id
  "Map `collection-id → root-collection-type` for every collection in a Library tree.
  Returns `{}` and logs a warning if the appdb lookup fails."
  [library-types]
  ;; Catch covers test setups that exercise pgvector before the appdb schema is up;
  ;; production semantic-search init always runs after appdb migration.
  (try
    (u/for-map [{root-id :id root-type :type} (semantic-search.db/library-root-collections library-types)
                coll-id (cons root-id (semantic-search.db/descendant-collection-ids root-id))]
      [coll-id root-type])
    (catch Exception e
      (log/warnf "Skipping Library forest backfill — appdb lookup failed: %s" (ex-message e))
      {})))

(defn- add-root-collection-type-column!
  "Migration 4: add `root_collection_type` to index tables, backfilling first from each row's
  gate document and then from an appdb sweep of the Library forest. Drives the `:library` scorer."
  [tx index-metadata]
  ;; Library types are hardcoded: migrations are frozen snapshots, and semantic-search doesn't `:use` `collections`.
  (let [gate-table           (:gate-table-name index-metadata)
        library-types        ["library" "library-data" "library-metrics"]
        ;; Resolved once — the same map applies to every index table.
        root-type-by-coll-id (library-root-type-by-collection-id library-types)]
    (alter-index-tables!
     tx index-metadata 4
     (fn [execute! table-name]
       (let [kw-tbl             (keyword table-name)
             kw-gate            (keyword gate-table)
             model-col          (semantic.util/column-keyword table-name "model")
             model-id-col       (semantic.util/column-keyword table-name "model_id")
             root-coll-type-col (semantic.util/column-keyword table-name "root_collection_type")
             gate-id            (semantic.util/column-keyword gate-table "id")
             gate-doc-root      [:->> (semantic.util/column-keyword gate-table "document") ^:allow-raw-sql [:inline "root_collection_type"]]
             composite-gate-id  [:|| model-col ^:allow-raw-sql [:inline "_"] model-id-col]]
         (execute! {:alter-table [kw-tbl] :add-column [[:root_collection_type :text :if-not-exists]]})
         ;; Per-row backfill: take whatever the gate document says — authoritative when present.
         (execute! {:update kw-tbl
                    :from   [kw-gate]
                    :set    {:root_collection_type gate-doc-root}
                    :where  [:and
                             [:= gate-id composite-gate-id]
                             [:= root-coll-type-col nil]
                             [:!= gate-doc-root nil]]})
         ;; Forest backfill: one UPDATE per distinct root type, filling rows the gate doc missed.
         (doseq [[root-type entries] (group-by val root-type-by-coll-id)]
           (execute! {:update kw-tbl
                      :set    {:root_collection_type ^:allow-raw-sql [:inline root-type]}
                      :where  [:and
                               [:= :root_collection_type nil]
                               [:in :collection_id (mapv key entries)]]})))))))

(defn- curated-table-ids
  "The ids of the curated tables, the active published-final ones, as strings matching `model_id`.
  Throws outside tests if the appdb lookup fails; a silent skip would corrupt curation in prod."
  []
  ;; the index's root_collection_type can't stand in for this: migration 4 set it on tables from collection_id
  ;; without checking is_published
  (try
    (into [] (map (comp str :id)) (semantic-search.db/published-final-table-ids-reducible))
    (catch Exception e
      (when-not config/is-test?
        (throw e))
      (log/warnf "Skipping semantic table curation backfill — appdb unavailable (test): %s" (ex-message e))
      nil)))

(defn- official-collection-dashboard-ids
  "Ids (as strings) of non-archived dashboards in an official collection.
  official_collection is new on the dashboard search spec, so existing index dashboard rows have it unset
  and curated-honeysql would miss official-only dashboards; this backfills them from the appdb.
  Throws outside tests if the appdb lookup fails."
  []
  (try
    (let [official-coll-ids (semantic-search.db/official-collection-ids)]
      (if (empty? official-coll-ids)
        []
        (into [] (map (comp str :id))
              (semantic-search.db/unarchived-dashboard-ids-in-collections-reducible (vec official-coll-ids)))))
    (catch Exception e
      (when-not config/is-test?
        (throw e))
      (log/warnf "Skipping semantic dashboard curation backfill — appdb unavailable (test): %s" (ex-message e))
      nil)))

(defn- index-empty?
  "True when the index table has no rows yet.
  A fresh index migrated up before its first population has nothing to backfill (ingestion computes
  `curated` directly at the current version), so the appdb sweep is skipped for it."
  [execute! kw-tbl]
  (empty? (execute! {:select [:id] :from [kw-tbl] :limit 1})))

(defn- update-model-rows-in-batches!
  "Apply `set-map` to the index table's `model` rows for `model-ids`, chunked so a large id list never
  becomes one oversized statement.
  The `model-ids` are already strings.
  An `extra-where` clause, when given, narrows the rows further."
  ([execute! kw-tbl model model-ids set-map]
   (update-model-rows-in-batches! execute! kw-tbl model model-ids set-map nil))
  ([execute! kw-tbl model model-ids set-map extra-where]
   (doseq [chunk (partition-all 5000 model-ids)]
     (execute! {:update kw-tbl
                :set    set-map
                :where  (cond-> [:and
                                 [:= :model ^:allow-raw-sql [:inline model]]
                                 [:in :model_id (vec chunk)]]
                          extra-where (conj extra-where))}))))

(defn- add-data-authority-and-curated-columns!
  "Migration 5: add `data_authority` and the precomputed `curated` flag to index tables.
  `curated` backs the `curated` search filter, which the browse and search pages and Metabot use.
  Non-table rows compute `curated` from index columns via [[metabase.collections.curation/curated-honeysql]]
  (is_published forced false — the index lacks it), covering verified cards, official cards, and library
  content via `root_collection_type`. Two bounded appdb sweeps fix what the index columns can't express for
  existing rows: tables are curated only when published-final (the index's `root_collection_type` isn't
  is_published-gated for tables, so it's never used for table curation), and official-only dashboards (whose
  official_collection column is new and unset on existing rows).
  Empty (freshly migrated, not-yet-populated) index tables are skipped, since ingestion populates them.
  Known limitation: the backfill writes the `curated` column (used for filtering) but not `legacy_input`, from
  which results are reconstructed.
  So migrated rows surface the new is_curated/data_layer LLM annotations only after their next reindex, while
  the curated *filter* is correct immediately.
  Changing the rule needs a new migration to recompute this, as [[uncurate-authoritative-tables!]] does; the
  `is_remote_synced` signal counts as false here, since [[add-is-remote-synced-column!]] adds that column and marks the
  rows of remote-synced collections curated."
  [tx index-metadata]
  (let [curated-expr (collections.curation/curated-honeysql
                      (fn [signal] (if (#{:is_published :is_remote_synced} signal) [:inline false] signal)))
        ;; resolved lazily so the appdb sweeps only run once a non-empty index table is found
        tables       (delay (curated-table-ids))
        dashboards   (delay (official-collection-dashboard-ids))]
    (alter-index-tables!
     tx index-metadata 5
     (fn [execute! table-name]
       (let [kw-tbl (keyword table-name)]
         (execute! {:alter-table [kw-tbl] :add-column [[:data_authority :text :if-not-exists]]})
         (execute! {:alter-table [kw-tbl] :add-column [[:curated :boolean :if-not-exists]]})
         (when-not (index-empty? execute! kw-tbl)
           ;; Non-table rows from index columns (cards accurate; official-only dashboards fixed below).
           (execute! {:update kw-tbl
                      :set   {:curated curated-expr}
                      :where [:and [:= :curated nil] [:!= :model ^:allow-raw-sql [:inline "table"]]]})
           ;; Tables: curated only from the appdb sweep.
           (update-model-rows-in-batches! execute! kw-tbl "table" @tables {:curated true})
           ;; Dashboards: official_collection is new on the spec, so backfill both it and curated for
           ;; official dashboards (curated alone would leave them scoring as non-official until reindex).
           (update-model-rows-in-batches! execute! kw-tbl "dashboard" @dashboards
                                          {:curated true :official_collection true})))))))

(defn- content-btree-index-names
  "Names of the B-tree indexes on `content` of index table `table-name`, read from the catalog."
  [tx table-name]
  ;; From the catalog, since a B-tree created by an older version can sit under a name Postgres truncated.
  ;; Matched on catalog structure, since index definition text varies with session quoting settings.
  (->> (jdbc/execute! tx
                      [(str "SELECT i.relname AS indexname"
                            " FROM pg_index x"
                            " JOIN pg_class i ON i.oid = x.indexrelid"
                            " JOIN pg_am am ON am.oid = i.relam"
                            " JOIN pg_attribute a ON a.attrelid = x.indrelid AND a.attnum = x.indkey[0]"
                            " WHERE x.indrelid = to_regclass(?) AND am.amname = 'btree'"
                            " AND x.indnkeyatts = 1 AND a.attname = 'content'")
                       (semantic.util/quote-table table-name)]
                      {:builder-fn jdbc.rs/as-unqualified-lower-maps})
       (map :indexname)))

(defn- replace-content-btree-with-hash-index!
  "Migration 6: replace the B-tree index on `content` with a hash index.
  A B-tree entry is capped at about 2.7 KB, which rejects long text.
  The index serves only the equality lookup that reuses embeddings, which a hash index supports for any length."
  [tx index-metadata]
  (alter-index-tables!
   tx index-metadata 6
   (fn [_execute! table-name]
     (let [index      {:table-name table-name}
           ;; the hash index takes over the B-tree's name; see [[semantic.index/content-index-name]] for why
           final-name (semantic.index/content-index-name index)
           temp-name  (semantic.index/hash-identifier-if-exceeds-pg-limit
                       (str (semantic.util/table-name-part table-name) "_content_hash_tmp"))
           qualified  #(semantic.util/quote-table (semantic.index/schema-qualified-index-name index %))]
       ;; build the replacement first, so the embedding lookup is never left without an index
       (jdbc/execute! tx [(format "CREATE INDEX IF NOT EXISTS %s ON %s USING hash (content)"
                                  (semantic.util/quote-ident temp-name)
                                  (semantic.util/quote-table table-name))])
       ;; the index already holding the final name goes too, so a re-run replaces it rather than failing
       (doseq [old-name (distinct (cons final-name (content-btree-index-names tx table-name)))]
         (jdbc/execute! tx [(str "DROP INDEX IF EXISTS " (qualified old-name))]))
       (jdbc/execute! tx [(format "ALTER INDEX %s RENAME TO %s"
                                  (qualified temp-name)
                                  (semantic.util/quote-ident final-name))])))))

(def ^:private legacy-input-object
  "`legacy_input` as a JSON object: some older rows hold it double-encoded, as a JSON string, which `jsonb_set` and
  key deletion fail on."
  [:case [:= [:jsonb_typeof :legacy_input] ^:allow-raw-sql [:inline "string"]]
   [:cast [sql.pg-ops/hash>> :legacy_input ^:allow-raw-sql [:inline "{}"]] :jsonb]
   :else :legacy_input])

(defn- uncurate-authoritative-tables!
  "Migration 7: un-curate the table rows indexed as `authoritative`.
  An `authoritative` data authority used to make a table curated.
  The value is gone from the appdb, so those rows lose `curated` unless they are published-final, and their
  `data_authority` is cleared.
  Only those rows change; other table rows already have the right `curated`.
  Both the `curated` column (used for filtering) and `legacy_input` (from which results are reconstructed)
  change, so results stop showing those tables as curated before their next reindex.
  Empty (freshly migrated, not-yet-populated) index tables are skipped, since ingestion populates them."
  [tx index-metadata]
  (let [;; resolved lazily so the appdb sweep only runs once a non-empty index table is found
        tables        (delay (curated-table-ids))
        authoritative [:= :data_authority ^:allow-raw-sql [:inline "authoritative"]]
        set-curated   (fn [curated?]
                        {:curated        curated?
                         :data_authority nil
                         :legacy_input   [:jsonb_set [:- legacy-input-object ^:allow-raw-sql [:inline "data_authority"]]
                                          ^:allow-raw-sql [:inline "{curated}"]
                                          [:cast ^:allow-raw-sql [:inline (str curated?)] :jsonb]]})]
    (alter-index-tables!
     tx index-metadata 7
     (fn [execute! table-name]
       (let [kw-tbl (keyword table-name)]
         (when-not (index-empty? execute! kw-tbl)
           ;; published-final rows first: clearing data_authority takes a row out of the second update
           (update-model-rows-in-batches! execute! kw-tbl "table" @tables (set-curated true) authoritative)
           (execute! {:update kw-tbl
                      :set    (set-curated false)
                      :where  [:and [:= :model ^:allow-raw-sql [:inline "table"]] authoritative]})))))))

(defn- remote-synced-collection-ids
  "The ids of the remote-synced Collections.
  Throws outside tests if the appdb lookup fails."
  []
  (try
    (vec (semantic-search.db/remote-synced-collection-ids))
    (catch Exception e
      (when-not config/is-test?
        (throw e))
      (log/warnf "Skipping semantic remote-synced backfill — appdb unavailable (test): %s" (ex-message e))
      nil)))

(defn- add-is-remote-synced-column!
  "Migration 8: add the `is_remote_synced` column to index tables, and set it and `curated` to true on the card, model,
  metric and dashboard rows of remote-synced collections.
  Both the `curated` column (used for filtering) and `legacy_input` (from which results are reconstructed) change.
  An empty (freshly migrated, not-yet-populated) index table gets the column but no backfill, since ingestion
  populates it."
  [tx index-metadata]
  (let [;; resolved lazily so the appdb lookup only runs once a non-empty index table is found
        collection-ids (delay (remote-synced-collection-ids))]
    (alter-index-tables!
     tx index-metadata 8
     (fn [execute! table-name]
       (let [kw-tbl (keyword table-name)]
         (execute! {:alter-table [kw-tbl] :add-column [[:is_remote_synced :boolean :if-not-exists]]})
         (when-not (index-empty? execute! kw-tbl)
           (doseq [chunk (partition-all 5000 @collection-ids)]
             (execute! {:update kw-tbl
                        :set    {:is_remote_synced true
                                 :curated          true
                                 :legacy_input     [:jsonb_set legacy-input-object
                                                    ^:allow-raw-sql [:inline "{curated}"]
                                                    [:cast ^:allow-raw-sql [:inline "true"] :jsonb]]}
                        :where  [:and
                                 [:in :model ["card" "dataset" "metric" "dashboard"]]
                                 [:in :collection_id (vec chunk)]]}))))))))

(defn- document-curation-collection-ids
  "The ids of the Collections that make a document curated: `:official` and `:remote-synced` ones as vectors, and
  `:library`, a map of the id of each Collection in a Library tree to its root's type.
  Throws outside tests if the appdb lookup fails."
  []
  (try
    {:official      (vec (semantic-search.db/official-collection-ids))
     :remote-synced (vec (semantic-search.db/remote-synced-collection-ids))
     ;; Library types are hardcoded: migrations are frozen snapshots.
     :library       (library-root-type-by-collection-id ["library" "library-data" "library-metrics"])}
    (catch Exception e
      (when-not config/is-test?
        (throw e))
      (log/warnf "Skipping semantic document curation backfill — appdb unavailable (test): %s" (ex-message e))
      {:official [] :remote-synced [] :library {}})))

(defn- curate-document-rows!
  "Migration 9: set `curated` on the document rows of official, remote-synced and Library collections, as the document
  search spec now indexes `official_collection` and `is_remote_synced` for them.
  Documents were curated only by Library membership, which rows indexed before `root_collection_type` existed lack, so
  the Library sweep also fills a missing `root_collection_type`.
  Both the `curated` column (used for filtering) and `legacy_input` (from which results are reconstructed) change.
  An empty (freshly migrated, not-yet-populated) index table is skipped, since ingestion populates it."
  [tx index-metadata]
  (let [;; resolved lazily so the appdb lookups only run once a non-empty index table is found
        ids (delay (document-curation-collection-ids))]
    (alter-index-tables!
     tx index-metadata 9
     (fn [execute! table-name]
       (let [kw-tbl      (keyword table-name)
             set-curated (fn [set-map]
                           (assoc set-map
                                  :curated      true
                                  :legacy_input [:jsonb_set legacy-input-object
                                                 ^:allow-raw-sql [:inline "{curated}"]
                                                 [:cast ^:allow-raw-sql [:inline "true"] :jsonb]]))
             curate!     (fn [collection-ids set-map extra-where]
                           (doseq [chunk (partition-all 5000 collection-ids)]
                             (execute! {:update kw-tbl
                                        :set    (set-curated set-map)
                                        :where  (cond-> [:and
                                                         [:= :model "document"]
                                                         [:in :collection_id (vec chunk)]]
                                                  extra-where (conj extra-where))})))]
         (when-not (index-empty? execute! kw-tbl)
           (curate! (:official @ids) {:official_collection true} nil)
           (curate! (:remote-synced @ids) {:is_remote_synced true} nil)
           (doseq [[root-type entries] (group-by val (:library @ids))]
             (curate! (map key entries)
                      {:root_collection_type root-type}
                      [:= :root_collection_type nil]))))))))

(defn migrate-dynamic-schema!
  "Migrate runtime-managed schema, i.e. the schema of the `index_...` index tables. Migration author is responsible for
  removing leftovers if necessary."
  [tx {:keys [index-metadata] :as _opts}]
  ;; migration 1: all tables dropped in schema migration in single function call
  ;; migration 2: add personal_owner_id column to index tables
  ;; migration 3: add collection_type and data_layer columns to index tables
  ;; migration 4: add root_collection_type column to index tables
  ;; migration 5: add data_authority and precomputed curated columns to index tables
  ;; migration 6: replace the B-tree index on content with a hash index
  ;; migration 7: stop counting authoritative tables as curated
  ;; migration 8: add the is_remote_synced column to index tables
  ;; migration 9: curate the document rows of official, remote-synced and Library collections
  (add-personal-owner-id-column! tx index-metadata)
  (add-collection-type-and-data-layer-columns! tx index-metadata)
  (add-root-collection-type-column! tx index-metadata)
  (add-data-authority-and-curated-columns! tx index-metadata)
  (replace-content-btree-with-hash-index! tx index-metadata)
  (uncurate-authoritative-tables! tx index-metadata)
  (add-is-remote-synced-column! tx index-metadata)
  (curate-document-rows! tx index-metadata))
