(ns metabase.lib-metric.dimension.jvm
  "JVM-only dimension computation. Moved from `dimension.cljc` so that
   `compute-dimension-pairs` can enrich columns with `:has-field-values`
   via a direct database lookup, which is only available on the JVM."
  (:require
   [medley.core :as m]
   [metabase.lib-metric.db :as lib-metric.db]
   [metabase.lib-metric.dimension :as lib-metric.dimension]
   [metabase.lib-metric.dimension.curated :as lib-metric.dimension.curated]
   [metabase.lib-metric.metadata.provider :as lib-metric.provider]
   [metabase.lib-metric.schema :as lib-metric.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata.protocols :as lib.metadata.protocols]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.util :as lib.util]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.performance :as perf])
  (:import (java.util UUID)))

(set! *warn-on-reflection* true)

(mr/def ::has-field-values-by-field-id
  "The `:has-field-values` of Fields by id, nil for a Field that is gone."
  [:map-of ::lib.schema.id/field [:maybe ::lib.schema.metadata/column.has-field-values]])

(mu/defn- has-field-values-by-field-id :- ::has-field-values-by-field-id
  "The `:has-field-values` of the Fields with `field-ids`, by id, read from the app DB."
  [field-ids :- [:set ::lib.schema.id/field]]
  ;; Only the columns that [[lib/infer-has-field-values]] reads are selected: one provider reads the Fields of
  ;; every table that its metrics are on.
  (into {}
        (map (fn [field]
               [(:id field)
                (lib/infer-has-field-values {:has-field-values (:has_field_values field)
                                             :base-type        (:base_type field)
                                             :effective-type   (:effective_type field)})]))
        (lib-metric.db/field-search-columns field-ids)))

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
  "Build a legacy dimension-mapping `:field` ref using the column's integer ID rather than its name.
   Source-card columns have integer `:id` but `lib/ref` produces name-based refs without inherited stage options;
   legacy dimension mappings need integer field IDs, `:source-field`, and inherited bucketing/binning to match
   pre-v64 stored mappings and exports."
  [column]
  (let [ref (cond-> (lib/ref column)
              (:inherited-temporal-unit column)
              (lib/update-options assoc :inherited-temporal-unit (:inherited-temporal-unit column))

              (:lib/original-binning column)
              (lib/update-options assoc :lib/original-binning (:lib/original-binning column)))]
    (if (and (pos-int? (:id column))
             (not (pos-int? (nth ref 2 nil))))
      (cond-> (assoc ref 2 (:id column))
        (:lib/original-fk-field-id column)
        (assoc-in [1 :source-field] (:lib/original-fk-field-id column)))
      ref)))

(mu/defn- dimension-id-seed :- :string
  "The part of the seed of a [[dimension-id]] that the column gives, whatever entity the dimension belongs to."
  [column-name :- :string
   target      :- ::lib-metric.schema/dimension-mapping.target]
  ;; The seed of an id is the text of `[owner-key column-name key]`: this is that text after the owner key.
  (str " " (pr-str column-name) " " (pr-str (lib-metric.dimension/field-ref->key target)) "]"))

(mu/defn- owner-dimension-id :- ::lib-metric.schema/dimension-id
  "The [[dimension-id]] of the dimension of the entity with `owner-key` for the column with `seed`, its
   [[dimension-id-seed]]."
  [owner-key :- [:maybe :string]
   seed      :- :string]
  (-> (str "[" (pr-str owner-key) seed)
      (.getBytes "UTF-8")
      UUID/nameUUIDFromBytes
      str))

(defn- dimension-id
  "Id for a computed dimension, derived from the entity it belongs to and the column it maps to rather than
   generated.

   A metric with no curated dimension list has its default list computed every time it is read (see
   [[default-dimensions]]), and nothing is stored, so a generated id would hand the same metric a different dimension
   set on every read. Anything that stored one of those ids, such as an exploration, would be pointing at nothing by
   the next read. The first edit of such a metric stores these ids in its curated list.

   `owner-key` scopes the id to its entity, so two metrics over the same column do not collide. That matters
   because ids are resolved entity-wide (`dimensions-for-table`) and instance-wide
   ([[metabase.lib-metric.dimension/dimension]]), not only against their own entity's `dimension_mappings`.

   Contrast [[group-id]], which is deliberately NOT scoped: a column group is the same group wherever it appears.

   `column-name` is in the seed because the target alone does not identify a column. [[field-id-ref]] rewrites a
   source-card column's ref to use the column's integer *field* id, and a model that joins one table twice — a
   self-join, or two joins to the same table — surfaces each of that table's fields twice with the same field id.
   The join alias that tells the two copies apart lives inside the *model's* query, not in the outer query's refs,
   so both targets reduce to the same [[metabase.lib-metric.dimension/field-ref->key]]. Without the name they
   would share an id, and since dimensions resolve by id, editing one would rewrite its twin. The deduplicated
   column name (`PRICE` vs `PRICE_2`) is what survives to tell them apart.

   This is a stable local seed, not a portable identity — `owner-key` and the target's field ids are both
   instance-local, so two instances derive different ids for the same logical dimension of a default list. Nothing
   depends on them agreeing: a curated list holds its ids, and is exported and imported with them."
  ^String [owner-key column-name target]
  (owner-dimension-id owner-key (dimension-id-seed column-name target)))

