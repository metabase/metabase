(ns metabase.sync.analyze.internals
  "Stage 1B zero-data-scan warehouse catalog internals collection.

  Queries precomputed optimizer statistics, native enum literals, column defaults, 30-day catalog usage and query
  digests, native table lineage, governance tags, dynamic masking policies, and row-level security policies through
  [[metabase.driver/describe-column-stats]], [[metabase.driver/describe-usage-and-lineage]], and
  [[metabase.driver/describe-governance]]. Every system-catalog query degrades gracefully on restricted permissions or
  missing views without failing sync or analysis."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.db :as sync.db]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.util :as sync-util]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(defn- json-safe-value
  "Convert a raw optimizer statistic value into a JSON-encodable scalar or vector."
  [v]
  (cond
    (nil? v)        nil
    (boolean? v)    v
    (string? v)     v
    (integer? v)    (long v)
    (float? v)      (let [d (double v)]
                      (when (Double/isFinite d) d))
    (decimal? v)    (let [d (double v)]
                      (if (Double/isFinite d) d (str v)))
    (number? v)     (let [d (double v)]
                      (when (Double/isFinite d) d))
    (sequential? v) (mapv json-safe-value v)
    :else           (str v)))

(defn- normalize-iso-timestamp
  [v]
  (cond
    (nil? v)    nil
    (string? v) (when-not (str/blank? v) (str/trim v))
    :else       (some-> (driver.s/->offset-datetime v) str)))

(defn- canonical-column-stats
  [{:keys [null-fraction distinct-count-estimate most-common-values min-value max-value histogram-bounds
           native-enum-values default-expression compressed-bytes uncompressed-bytes check-definitions]}]
  (let [mcvs (when (seq most-common-values)
               (->> most-common-values
                    (keep (fn [{:keys [value frequency]}]
                            (when-let [freq (json-safe-value frequency)]
                              {:value     (json-safe-value value)
                               :frequency (double freq)})))
                    vec
                    not-empty))
        hbs  (when (seq histogram-bounds)
               (->> (take 200 histogram-bounds)
                    (mapv json-safe-value)
                    not-empty))
        enums (when (seq native-enum-values)
                (vec native-enum-values))
        chks  (when (seq check-definitions)
                (vec (distinct check-definitions)))
        nf    (json-safe-value null-fraction)
        ndv   (json-safe-value distinct-count-estimate)
        minv  (json-safe-value min-value)
        maxv  (json-safe-value max-value)]
    (not-empty
     (cond-> {}
       (some? nf)                         (assoc :null_fraction (double nf))
       (some? ndv)                        (assoc :distinct_count_estimate (double ndv))
       (seq mcvs)                         (assoc :most_common_values mcvs)
       (some? minv)                       (assoc :min_value minv)
       (some? maxv)                       (assoc :max_value maxv)
       (seq hbs)                          (assoc :histogram_bounds hbs)
       (seq enums)                        (assoc :native_enum_values enums)
       (not (str/blank? default-expression)) (assoc :default_expression (str/trim default-expression))
       (some? compressed-bytes)           (assoc :compressed_bytes (long compressed-bytes))
       (some? uncompressed-bytes)         (assoc :uncompressed_bytes (long uncompressed-bytes))
       (seq chks)                         (assoc :check_definitions chks)))))

(defn- merge-column-stats
  [a b]
  (merge-with (fn [v1 v2] (if (some? v2) v2 v1)) (or a {}) (or b {})))

(defn- canonical-usage
  [usage]
  (when (map? usage)
    (let [{:keys [external_read_count_30d distinct_query_users_30d last_queried_at last_updated_at
                  live_tuple_estimate last_analyzed_at observed_joins observed_filter_columns
                  observed_read_columns]} usage
          read-cols (when (seq observed_read_columns)
                      (into {}
                            (keep (fn [[k v]]
                                    (when (some? v)
                                      [(u/qualified-name k) (long v)])))
                            observed_read_columns))
          joins     (when (seq observed_joins)
                      (mapv (fn [{:keys [target_schema target_table local_columns target_columns query_count_30d]}]
                              (cond-> {:target_schema target_schema
                                       :target_table  target_table}
                                (seq local_columns)       (assoc :local_columns (vec local_columns))
                                (seq target_columns)      (assoc :target_columns (vec target_columns))
                                (some? query_count_30d)   (assoc :query_count_30d (long query_count_30d))))
                            observed_joins))]
      (not-empty
       (cond-> {}
         (some? external_read_count_30d)         (assoc :external_read_count_30d (long external_read_count_30d))
         (some? distinct_query_users_30d)        (assoc :distinct_query_users_30d (long distinct_query_users_30d))
         (normalize-iso-timestamp last_queried_at) (assoc :last_queried_at (normalize-iso-timestamp last_queried_at))
         (normalize-iso-timestamp last_updated_at) (assoc :last_updated_at (normalize-iso-timestamp last_updated_at))
         (some? live_tuple_estimate)             (assoc :live_tuple_estimate (long live_tuple_estimate))
         (normalize-iso-timestamp last_analyzed_at) (assoc :last_analyzed_at (normalize-iso-timestamp last_analyzed_at))
         (seq joins)                             (assoc :observed_joins joins)
         (seq observed_filter_columns)           (assoc :observed_filter_columns (vec (distinct observed_filter_columns)))
         (seq read-cols)                         (assoc :observed_read_columns read-cols))))))

