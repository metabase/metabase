(ns metabase.lib-metric.dimension.jvm
  "JVM-only dimension computation, which reads the `has_field_values` of Fields and resolves a metric's source card
  and database through the app DB."
  (:require
   [metabase.lib-be.core :as lib-be]
   [metabase.lib-metric.db :as lib-metric.db]
   [metabase.lib-metric.dimension :as lib-metric.dimension]
   [metabase.lib-metric.metadata.provider :as lib-metric.provider]
   [metabase.lib-metric.projection :as lib-metric.projection]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.util :as lib.util]
   [metabase.util.log :as log]
   [metabase.util.performance :as perf])
  (:import (java.util UUID)))

(set! *warn-on-reflection* true)

(defn- field-has-field-values
  "The `:has-field-values` of the Fields with `field-ids`, by id, read once per Field and kept in the cache of
  `metadata-provider`."
  [metadata-provider field-ids]
  (let [k       ::field-has-field-values
        cached  (lib.metadata.protocols/cached-value metadata-provider k {})
        missing (into #{} (remove #(contains? cached %)) field-ids)]
    (if (perf/empty? missing)
      cached
      (let [fetched (into (zipmap missing (repeat nil))
                          (map (fn [field]
                                 [(:id field)
                                  (lib/infer-has-field-values (lib-be/instance->metadata field :metadata/column))]))
                          (lib-metric.db/fields missing))
            id->hfv (merge cached fetched)]
        (lib.metadata.protocols/cache-value! metadata-provider k id->hfv)
        id->hfv))))

(defn enrich-columns-with-has-field-values
  "`cols` with the `:has-field-values` of their Fields, read with `metadata-provider`."
  [metadata-provider cols]
  (let [id->hfv (field-has-field-values metadata-provider (into #{} (keep #(when (pos-int? (:id %)) (:id %))) cols))]
    (perf/mapv #(if-let [hfv (get id->hfv (:id %))] (assoc % :has-field-values hfv) %) cols)))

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

   A metric with no stored dimensions computes them wherever they are read and saves them only on its first edit,
   so a generated id would hand the same metric a different dimension set on every read, and anything that stored
   one of those ids would be pointing at nothing by the next one.

   `owner-key` scopes the id to its entity, so two metrics over the same column do not collide. That matters
   because ids are resolved entity-wide (`dimensions-for-table`) and instance-wide
   ([[metabase.lib-metric.dimension/dimension]]), not only against their own entity's `dimension_mappings`, and
   because a dimension edit stores these ids with the edit.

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
                     (lib-metric.db/card-table-and-database-id card-id)]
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
  "Id for a column group, derived from the group's identity, so that computing the same group twice gives the same id."
  ^String [type-str display-name]
  (str (UUID/nameUUIDFromBytes (.getBytes (str type-str "/" display-name) "UTF-8"))))

(defn compute-dimension-pairs
  "Compute dimension/mapping pairs from visible columns.
   Only includes actual database fields, not expressions.
   Dimensions are annotated with their source group (main table vs connected tables).
   Columns are enriched with `:has-field-values` from the database.

   `owner-key` is an opaque salt identifying the entity these dimensions belong to; see [[dimension-id]], which
   derives each dimension's id from it. It only has to be stable for the entity's lifetime on this instance, and
   callers that discard the ids (comparing targets only) may pass anything."
  [metadata-providerable owner-key query]
  (let [mp            (lib/->metadata-provider metadata-providerable)
        query-with-mp (lib/query mp query)
        db-mp         (db-provider-for-query mp query-with-mp)
        vc-query      (if db-mp (lib/query db-mp query) query-with-mp)
        columns       (cond-> (lib/visible-columns
                               vc-query
                               -1
                               {:include-implicitly-joinable?                 (boolean db-mp)
                                :include-implicitly-joinable-for-source-card? false})
                        true (->> (enrich-columns-with-has-field-values mp)))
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
          col-groups)))

(defn- dimension-owner-key
  "The salt that scopes the computed dimension ids of `entity` to it: a metric's `:entity-id`, which survives an
  export/import round trip, and a measure's local id, since its closed metadata schema has no `:entity-id`."
  [entity]
  (case (:lib/type entity)
    :metadata/measure (str "measure/" (:id entity))
    (:entity-id entity)))

(defn entity-dimension-pairs
  "The computed dimension pairs of `entity`, a metric or measure, from the columns of its query with
  `metadata-provider`, or `[]` without a dimensionable query, kept in the cache of `metadata-provider`."
  [metadata-provider entity]
  (let [k [::dimension-pairs (:lib/type entity) (:id entity)]]
    (or (lib.metadata.protocols/cached-value metadata-provider k nil)
        (let [pairs (if-let [query (lib-metric.dimension/dimensionable-query entity)]
                      (compute-dimension-pairs metadata-provider (dimension-owner-key entity) query)
                      [])]
          (lib.metadata.protocols/cache-value! metadata-provider k pairs)
          pairs))))

(defn- assoc-breakout-default
  "`dimensions` with the one mapped to the column of the first breakout of `query` that has one marked as the default,
  with the breakout's temporal unit when its type takes it, as metrics defined by a breakout had their default."
  [dimensions dimension-mappings query]
  (let [key->dimension-id (into {}
                                (map (juxt #(lib-metric.dimension/field-ref->key (:target %)) :dimension-id))
                                dimension-mappings)
        [dimension-id breakout] (perf/some (fn [breakout]
                                             (when-let [id (-> breakout
                                                               (lib/with-temporal-bucket nil)
                                                               (lib/with-binning nil)
                                                               lib-metric.dimension/field-ref->key
                                                               key->dimension-id)]
                                               [id breakout]))
                                           (lib/breakouts query))]
    (if-not dimension-id
      dimensions
      (let [effective-type (:effective-type (perf/some #(when (= dimension-id (:id %)) %) dimensions))
            unit           (lib/raw-temporal-bucket breakout)
            dimensions     (lib-metric.dimension/set-default-dimension dimensions dimension-id)]
        (if (lib-metric.projection/valid-temporal-unit-for-type? effective-type unit)
          (:dimensions (lib-metric.dimension/update-dimension dimensions dimension-mappings dimension-id
                                                              {:default-temporal-unit unit}))
          dimensions)))))

(defn entity-dimensions
  "The `{:dimensions :dimension-mappings}` of `entity`, a metric or measure, reconciled with the columns of its query
  computed with `metadata-provider`: a measure's with every column, a metric's stored ones with their `:status`
  refreshed, or else its own-table and explicit-join seed with the default of its first breakout."
  [metadata-provider entity]
  (let [pairs    (entity-dimension-pairs metadata-provider entity)
        dims     (lib-metric.dimension/get-persisted-dimensions entity)
        mappings (lib-metric.dimension/get-persisted-dimension-mappings entity)]
    (cond
      (= :metadata/measure (:lib/type entity))
      (update (lib-metric.dimension/reconcile-dimensions-and-mappings pairs dims mappings)
              :dimensions lib-metric.dimension/extract-persisted-dimensions)

      (some? dims)
      (update (lib-metric.dimension/reconcile-existing-dimensions pairs dims mappings)
              :dimensions lib-metric.dimension/extract-persisted-dimensions)

      :else
      (let [{:keys [dimensions dimension-mappings] :as seed} (lib-metric.dimension/seed-dimensions pairs)
            query (lib-metric.dimension/dimensionable-query entity)]
        (cond-> seed
          query (assoc :dimensions (assoc-breakout-default dimensions dimension-mappings
                                                           (lib/query metadata-provider query))))))))

(defn assoc-entity-dimensions
  "`entities`, metrics or measures, with the `:dimensions` and `:dimension-mappings` of those with a dimensionable query
  computed with `metadata-provider`, logging and leaving unchanged those whose computation fails."
  [metadata-provider entities]
  (perf/mapv (fn [entity]
               (if-not (lib-metric.dimension/dimensionable-query entity)
                 entity
                 (try
                   (merge entity (entity-dimensions metadata-provider entity))
                   (catch Exception e
                     (log/warnf "Failed to compute dimensions for %s %d: %s"
                                (name (:lib/type entity)) (:id entity) (ex-message e))
                     entity))))
             entities))