(defn- column->computed-pair
  "Convert a column to a dimension/mapping pair. The dimension id is derived from `owner-key` and the mapping
   target.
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

   The id is on every dimension that belongs to the group, and the dimensions are computed on each read, so a freshly
   generated id would differ from one read to the next."
  ^String [type-str display-name]
  (str (UUID/nameUUIDFromBytes (.getBytes (str type-str "/" display-name) "UTF-8"))))

(mr/def ::fk
  "A foreign key column among the own columns of a metric's query, the way a column key names it: the name of the
  column, and the alias of the join it sits in, nil for a column of the query's source."
  [:tuple :string [:maybe :string]])

(mr/def ::compute-dimension-pairs.options
  "The options of [[compute-dimension-pairs]], which choose the columns that get a pair."
  [:map
   [:include-implicitly-joinable? {:optional true} :boolean]
   [:column-keys                  {:optional true} [:maybe [:set ::lib-metric.schema/column-key]]]])

(mu/defn- own-column-fk :- ::fk
  "The `::fk` that names `column`, one of the own columns of a metric's query."
  [column :- ::lib.schema.metadata/column]
  [(or (:lib/source-column-alias column) (:name column)) (lib/current-join-alias column)])

(mu/defn- column-key :- ::lib-metric.schema/column-key
  "The column key of `column`, a visible column of a metric's query. `fk-name` gives the name of a foreign key column
  among the query's own columns from its Field id and the alias of its join."
  [fk-name :- [:map-of [:tuple ::lib.schema.id/field [:maybe :string]] :string]
   column  :- ::lib.schema.metadata/column]
  (let [column-name (or (:lib/source-column-alias column) (:name column))]
    (if (= :source/implicitly-joinable (:lib/source column))
      (let [{:keys [fk-field-id fk-join-alias]} column]
        (m/assoc-some {:column column-name
                       ;; A column of a Card is known by its alias in the Card, which Lib records on the columns
                       ;; reached through it: two of a Card's columns can be the same Field.
                       :fk     (or (:fk-field-name column)
                                   (get fk-name [fk-field-id fk-join-alias])
                                   (throw (ex-info "No foreign key column for an implicitly joinable column"
                                                   {:column column-name, :fk-field-id fk-field-id})))}
                      :join-alias fk-join-alias))
      (m/assoc-some {:column column-name} :join-alias (lib/current-join-alias column)))))

(mu/defn- column-pairs :- [:sequential ::lib-metric.schema/computed-pair]
  "[[compute-dimension-pairs]] of `query` with `options`, computed from the columns of the query."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   owner-key             :- [:maybe :string]
   query                 :- ::lib.schema/query
   {:keys [include-implicitly-joinable? column-keys]
    :or   {include-implicitly-joinable? true}} :- [:maybe ::compute-dimension-pairs.options]]
  (let [mp            (lib/->metadata-provider metadata-providerable)
        query-with-mp (lib/query mp query)
        db-mp         (db-provider-for-query mp query-with-mp)
        vc-query      (if db-mp (lib/query db-mp query) query-with-mp)
        own-columns   (lib/visible-columns
                       vc-query
                       -1
                       {:include-implicitly-joinable?                 false
                        :include-implicitly-joinable-for-source-card? false})
        fks           (when column-keys
                        (into #{} (keep (fn [{:keys [fk join-alias]}] (when fk [fk join-alias]))) column-keys))
        ;; [[lib/visible-columns]] finds the implicitly joinable columns the same way, through every foreign key.
        fk-columns    (when (and include-implicitly-joinable? db-mp (not (and fks (perf/empty? fks))))
                        (lib/implicitly-joinable-columns vc-query -1 own-columns
                                                         (when fks #(contains? fks (own-column-fk %)))))
        fk-name       (into {}
                            (keep (fn [column]
                                    (when (pos-int? (:id column))
                                      [[(:id column) (lib/current-join-alias column)]
                                       (first (own-column-fk column))])))
                            own-columns)
        named?        (if column-keys
                        #(contains? column-keys (column-key fk-name %))
                        any?)
        columns       (enrich-columns-with-has-field-values
                       mp (into [] (filter named?) (concat own-columns fk-columns)))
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
                    (perf/mapv #(assoc (column->computed-pair owner-key % group-desc)
                                       :column-key (column-key fk-name %)))))))
          col-groups)))