(defn- canonical-lineage
  [lineage]
  (when (map? lineage)
    (let [up   (vec (distinct (remove str/blank? (:upstream_tables lineage))))
          down (vec (distinct (remove str/blank? (:downstream_tables lineage))))]
      (when (or (seq up) (seq down))
        {:upstream_tables   up
         :downstream_tables down}))))

(defn- merge-tags
  [tags-a tags-b]
  (vec (distinct (concat (or tags-a []) (or tags-b [])))))

(defn- canonical-table-governance
  [gov]
  (when (map? gov)
    (let [tags     (->> (:tags gov)
                        (keep (fn [{:keys [key value]}]
                                (when-not (str/blank? (str key))
                                  {:key (str key), :value (when (some? value) (str value))})))
                        distinct
                        vec)
          policies (vec (distinct (remove str/blank? (:policy_names gov))))
          has-rls  (if (some? (:has_row_access_policy gov))
                     (boolean (:has_row_access_policy gov))
                     (boolean (seq policies)))]
      (not-empty
       (cond-> {}
         (seq tags)                       (assoc :tags tags)
         (or has-rls
             (some? (:has_row_access_policy gov))) (assoc :has_row_access_policy has-rls)
         (seq policies)                   (assoc :policy_names policies))))))

(defn- merge-table-governance
  [a b]
  (if-not (and a b)
    (or b a)
    (let [tags     (merge-tags (:tags a) (:tags b))
          policies (vec (distinct (concat (:policy_names a) (:policy_names b))))
          has-rls  (boolean (or (:has_row_access_policy a) (:has_row_access_policy b) (seq policies)))]
      (cond-> {}
        (seq tags)     (assoc :tags tags)
        has-rls        (assoc :has_row_access_policy true)
        (seq policies) (assoc :policy_names policies)))))

(defn- canonical-column-governance
  [gov]
  (when (map? gov)
    (let [tags        (->> (:tags gov)
                           (keep (fn [{:keys [key value]}]
                                   (when-not (str/blank? (str key))
                                     {:key (str key), :value (when (some? value) (str value))})))
                           distinct
                           vec)
          ptags       (vec (distinct (remove str/blank? (:policy_tags gov))))
          policy-name (not-empty (some-> (:policy_name gov) str str/trim))
          mask-fn     (not-empty (some-> (:masking_function gov) str str/trim))
          masked?     (if (some? (:is_masked gov))
                        (boolean (:is_masked gov))
                        (boolean (or policy-name mask-fn (seq ptags))))]
      (not-empty
       (cond-> {}
         (seq tags)                  (assoc :tags tags)
         (or masked?
             (some? (:is_masked gov))) (assoc :is_masked masked?)
         policy-name                 (assoc :policy_name policy-name)
         mask-fn                     (assoc :masking_function mask-fn)
         (seq ptags)                 (assoc :policy_tags ptags))))))

(defn- merge-column-governance
  [a b]
  (if-not (and a b)
    (or b a)
    (let [tags        (merge-tags (:tags a) (:tags b))
          ptags       (vec (distinct (concat (:policy_tags a) (:policy_tags b))))
          policy-name (or (:policy_name b) (:policy_name a))
          mask-fn     (or (:masking_function b) (:masking_function a))
          masked?     (boolean (or (:is_masked a) (:is_masked b) policy-name mask-fn (seq ptags)))]
      (cond-> {}
        (seq tags)  (assoc :tags tags)
        masked?     (assoc :is_masked true)
        policy-name (assoc :policy_name policy-name)
        mask-fn     (assoc :masking_function mask-fn)
        (seq ptags) (assoc :policy_tags ptags)))))

(defn- safe-collector-call
  [capability-key label thunk]
  (try
    (or (thunk)
        {:capabilities {capability-key {:status "unsupported"}}})
    (catch Throwable e
      (log/warnf e "Stage 1B %s collector failed; recording unavailable capability: %s" label (ex-message e))
      {:capabilities {capability-key {:status "unavailable"
                                      :reason (or (not-empty (some-> (ex-message e) str/trim))
                                                  (.getSimpleName (class e)))}}})))

(defn- normalize-capabilities
  [& cap-maps]
  (into {}
        (map (fn [[k {:keys [status source_view reason]}]]
               [(u/qualified-name k)
                {:status      (or status "unavailable")
                 :source_view source_view
                 :reason      reason}]))
        (apply merge cap-maps)))

