(ns metabase.lib-metric.dimension.jvm
  "JVM-only dimension computation. Moved from `dimension.cljc` so that
   `compute-dimension-pairs` can enrich columns with `:has-field-values`
   via a direct database lookup, which is only available on the JVM."
  (:require
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.db :as lib-metric.db]
   [metabase.lib-metric.dimension :as lib-metric.dimension]
   [metabase.lib-metric.metadata.provider :as lib-metric.provider]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.util :as lib.util]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :as perf])
  (:import (java.util UUID)))

(set! *warn-on-reflection* true)

(mr/def ::has-field-values-by-field-id
  "The `:has-field-values` of Fields by id, nil for a Field that is gone."
  [:map-of ::lib.schema.id/field [:maybe ::lib.schema.metadata/column.has-field-values]])

(mu/defn- has-field-values-by-field-id :- ::has-field-values-by-field-id
  "The `:has-field-values` of the Fields with `field-ids`, by id, read from the app DB."
  [field-ids :- [:set ::lib.schema.id/field]]
  (into {}
        (map (fn [field]
               [(:id field)
                (lib/infer-has-field-values
                 (lib-be/instance->metadata field :metadata/column))]))
        (lib-metric.db/fields field-ids)))

(mu/defn- cached-has-field-values-by-field-id :- ::has-field-values-by-field-id
  "A map of Field id to `:has-field-values`, with an entry for each of `field-ids` whose Field exists. When
   `metadata-provider` has a cache, each Field is read from the app DB once for that provider and later calls reuse
   what was read; the map then also holds the Fields that earlier calls read, with nil for a Field that is gone."
  [metadata-provider :- [:maybe ::lib.schema.metadata/metadata-providerable]
   field-ids         :- [:set ::lib.schema.id/field]]
  ;; One provider computes the dimensions of many metrics, often over the same tables: caching reads each table's
  ;; Fields once rather than once for each metric.
  (if-not (lib.metadata.protocols/cached-metadata-provider-with-cache? metadata-provider)
    (has-field-values-by-field-id field-ids)
    (let [cached  (lib.metadata.protocols/cached-value metadata-provider ::has-field-values {})
          missing (into #{} (remove #(contains? cached %)) field-ids)]
      (if (perf/empty? missing)
        cached
        ;; A Field that is gone or has no value is kept as nil, so that it is not read again.
        (u/prog1 (merge cached (zipmap missing (repeat nil)) (has-field-values-by-field-id missing))
          (lib.metadata.protocols/cache-value! metadata-provider ::has-field-values <>))))))

(defn enrich-columns-with-has-field-values
  "Batch-fetch `has_field_values` from Field and assoc `:has-field-values` onto each column. With a
   `metadata-provider` that has a cache, a Field is read once for that provider."
  ([cols]
   (enrich-columns-with-has-field-values nil cols))
  ([metadata-provider cols]
   (if (perf/empty? cols)
     cols
     (let [col-ids          (into #{} (keep :id) cols)
           field-values-map (when (seq col-ids)
                              (cached-has-field-values-by-field-id metadata-provider col-ids))]
       (perf/mapv (fn [col]
                    (if-let [hfv (get field-values-map (:id col))]
                      (assoc col :has-field-values hfv)
                      col))
                  cols)))))

(defn- field-id-ref
  "Build a field ref using the column's integer ID rather than its name.
   Source-card columns have integer :id but `lib/ref` produces name-based refs;
   dimension mappings need integer field IDs for the AST.

   For source-card columns that are FK-remapped (e.g. PRODUCTS.TITLE appearing as
   display value for ORDERS.PRODUCT_ID), `:lib/original-fk-field-id` captures the FK
   column. We include it as `:source-field` so the compiled query gets the implicit join."
  [column]
  (let [ref (lib/ref column)]
    (if (and (pos-int? (:id column))
             (not (pos-int? (nth ref 2 nil))))
      (cond-> (assoc ref 2 (:id column))
        (:lib/original-fk-field-id column)
        (assoc-in [1 :source-field] (:lib/original-fk-field-id column)))
      ref)))

(defn- dimension-id
  "Id for a computed dimension, derived from the entity it belongs to and the column it maps to rather than
   generated.

   A metric that stores no dimension list has its default list computed every time it is read (see
   [[default-dimensions]]), and nothing is stored, so a generated id would hand the same metric a different dimension
   set on every read. Anything that stored one of those ids, such as an exploration, would be pointing at nothing by
   the next read.

   `owner-key` scopes the id to its entity, so two metrics over the same column do not collide. That matters
   because ids are resolved entity-wide (`dimensions-for-table`) and instance-wide
   ([[metabase.lib-metric.dimension/dimension]]), not only against their own entity's `dimension_mappings`, and
   because the measure sync path persists these ids the first time it sees a column.

   Contrast [[group-id]], which is deliberately NOT scoped: a column group is the same group wherever it appears,
   and its id is already persisted unscoped on curated entities.

   `column-name` is in the seed because the target alone does not identify a column. [[field-id-ref]] rewrites a
   source-card column's ref to use the column's integer *field* id, and a model that joins one table twice — a
   self-join, or two joins to the same table — surfaces each of that table's fields twice with the same field id.
   The join alias that tells the two copies apart lives inside the *model's* query, not in the outer query's refs,
   so both targets reduce to the same [[metabase.lib-metric.dimension/field-ref->key]]. Without the name they
   would share an id, and since dimensions resolve by id, editing one would rewrite its twin. The deduplicated
   column name (`PRICE` vs `PRICE_2`) is what survives to tell them apart.

   This is a stable local seed, not a portable identity — `owner-key` and the target's field ids are both
   instance-local, so two instances derive different ids for the same logical dimension. Nothing depends on them
   agreeing: `dimensions` and `dimension_mappings` are serialized and imported as a unit."
  ^String [owner-key column-name target]
  (-> [owner-key column-name (lib-metric.dimension/field-ref->key target)]
      pr-str
      (.getBytes "UTF-8")
      UUID/nameUUIDFromBytes
      str))

(defn- column->computed-pair
  "Convert a column to a dimension/mapping pair. The dimension id is derived from `owner-key` and the mapping
   target; reconciliation replaces it with the persisted id when the column is already curated.
   The table-id is extracted from the column's metadata.
   When `group` is provided, it is attached to the dimension."
  ([owner-key column]
   (column->computed-pair owner-key column nil))
  ([owner-key column group]
   (let [target (field-id-ref column)
         has-field-values (lib/infer-has-field-values column)]
     {:dimension (cond-> {:id             (dimension-id owner-key (:name column) target)
                          :name           (:name column)
                          :effective-type (or (:effective-type column)
                                              (:base-type column))}
                   (:display-name column)    (assoc :display-name (:display-name column))
                   (:semantic-type column)   (assoc :semantic-type (:semantic-type column))
                   (:lib/source column)      (assoc :lib/source (:lib/source column))
                   (pos-int? (:id column))   (assoc :sources [(cond-> {:type :field, :field-id (:id column)}
                                                                (let [fp (:fingerprint column)]
                                                                  (and (perf/get-in fp [:type :type/Number :min])
                                                                       (perf/get-in fp [:type :type/Number :max])))
                                                                (assoc :binning true))])
                   has-field-values          (assoc :has-field-values has-field-values)
                   group                     (assoc :group group))
      :mapping   (cond-> {:type   :table
                          :target target}
                   (:table-id column) (assoc :table-id (:table-id column)))})))

(mu/defn- card-table-and-database-id :- [:maybe [:map
                                                 [:table_id    {:optional true} [:maybe ::lib.schema.id/table]]
                                                 [:database_id {:optional true} [:maybe ::lib.schema.id/database]]]]
  "[[lib-metric.db/card-table-and-database-id]] of the Card with `card-id`, read once for each `metadata-provider`."
  [metadata-provider :- ::lib.schema.metadata/metadata-provider
   card-id           :- ::lib.schema.id/card]
  ;; [[db-provider-for-query]] calls this only with a lib-metric metadata provider, which always has a cache.
  (lib/general-cached-value metadata-provider
                            [::card-table-and-database-id card-id]
                            #(lib-metric.db/card-table-and-database-id card-id)))

(defn- db-provider-for-query
  "When the metadata provider is a MetricContextMetadataProvider, return the
   database-specific provider for the query's source table. The DB provider can
   resolve column-by-ID lookups that the metric context provider cannot, which
   is required for FK / implicitly-joinable column resolution.

   For source-card queries (metrics based on models or saved questions), resolves
   the card's table_id and uses that to find the database provider. Native-SQL
   models have no underlying table (`:table_id` is nil), so in that case we fall
   back to the card's `:database_id` and look up the database provider directly."
  [mp query-with-mp]
  (when (satisfies? lib-metric.provider/MetricMetadataProvider mp)
    (or (when-let [table-id (lib.util/source-table-id query-with-mp)]
          (lib-metric.provider/database-provider-for-table mp table-id))
        (when-let [card-id (lib.util/source-card-id query-with-mp)]
          (when-let [{:keys [table_id database_id]}
                     (card-table-and-database-id mp card-id)]
            (or (when table_id
                  (lib-metric.provider/database-provider-for-table mp table_id))
                (when database_id
                  (lib-metric.provider/database-provider-for-database mp database_id))))))))

(defn- group-type->type
  "Convert a column group's group-type to a dimension group type string."
  [group-type]
  (case group-type
    :group-type/main "main"
    (:group-type/join.explicit :group-type/join.implicit) "connection"))

(defn- group-id
  "Id for a column group, derived from the group's identity rather than generated.

   The id is persisted on every dimension that belongs to the group and is one of the keys
   `metabase.lib-metric.dimension/dimensions-changed?` compares, so a freshly generated id would
   make every sync look like a change and rewrite the row — including on the read paths that sync
   first."
  ^String [type-str display-name]
  (str (UUID/nameUUIDFromBytes (.getBytes (str type-str "/" display-name) "UTF-8"))))

(defn compute-dimension-pairs
  "Compute dimension/mapping pairs from visible columns.
   Only includes actual database fields, not expressions.
   Dimensions are annotated with their source group (main table vs connected tables).
   Columns are enriched with `:has-field-values` from the database.

   `owner-key` is an opaque salt identifying the entity these dimensions belong to; see [[dimension-id]], which
   derives each dimension's id from it. It only has to be stable for the entity's lifetime on this instance, and
   callers that discard the ids (comparing targets only) may pass anything.

   With `:include-implicitly-joinable?` false in `options`, the columns reachable through a foreign key are left out,
   and the tables they belong to are not read."
  ([metadata-providerable owner-key query]
   (compute-dimension-pairs metadata-providerable owner-key query nil))
  ([metadata-providerable owner-key query {:keys [include-implicitly-joinable?]
                                           :or   {include-implicitly-joinable? true}}]
   (let [mp            (lib/->metadata-provider metadata-providerable)
         query-with-mp (lib/query mp query)
         db-mp         (db-provider-for-query mp query-with-mp)
         vc-query      (if db-mp (lib/query db-mp query) query-with-mp)
         columns       (enrich-columns-with-has-field-values
                        mp
                        (lib/visible-columns
                         vc-query
                         -1
                         {:include-implicitly-joinable?
                          (boolean (and include-implicitly-joinable? db-mp))

                          :include-implicitly-joinable-for-source-card?
                          false}))
         col-groups    (lib/group-columns columns)]
     (into []
           (mapcat
            (fn [col-group]
              (let [group-info  (lib/display-info vc-query -1 col-group)
                    group-type  (cond
                                  (:is-main-group group-info)          :group-type/main
                                  (:is-from-join group-info)           :group-type/join.explicit
                                  (:is-implicitly-joinable group-info) :group-type/join.implicit
                                  :else                                :group-type/main)
                    group-kind  (group-type->type group-type)
                    group-name  (or (:display-name group-info) "Unknown")
                    group-desc  {:id           (group-id group-kind group-name)
                                 :type         group-kind
                                 :display-name group-name}
                    group-cols  (lib/columns-group-columns col-group)]
                (->> group-cols
                     (remove #(= :source/expressions (:lib/source %)))
                     (perf/mapv #(column->computed-pair owner-key % group-desc))))))
           col-groups))))

(mr/def ::dimension-list
  "A dimension list: the dimensions, and the mapping of each to a column."
  [:map
   [:dimensions         [:sequential ::lib-metric.schema/persisted-dimension]]
   [:dimension-mappings [:sequential ::lib-metric.schema/dimension-mapping]]])

(mu/defn default-dimensions :- [:maybe ::dimension-list]
  "The default dimension list of `metric`: the list of a metric that stores none, computed with
   `metadata-providerable`. It holds the columns of the metric's own table and of the joins in its query, and marks no
   default dimension. It never holds a column reachable through a foreign key; a user can add one, which stores the
   list. Returns nil when the metric has no query to compute the list from.

   Reading a metric does not store this list; it is computed each time it is needed.

   The id of each dimension is derived from the metric's `:entity-id` and the column, so every computation on one
   instance gives the same ids (see [[dimension-id]])."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   metric                :- ::lib.schema.metadata/metric]
  (when-let [query (lib-metric.dimension/dimensionable-query metric)]
    (let [computed-pairs (compute-dimension-pairs metadata-providerable (:entity-id metric) query
                                                  {:include-implicitly-joinable? false})
          {:keys [dimensions dimension-mappings]}
          (lib-metric.dimension/reconcile-dimensions-and-mappings computed-pairs nil nil)]
      {:dimensions         (lib-metric.dimension/extract-persisted-dimensions dimensions)
       :dimension-mappings dimension-mappings})))