(mu/defn- table-of-own-columns :- [:maybe ::lib.schema.id/table]
  "The id of the source table of `query` when the query has one stage, on a table, with no join and no expression,
   so that its own columns are the columns of that table whatever it aggregates, breaks out by or filters.
   Otherwise nil."
  [query :- ::lib.schema/query]
  (when (and (= 1 (lib/stage-count query))
             (perf/empty? (lib/joins query 0))
             (perf/empty? (lib/expressions query 0)))
    (lib.util/source-table-id query)))

(mr/def ::table-pair
  "A computed pair of a column of a table for no entity in particular, with the [[dimension-id-seed]] that gives an
   entity its id for the pair's dimension."
  [:map
   [:pair    ::lib-metric.schema/computed-pair]
   [:id-seed :string]])

(mu/defn- table-pairs :- [:sequential ::table-pair]
  "The `::table-pair`s of the own columns of `query`, whose [[table-of-own-columns]] is the table with `table-id`,
   computed once for `metadata-provider` and that table."
  [metadata-provider :- ::lib.schema.metadata/metadata-provider
   table-id          :- ::lib.schema.id/table
   query             :- ::lib.schema/query]
  (lib/general-cached-value
   metadata-provider
   [::table-pairs table-id]
   #(perf/mapv (fn [{:keys [dimension mapping] :as pair}]
                 {:pair pair, :id-seed (dimension-id-seed (:name dimension) (:target mapping))})
               (column-pairs metadata-provider nil query {:include-implicitly-joinable? false}))))

(mu/defn- own-table-pairs :- [:sequential ::lib-metric.schema/computed-pair]
  "The computed pairs of the columns of the table with `table-id`, for the entity with `owner-key` whose `query` has
   that table as its [[table-of-own-columns]]. They are the pairs that [[column-pairs]] computes without the columns
   reachable through a foreign key."
  [metadata-provider :- ::lib.schema.metadata/metadata-provider
   owner-key         :- [:maybe :string]
   table-id          :- ::lib.schema.id/table
   query             :- ::lib.schema/query]
  ;; One provider computes the default lists of many metrics, and those on one table have the same columns: all of
  ;; a pair but the ids of its dimension and of its reference is the same for each of them.
  (perf/mapv (fn [{:keys [pair id-seed]}]
               (-> pair
                   (update :dimension assoc :id (owner-dimension-id owner-key id-seed))
                   ;; Each computed reference has an id of its own, as [[lib/ref]] gives it.
                   (update-in [:mapping :target] lib/fresh-uuids)))
             (table-pairs metadata-provider table-id query)))

(mu/defn compute-dimension-pairs :- [:sequential ::lib-metric.schema/computed-pair]
  "Compute dimension/mapping pairs from visible columns.
   Only includes actual database fields, not expressions.
   Dimensions are annotated with their source group (main table vs connected tables).
   Columns are enriched with `:has-field-values` from the database.
   Each pair has the `:column-key` that names its column in a curated dimension list.

   `owner-key` is an opaque salt identifying the entity these dimensions belong to; see [[dimension-id]], which
   derives each dimension's id from it. It only has to be stable for the entity's lifetime on this instance, and
   callers that discard the ids (comparing targets only) may pass anything.

   `options` chooses the columns:

   - with `:include-implicitly-joinable?` false, none reachable through a foreign key, and no table behind a foreign
     key is read;
   - with `:column-keys`, a set of column keys, only the columns with one of these keys. Only the tables behind the
     foreign keys that these keys name are read."
  ([metadata-providerable :- ::lib.schema.metadata/metadata-providerable
    owner-key             :- [:maybe :string]
    query                 :- ::lib.schema/query]
   (compute-dimension-pairs metadata-providerable owner-key query nil))
  ([metadata-providerable :- ::lib.schema.metadata/metadata-providerable
    owner-key             :- [:maybe :string]
    query                 :- ::lib.schema/query
    {:keys [include-implicitly-joinable? column-keys] :as options} :- [:maybe ::compute-dimension-pairs.options]]
   (let [mp       (lib/->metadata-provider metadata-providerable)
         table-id (when (and (false? include-implicitly-joinable?)
                             (nil? column-keys)
                             (lib.metadata.protocols/cached-metadata-provider-with-cache? mp))
                    (table-of-own-columns query))]
     (if table-id
       (own-table-pairs mp owner-key table-id query)
       (column-pairs mp owner-key query options)))))