(mu/defn collect-internals-for-db!
  "Collect and persist Stage 1B zero-data-scan warehouse catalog internals (`:model/DatabaseInternals`,
  `:model/TableInternals`, and `:model/FieldInternals`) for `database`."
  [database :- ::lib.schema.metadata/database]
  (let [db-id         (:id database)
        driver        (driver.u/database->driver database)
        schema-names  (when (driver.u/supports? driver :schemas database)
                        (vec (sync-util/sync-schemas database)))
        active-tables (sync.db/active-tables-for-internals db-id)
        table-ids     (mapv :id active-tables)
        key->table-id (reduce (fn [m {:keys [id schema name]}]
                                (let [k [(some-> schema u/lower-case-en) (u/lower-case-en name)]]
                                  (cond-> m (not (contains? m k)) (assoc k id))))
                              {}
                              active-tables)
        field-id-map  (sync.db/active-top-level-field-ids-by-table-and-lower-name table-ids)
        all-field-ids (vec (distinct (vals field-id-map)))
        opts          (cond-> {}
                        (some? schema-names) (assoc :schema-names schema-names))
        stats-res     (safe-collector-call "column_stats" "describe-column-stats"
                                           #(fetch-metadata/column-stats-metadata database opts))
        usage-res     (safe-collector-call "usage_and_lineage" "describe-usage-and-lineage"
                                           #(fetch-metadata/usage-and-lineage-metadata database opts))
        gov-res       (safe-collector-call "governance" "describe-governance"
                                           #(fetch-metadata/governance-metadata database opts))
        capabilities  (normalize-capabilities (:capabilities stats-res)
                                              (:capabilities usage-res)
                                              (:capabilities gov-res))
        collected-at  (t/offset-date-time)
        resolve-tid   (fn [schema table-name]
                        (when-not (str/blank? table-name)
                          (get key->table-id [(some-> schema not-empty u/lower-case-en)
                                              (u/lower-case-en table-name)])))
        resolve-fid   (fn [schema table-name column-name]
                        (when-let [tid (resolve-tid schema table-name)]
                          (when-not (str/blank? column-name)
                            (get field-id-map [tid (u/lower-case-en column-name)]))))
        table-acc     (as-> {} acc
                        (reduce (fn [m {:keys [table-schema table-name table-stats]}]
                                  (if-let [tid (and (seq table-stats) (resolve-tid table-schema table-name))]
                                    (update-in m [tid :table_stats] merge table-stats)
                                    m))
                                acc
                                (:tables stats-res))
                        (reduce (fn [m {:keys [table-schema table-name usage lineage]}]
                                  (if-let [tid (resolve-tid table-schema table-name)]
                                    (let [cu (canonical-usage usage)
                                          cl (canonical-lineage lineage)]
                                      (cond-> m
                                        cu (update-in [tid :usage_metadata] merge cu)
                                        cl (update-in [tid :lineage_metadata] merge cl)))
                                    m))
                                acc
                                (:tables usage-res))
                        (reduce (fn [m {:keys [table-schema table-name governance]}]
                                  (if-let [tid (resolve-tid table-schema table-name)]
                                    (if-let [cg (canonical-table-governance governance)]
                                      (update-in m [tid :governance_metadata] merge-table-governance cg)
                                      m)
                                    m))
                                acc
                                (:tables gov-res)))
        field-acc     (as-> {} acc
                        (reduce (fn [m {:keys [table-schema table-name column-name] :as entry}]
                                  (if-let [fid (resolve-fid table-schema table-name column-name)]
                                    (if-let [cs (canonical-column-stats entry)]
                                      (update-in m [fid :column_stats] merge-column-stats cs)
                                      m)
                                    m))
                                acc
                                (:columns stats-res))
                        (reduce (fn [m {:keys [table-schema table-name column-name governance]}]
                                  (if-let [fid (resolve-fid table-schema table-name column-name)]
                                    (if-let [cg (canonical-column-governance governance)]
                                      (update-in m [fid :governance_metadata] merge-column-governance cg)
                                      m)
                                    m))
                                acc
                                (:columns gov-res)))
        table-rows    (->> (sort-by first table-acc)
                           (keep (fn [[tid payload]]
                                   (when (seq (m/filter-vals some? payload))
                                     (merge {:table_id            tid
                                             :table_stats         nil
                                             :usage_metadata      nil
                                             :lineage_metadata    nil
                                             :governance_metadata nil
                                             :collected_at        collected-at}
                                            payload))))
                           vec)
        field-rows    (->> (sort-by first field-acc)
                           (keep (fn [[fid payload]]
                                   (when (seq (m/filter-vals some? payload))
                                     (merge {:field_id            fid
                                             :column_stats        nil
                                             :governance_metadata nil
                                             :collected_at        collected-at}
                                            payload))))
                           vec)]
    (sync.db/upsert-database-internals! db-id capabilities collected-at)
    (sync.db/replace-table-internals! table-ids table-rows)
    (sync.db/replace-field-internals! all-field-ids field-rows)
    {:internals-capabilities (count capabilities)
     :internals-tables       (count table-rows)
     :internals-fields       (count field-rows)}))