(mr/def ::metric
  "What the dimension list of a metric is computed from: the parts of `:metabase.lib.schema.metadata/metric` that the
  functions below read. A metric that is not in the app DB yet, as during an import, has no more than these."
  [:map
   [:lib/type           [:= :metadata/metric]]
   [:entity-id          {:optional true} [:maybe ms/NanoIdString]]
   [:dataset-query      {:optional true} [:maybe [:ref ::lib.schema.metadata/card.query]]]
   [:curated-dimensions {:optional true} [:maybe ::lib-metric.schema/curated-dimensions]]])

(mu/defn- metric-pairs :- [:sequential ::lib-metric.dimension.curated/keyed-pair]
  "[[compute-dimension-pairs]] for the query of `metric` with `options`, or no pairs when it has no query."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   metric                :- ::metric
   options               :- ::compute-dimension-pairs.options]
  (if-let [query (lib-metric.dimension/dimensionable-query metric)]
    (compute-dimension-pairs metadata-providerable (:entity-id metric) query options)
    []))

(mu/defn default-curated-dimensions :- [:maybe ::lib-metric.schema/curated-dimensions]
  "The default dimension list of `metric` as a curated list, computed with `metadata-providerable`: an entry for each
   column of the metric's own table and of the joins in its query. It is what the first edit of a metric with no
   curated list starts from. Returns nil when the metric has no query to compute the list from.

   The id of each dimension is derived from the metric's `:entity-id` and the column, so every computation on one
   instance gives the same ids (see [[dimension-id]])."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   metric                :- ::metric]
  (when (lib-metric.dimension/dimensionable-query metric)
    (perf/mapv lib-metric.dimension.curated/pair->curated-dimension
               (metric-pairs metadata-providerable metric {:include-implicitly-joinable? false}))))

(mu/defn default-dimensions :- [:maybe ::lib-metric.dimension.curated/dimension-list]
  "The default dimension list of `metric`: the list of a metric with no curated list, computed with
   `metadata-providerable`. It holds the columns of the metric's own table and of the joins in its query, and marks no
   default dimension. It never holds a column reachable through a foreign key; a user can add one, which stores the
   list. Returns nil when the metric has no query to compute the list from.

   Reading a metric does not store this list; it is computed each time it is needed. It is the list that
   [[default-curated-dimensions]] resolves to."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   metric                :- ::metric]
  (when (lib-metric.dimension/dimensionable-query metric)
    (let [pairs (metric-pairs metadata-providerable metric {:include-implicitly-joinable? false})]
      (lib-metric.dimension.curated/resolve-curated-dimensions
       (perf/mapv lib-metric.dimension.curated/pair->curated-dimension pairs)
       pairs))))

(mu/defn curated-dimension-list :- ::lib-metric.dimension.curated/dimension-list
  "The dimension list that `curated-dimensions` of `metric` resolve to, computed with `metadata-providerable`: one
   dimension for each entry, in order, with the properties of its column and a mapping to it, or orphaned when its
   column is gone.

   Only the columns that the entries name get a pair, and only the tables behind the foreign keys that they name are
   read."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   metric                :- ::metric
   curated-dimensions    :- ::lib-metric.schema/curated-dimensions]
  (lib-metric.dimension.curated/resolve-curated-dimensions
   curated-dimensions
   (metric-pairs metadata-providerable metric
                 {:column-keys (into #{}
                                     (map lib-metric.dimension.curated/curated-dimension-key)
                                     curated-dimensions)})))

(mu/defn earlier-format-curated-dimensions :- ::lib-metric.schema/curated-dimensions
  "The curated dimension list for `dimensions` and `mappings`, a dimension list of `metric` in the earlier format, as
   an export made before curated dimensions holds it: the same dimensions, in the same order and with the same ids,
   each keyed by the column of `metric`'s query that its mapping targets (see
   [[metabase.lib-metric.dimension.curated/stored-dimensions->curated-dimensions]])."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   metric                :- ::metric
   dimensions            :- [:sequential ::lib-metric.schema/persisted-dimension]
   mappings              :- [:maybe [:sequential ::lib-metric.schema/dimension-mapping]]]
  (let [fk-target?    (fn [{[_tag {:keys [source-field]}] :target}]
                        (some? source-field))
        pairs         (metric-pairs metadata-providerable metric
                                    {:include-implicitly-joinable? (boolean (perf/some fk-target? mappings))})
        ;; With no columns to match the targets against, the names of their Fields are all that names the columns.
        field-ids     (when (perf/empty? pairs)
                        (into #{}
                              (comp (mapcat (fn [{[_tag {:keys [source-field]} id-or-name] :target}]
                                              [source-field id-or-name]))
                                    (filter pos-int?))
                              mappings))
        field-name    (if (seq field-ids)
                        (lib-metric.db/field-names field-ids)
                        {})]
    (lib-metric.dimension.curated/stored-dimensions->curated-dimensions dimensions mappings pairs field-name)))

(mu/defn metric-dimensions :- [:maybe [:merge
                                       ::lib-metric.dimension.curated/dimension-list
                                       [:map
                                        [:curated-dimensions [:maybe ::lib-metric.schema/curated-dimensions]]]]]
  "The dimension list of `metric` as its readers see it, computed with `metadata-providerable`, with the curated list
   it comes from:

   - a metric with a curated list has that list resolved against the columns of its query (see
     [[curated-dimension-list]]);
   - any other metric has its default list (see [[default-dimensions]]), and nil `:curated-dimensions`.

   Returns nil for a metric with no curated list and no query."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   metric                :- ::metric]
  (cond
    (some? (:curated-dimensions metric))
    (assoc (curated-dimension-list metadata-providerable metric (:curated-dimensions metric))
           :curated-dimensions (:curated-dimensions metric))

    :else
    (some-> (default-dimensions metadata-providerable metric)
            (assoc :curated-dimensions nil))))

(mu/defn measure-dimensions :- [:maybe ::lib-metric.dimension.curated/dimension-list]
  "The dimension list of `measure`, computed with `metadata-providerable`: a dimension for every column its query can
   reach, those reachable through a foreign key included. Returns nil when the measure has no query to compute the list
   from.

   A measure stores no dimension list. The id of each dimension is derived from the measure's `:id` and the column, so
   every computation on one instance gives the same ids (see [[dimension-id]]). The measure has no `:entity-id` in its
   metadata, and the ids need not agree across instances."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   measure               :- ::lib.schema.metadata/measure]
  (when-let [query (lib-metric.dimension/dimensionable-query measure)]
    (let [pairs (compute-dimension-pairs metadata-providerable (str "measure/" (:id measure)) query)]
      {:dimensions         (perf/mapv #(assoc (:dimension %) :status :status/active) pairs)
       :dimension-mappings (perf/mapv (fn [{:keys [dimension mapping]}]
                                        (assoc mapping :dimension-id (:id dimension)))
                                      pairs)})))

(mu/defn default-dimension :- [:maybe ::lib-metric.schema/metadata-dimension]
  "The default dimension of the metric with `metric-id`, with its mapping under `:dimension-mapping`, computed with
   `metadata-providerable`. Returns nil when the metric marks no default dimension, or when the column of the one it
   marks is gone.

   Only a curated list marks a default dimension, so nothing is computed for a metric with no curated list."
  [metadata-providerable :- ::lib.schema.metadata/metadata-providerable
   metric-id             :- ::lib.schema.id/card]
  (when-let [metric (first (lib-metric.db/metrics {:lib/type :metadata/metric, :id #{metric-id}}))]
    (when (perf/some :default (:curated-dimensions metric))
      (let [{:keys [dimensions dimension-mappings]} (metric-dimensions metadata-providerable metric)]
        (when-let [dimension (m/find-first #(and (:default %) (= :status/active (:status %))) dimensions)]
          (when-let [mapping (m/find-first #(= (:id dimension) (:dimension-id %)) dimension-mappings)]
            (assoc dimension
                   :lib/type          :metadata/dimension
                   :source-type       :metric
                   :source-id         metric-id
                   :dimension-mapping mapping)))))))
