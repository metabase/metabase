(ns metabase.sync.analyze.fingerprint
  "Analysis sub-step that takes a sample of values for a Field and saving a non-identifying fingerprint
   used for classification. This fingerprint is saved as a column on the Field it belongs to."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [malli.error :as me]
   [metabase.analyze.core :as analyze]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.analyze.fingerprint-run :as fingerprint-run]
   [metabase.sync.analyze.sample :as sample]
   [metabase.sync.analyze.table-chunks :as table-chunks]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.interface :as sync.interface]
   [metabase.sync.settings :as sync.settings]
   [metabase.sync.updates :as sync.updates]
   [metabase.sync.util :as sync-util]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.schema :as warehouse-schema.schema]))

(defn incomplete-analysis-kvs
  "Key-value pairs corresponding to the state of Fields that have the latest fingerprint, but have not yet
   *completed* analysis. All Fields who get new fingerprints should get marked as having the latest fingerprint
   version, but we'll clear their values for `last_analyzed`. This way we know these fields haven't 'completed'
   analysis for the latest fingerprints. This is a function because `*latest-fingerprint-version* may be rebound
   in tests."
  []
  {:fingerprint_version sync.interface/*latest-fingerprint-version*
   :last_analyzed       nil})

(defn- failed-row
  "The update row that advances the fingerprint version of `field` without saving a fingerprint, so that a Field whose
  fingerprinting failed for a non-transient reason is not re-selected and retried on every sync."
  [field]
  {:id (:id field) :fingerprint_version sync.interface/*latest-fingerprint-version*})

(defn- fingerprint-outcome
  "What fingerprinting a Field gave, `fingerprint` being a Throwable when it failed: the stat it counts under."
  [fingerprint]
  (cond
    (instance? Throwable fingerprint)                  :failed-fingerprints
    (some-> fingerprint :global :distinct-count zero?) :no-data-fingerprints
    :else                                              :updated-fingerprints))

(defn- fingerprint-row
  "The update row of `field` for its `fingerprint`, which came from `origin`: for a failure, a row that only advances
  the fingerprint version; for a Field with no data, nil; otherwise a row with the fingerprint and its origin."
  [origin field fingerprint]
  (case (fingerprint-outcome fingerprint)
    :failed-fingerprints  (failed-row field)
    :no-data-fingerprints nil
    :updated-fingerprints (do (log/debugf "Saving fingerprint for %s" (sync-util/name-for-logging field))
                              (assoc (incomplete-analysis-kvs)
                                     :id                 (:id field)
                                     :fingerprint        fingerprint
                                     :fingerprint_origin origin))))

(defn- sample-origin
  "The origin of the fingerprints from a sample of `table`, as [[sample/sample]] describes it."
  [table {:keys [method fraction runs]}]
  (cond-> {:source       :sample
           :method       method
           :row-count    (:estimated_row_count table)
           :collected-at (str (t/instant))}
    fraction (assoc :fraction fraction)
    runs     (assoc :runs runs)))

(defn- give-up-on-catalog!
  "Log that the catalog statistics of `table` are not in the shape of [[driver/table-statistics]], as `answer` shows,
  and turn the catalog off for its Database."
  [table answer]
  (fingerprint-run/give-up! :catalog table
                            (format "The catalog statistics of %s are not in the shape of table-statistics: %s"
                                    (sync-util/name-for-logging table)
                                    (pr-str (me/humanize (mr/explain ::driver/table-statistics.result answer))))))

(defn- valid-field-answers
  "The answers of `field-answers`, by Field id, that are in the shape of [[driver/table-statistics]], after logging the
  others for `table`."
  [table field-answers]
  (let [{good true bad false} (group-by (fn [[id field-answer]]
                                          (mr/validate ::driver/table-statistics.result {:fields {id field-answer}}))
                                        field-answers)]
    (when (seq bad)
      (log/warnf "Some catalog statistics of %s are not in the shape of table-statistics, and are not used: %s"
                 (sync-util/name-for-logging table)
                 (pr-str (me/humanize (mr/explain ::driver/table-statistics.result {:fields (into {} bad)})))))
    (into {} good)))

(mu/defn- catalog-answer :- [:maybe [:map-of ::lib.schema.id/field ::driver/table-statistics.field]]
  "The answers by Field id of the driver's [[driver/table-statistics]] for `fields` of `table`, at the cost of catalog
  reads only, within the time limit of [[fingerprint-run/call-with-time-limit]]. Only `:fields` of the answer is
  checked, since sync uses nothing else. The answer of a field of a wrong shape is logged and dropped. A failure, a
  timeout, or an answer that is not a map or whose `:fields` is not a map, gives nil and turns the catalog off for the
  Database."
  [driver   :- :keyword
   database :- ::lib.schema.metadata/database
   table    :- ::warehouse-schema.schema/table
   fields   :- [:sequential ::warehouse-schema.schema/field]]
  (when-let [{answer :result} (fetch-metadata/do-catalog-read
                               driver "table-statistics" {:sync/table (:name table)}
                               #(fingerprint-run/call-with-time-limit
                                 :catalog table "The catalog statistics"
                                 (fn []
                                   (driver/table-statistics driver database table fields
                                                            {:max-cost :metadata :want #{:fingerprint}}))))]
    (let [field-answers (:fields answer)]
      (if (and (map? answer) (or (nil? field-answers) (map? field-answers)))
        (valid-field-answers table field-answers)
        (give-up-on-catalog! table answer)))))

(mu/defn- catalog-statistics :- [:map-of ::lib.schema.id/field ::driver/table-statistics.field]
  "What the database's catalog knows of the fingerprints of `fields` of `table`, by Field id, or `{}` for a driver
  that does not support `:table-statistics`, or when the catalog is turned off for the Database. `database` is the
  Lib metadata of the Database of `table`, or nil to read it here."
  [database :- [:maybe ::lib.schema.metadata/database]
   table    :- ::warehouse-schema.schema/table
   fields   :- [:sequential ::warehouse-schema.schema/field]]
  (let [driver (driver.u/database->driver (:db_id table))]
    (or (when (and (not (fingerprint-run/off? :catalog (:db_id table)))
                   (fingerprint-run/supports? driver :table-statistics (:db_id table) database))
          (catalog-answer driver
                          (or database (driver.u/lib-database (:db_id table)))
                          table fields))
        {})))

(def ^:private catalog-paths
  "The paths of the fingerprint parts that a catalog gives, as `::driver/table-statistics.fingerprint` allows."
  [[:global :distinct-count] [:global :nil%]])

(defn- part-name
  "The name of the fingerprint part at `path`, such as `global.distinct-count`, for the `:parts` of an origin."
  [path]
  (str/join "." (map u/qualified-name path)))

(defn- contradicted-nil-fraction?
  "Whether the catalog's nil fraction `from-catalog`, which is not exact, says the opposite of what the sample saw: no
  NULLs where the sample's `sample-value` has some, or only NULLs where it has values."
  [sample-value from-catalog]
  (and (number? sample-value)
       (or (and (zero? from-catalog) (pos? sample-value))
           (and (== 1 from-catalog) (< sample-value 1)))))

(mr/def ::fingerprint-value
  "A value of a global part of a fingerprint."
  [:maybe number?])

(mu/defn- catalog-value :- ::fingerprint-value
  "The value of the fingerprint part at `path`, one of [[catalog-paths]], from the sample's `sample-value` and the
  catalog's `from-catalog` of the kind `kind`, or nil to keep the sample's. The catalog's distinct count and nil
  fraction replace the sample's, except a distinct count of 0: a catalog gives 0 when it does not know the count, or
  when it does not count NULL and the column has only NULLs. A distinct count that is not exact and is lower than the
  sample's keeps the sample's, and a nil fraction that is not exact does not say 0 or 1 where the sample saw the
  opposite."
  [path         :- [:sequential :keyword]
   sample-value :- ::fingerprint-value
   from-catalog :- ::fingerprint-value
   kind         :- [:maybe ::driver/table-statistics.kind]]
  (let [exact? (= kind :exact)]
    (cond
      (nil? from-catalog)                 nil
      (= path [:global :distinct-count])  (when (and (pos? from-catalog)
                                                     (or exact?
                                                         (not (number? sample-value))
                                                         (>= from-catalog sample-value)))
                                            from-catalog)
      (= path [:global :nil%])            (when (or exact? (not (contradicted-nil-fraction? sample-value from-catalog)))
                                            from-catalog))))

(def ^:private part-origin-keys
  "The keys of a driver's origin that a catalog part keeps."
  [:source :kind :collected-at])

(defn- merge-catalog-fingerprint
  "`fingerprint` with the parts of `catalog-fingerprint` at [[catalog-paths]] merged in by [[catalog-value]], as
  `{:fingerprint f :parts p}`, where `p` names each part taken from the catalog with `part-origin`. Other parts of
  `catalog-fingerprint` are not taken."
  [fingerprint catalog-fingerprint part-origin]
  (let [part-origin (select-keys part-origin part-origin-keys)]
    (reduce (fn [acc path]
              (if-some [v (catalog-value path (get-in fingerprint path) (get-in catalog-fingerprint path)
                                         (:kind part-origin))]
                (-> acc
                    (assoc-in (cons :fingerprint path) v)
                    (update :parts conj (assoc part-origin :part (part-name path))))
                acc))
            {:fingerprint fingerprint :parts []}
            catalog-paths)))

(mr/def ::sample-fingerprint
  "What the fingerprinter gave for a field: a fingerprint, nil (as for a primary key), or the Throwable it threw."
  [:maybe [:or :map (ms/InstanceOfClass Throwable)]])

(mu/defn- with-catalog-parts :- [:tuple ::sample-fingerprint :map]
  "The fingerprint `fingerprint` of a sample with `origin`, and the field's answer from the catalog, `catalog`, merged
  with [[merge-catalog-fingerprint]], and the origin with the origin of each part from the catalog in `:parts`. Only
  for a fingerprint of a field whose sample gave rows. When the merged fingerprint or the merged origin is not valid
  (an invalid origin would read back as nil), returns the sample's. Returns `[fingerprint origin]`."
  [fingerprint :- ::sample-fingerprint
   origin      :- :map
   catalog     :- [:maybe :map]]
  (let [{catalog-fingerprint :fingerprint catalog-origin :origin :keys [parts]} catalog
        merged        (when (and (map? fingerprint)
                                 (= :updated-fingerprints (fingerprint-outcome fingerprint))
                                 (seq catalog-fingerprint))
                        (merge-catalog-fingerprint fingerprint catalog-fingerprint
                                                   (or (:fingerprint parts) catalog-origin)))
        merged-origin (assoc origin :parts (:parts merged))]
    (if (and (seq (:parts merged))
             (mr/validate :metabase.lib.schema.metadata.fingerprint/fingerprint (:fingerprint merged))
             (mr/validate ::warehouse-schema.schema/field.fingerprint-origin merged-origin))
      [(:fingerprint merged) merged-origin]
      [fingerprint origin])))

(mr/def ::FingerprintStats
  [:map {:closed true}
   [:no-data-fingerprints   ms/IntGreaterThanOrEqualToZero]
   [:failed-fingerprints    ms/IntGreaterThanOrEqualToZero]
   [:updated-fingerprints   ms/IntGreaterThanOrEqualToZero]
   [:fingerprints-attempted ms/IntGreaterThanOrEqualToZero]])

(mu/defn empty-stats-map :- ::FingerprintStats
  "The default stats before any fingerprints happen"
  [fields-count :- ms/IntGreaterThanOrEqualToZero]
  {:no-data-fingerprints   0
   :failed-fingerprints    0
   :updated-fingerprints   0
   :fingerprints-attempted fields-count})

(defn- with-tried-row-counts
  "`rows` with the mark `::tried-row-count` of [[with-tried-row-count]] turned into the `:tried-row-count` of the
  stored origin of the row's Field, read now, kept when it is larger. A Field with no stored origin gets none, and a
  row left with nothing but its id is dropped."
  [rows]
  (let [marked  (into [] (comp (filter ::tried-row-count) (map :id)) rows)
        origins (if (seq marked) (field/fingerprint-origins marked) {})]
    (into []
          (keep (fn [row]
                  (if-let [row-count (::tried-row-count row)]
                    (let [origin (origins (:id row))
                          row    (cond-> (dissoc row ::tried-row-count)
                                   origin (assoc :fingerprint_origin
                                                 (update origin :tried-row-count (fnil max 0) row-count)))]
                      (when (next (seq row))
                        row))
                    row)))
          rows)))

(mu/defn- save-fingerprints!
  "Write `rows`, the update rows of the fingerprints of `fields`, in one update, after [[with-tried-row-counts]]."
  [rows   :- [:sequential :map]
   fields :- [:sequential ::warehouse-schema.schema/field]]
  ;; the origins are read here, at the save, and not when the sample failed: another writer can save a Field's origin
  ;; while the group samples its other Tables
  (when-let [rows (not-empty (with-tried-row-counts rows))]
    (sync.updates/update-fields! rows {:fields (vec fields)})))

(defn- fingerprint-stats
  "The stats of `fingerprints`, those of the Fields of one sample."
  [fingerprints]
  (reduce (fn [stats fingerprint] (update stats (fingerprint-outcome fingerprint) inc))
          (empty-stats-map (count fingerprints))
          fingerprints))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *truncation-size*
  "The maximum size of :type/Text to be selected from the database in `table-rows-sample`. In practice we see large
  text blobs and want to balance taking enough for distinct counts and but not so much that we risk out of memory
  issues when syncing."
  1234)

(defn- read-sample
  "The sample of `table` that [[sample/sample]] reads, or the first rows, with the method `:first-rows`, when a better
  sample gave no fingerprints. `database` is the Lib metadata of the Database of `table`, or nil."
  [database table fields rff opts]
  (let [how      (sample/sample database table fields rff opts)
        no-data? (fn [fingerprints]
                   (every? #(= :no-data-fingerprints (fingerprint-outcome %)) fingerprints))]
    ;; A better sample with no rows, for example of a table whose row count estimate is old, gives no fingerprints; the
    ;; first rows may have some. A sample that is already the first rows is not read again.
    (if (and (not (#{:unspecified :first-rows} (:method how)))
             (no-data? (:result how)))
      (assoc (sample/first-rows table fields rff opts) :method :first-rows)
      how)))

(mu/defn- sample-fingerprints
  "The fingerprints of `fields` of `table` from a sample of its rows, with the parts that the database's catalog knows
  (see [[catalog-statistics]], which takes `database`): `:rows`, the update rows that save them, and `:stats`."
  [database :- [:maybe ::lib.schema.metadata/database]
   table    :- ::warehouse-schema.schema/table
   fields   :- [:maybe [:sequential ::warehouse-schema.schema/field]]]
  (let [rff          (fn [_metadata]
                       (analyze/fingerprint-fields fields))
        how          (tracing/with-span :sync "sync.fingerprint.sample" {:sync/table       (:name table)
                                                                         :sync/field-count (count fields)}
                       (read-sample database table fields rff {:truncation-size *truncation-size*}))
        fingerprints (:result how)
        origin       (sample-origin table how)
        catalog      (catalog-statistics database table (vec fields))]
    {:rows  (into []
                  (keep (fn [[field fingerprint]]
                          (let [[fingerprint origin] (with-catalog-parts fingerprint origin (get catalog (:id field)))]
                            (fingerprint-row origin field fingerprint))))
                  (map vector fields fingerprints))
     :stats (fingerprint-stats fingerprints)}))

(mu/defn- fingerprint-fields!
  "Fingerprint `fields` of `table` from a sample of its rows and save the fingerprints, returning their stats."
  [table  :- ::warehouse-schema.schema/table
   fields :- [:sequential ::warehouse-schema.schema/field]]
  (let [{:keys [rows stats]} (sample-fingerprints nil table fields)]
    (save-fingerprints! rows (vec fields))
    stats))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                    WHICH FIELDS NEED UPDATED FINGERPRINTS?                                     |
;;; +----------------------------------------------------------------------------------------------------------------+

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *refingerprint?*
  "Whether we are refingerprinting or doing the normal fingerprinting. Refingerprinting should get fields that already
  are analyzed and have fingerprints."
  false)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                      FINGERPRINTING ALL FIELDS IN A TABLE                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(def ^:private resample-growth-factor
  "How many times its baseline (see [[origin-baseline]]) the row count estimate of a Table must reach for sync to
  sample the Table again."
  2)

(mu/defn- origin-baseline :- pos-int?
  "The row count that `origin`, a fingerprint origin, counts from: the larger of its `:row-count` (or
  [[sample/sample-rows]] when that is nil or 0) and its `:tried-row-count`."
  [{:keys [row-count tried-row-count]} :- ::warehouse-schema.schema/field.fingerprint-origin]
  (max (if (pos-int? row-count) row-count sample/sample-rows)
       (or tried-row-count 0)))

(mu/defn- fingerprint-baselines :- [:map-of ::lib.schema.id/table pos-int?]
  "The baseline of each of the Tables with `table-ids` that has a Field with an origin, by Table id: the largest
  [[origin-baseline]] of the origins of the Fields that sync fingerprints."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  ;; A Field that sync no longer fingerprints, such as one that became a PK, is not read: a new sample would not
  ;; update its origin, so it would keep the Table grown.
  (reduce (fn [acc {table-id :table_id stored :fingerprint_origin}]
            (if-let [origin (field/stored-fingerprint-origin stored)]
              (update acc table-id (fnil max 0) (origin-baseline origin))
              acc))
          {}
          (analyze/fingerprint-origins-of-tables (vec table-ids))))

(mu/defn- tables-grown-since-fingerprints :- [:set ::lib.schema.id/table]
  "The ids of `tables` whose row count estimate is at least `factor` times their [[fingerprint-baselines]]. With
  `max-baseline`, only Tables whose baseline is below it. A Table with no estimate, or with no Field whose origin sync
  reads, is not among them."
  [tables       :- [:sequential ::warehouse-schema.schema/table]
   factor       :- pos-int?
   max-baseline :- [:maybe pos-int?]]
  (let [estimates (into {} (keep (fn [{:keys [id estimated_row_count]}]
                                   (when (pos-int? estimated_row_count)
                                     [id estimated_row_count])))
                        tables)]
    (into #{}
          (keep (fn [[table-id baseline]]
                  ;; `quot` and not `*`: a stored row count can be large enough that `factor` times it overflows
                  (when (and (>= (quot (estimates table-id) factor) baseline)
                             (or (nil? max-baseline) (< baseline max-baseline)))
                    table-id)))
          (when (seq estimates)
            (fingerprint-baselines (keys estimates))))))

(mu/defn- grown-table-ids :- [:set ::lib.schema.id/table]
  "The ids of `tables`, of the Database `database-id`, whose row count estimate reached [[resample-growth-factor]]
  times their baseline, as [[tables-grown-since-fingerprints]] computes it: sync samples them again. When the driver
  does not support a better sample than the first rows, only Tables whose baseline is below [[sample/sample-rows]].
  None in a refingerprint run, and none while the better sample is off for the Database in this run: they stay grown
  for the next run. `database` is the Lib metadata of the Database, or nil to read it when needed."
  [database    :- [:maybe ::lib.schema.metadata/database]
   database-id :- ::lib.schema.id/database
   tables      :- [:sequential ::warehouse-schema.schema/table]]
  (if (or *refingerprint?* (empty? tables) (fingerprint-run/off? :sample database-id))
    #{}
    (tables-grown-since-fingerprints tables
                                     resample-growth-factor
                                     ;; a new sample of the first rows of a larger Table reads the same rows again
                                     (when-not (sample/better-sample-supported? (driver.u/database->driver database-id)
                                                                                database-id
                                                                                database)
                                       sample/sample-rows))))

(mu/defn- fingerprint-field-counts :- [:map-of ::lib.schema.id/table nat-int?]
  "The number of Fields to fingerprint of each of the Tables with `table-ids`, by Table id. For a Table among `grown`,
  the ids that [[grown-table-ids]] gives, all Fields that sync fingerprints count."
  [table-ids :- [:sequential ::lib.schema.id/table]
   grown     :- [:set ::lib.schema.id/table]]
  (let [versions sync.interface/*fingerprint-version->types-that-should-be-re-fingerprinted*]
    (cond-> (analyze/fingerprint-field-counts table-ids *refingerprint?* versions)
      (seq grown) (merge (analyze/fingerprint-field-counts (vec grown) true versions)))))

(defn- resampled?
  "Whether sync takes a new fingerprint of `field` only because its Table grew, as [[mark-resampled]] marks it."
  [field]
  (boolean (::resampled (meta field))))

(defn- mark-resampled
  "`fields`, all the Fields to fingerprint of one grown Table, each marked as [[resampled?]] unless `selected`, the
  Fields to fingerprint by Table id without the growth, has it."
  [selected fields]
  (let [selected-ids (into #{} (comp (mapcat val) (map :id)) (select-keys selected [(:table_id (first fields))]))]
    (mapv #(cond-> % (not (selected-ids (:id %))) (vary-meta assoc ::resampled true)) fields)))

(mu/defn- fields-to-fingerprint :- [:map-of ::lib.schema.id/table [:sequential ::warehouse-schema.schema/field]]
  "Up to `limit` Fields of each of `tables` to fingerprint, new active and visible ones included, by Table id, ordered
  by id so that the selection is stable across syncs. For a Table among `grown`, the ids that [[grown-table-ids]]
  gives, these are the first `limit` of all the Fields that sync fingerprints, those that only the growth selects
  marked as [[resampled?]]."
  [tables :- [:sequential ::warehouse-schema.schema/table]
   grown  :- [:set ::lib.schema.id/table]
   limit  :- ms/PositiveInt]
  (let [versions     sync.interface/*fingerprint-version->types-that-should-be-re-fingerprinted*
        grown-tables (filterv (comp grown :id) tables)]
    (doseq [table grown-tables]
      (log/infof "Table %s grew to about %d rows since its fingerprints; sampling it again"
                 (sync-util/name-for-logging table) (:estimated_row_count table)))
    (let [select   #(group-by :table_id (analyze/fields-to-fingerprint (mapv :id %1) %2 versions limit))
          selected (select tables *refingerprint?*)]
      (cond-> selected
        (seq grown-tables) (merge (update-vals (select grown-tables true) (partial mark-resampled selected)))))))

(mu/defn- warn-too-many-fields!
  "Log that `table` has more fields to fingerprint than fingerprint-max-fields-per-table (`limit`), so only the first
  `limit` are fingerprinted and the rest skipped -- fingerprinting that many Fields at once can exhaust the heap (this
  has OOM'd instances syncing document databases like Mongo with very large/dynamic schemas)."
  [table :- ::warehouse-schema.schema/table
   limit :- ms/PositiveInt]
  (log/warnf (str "Table %s has more than fingerprint-max-fields-per-table (%d) fields to fingerprint; fingerprinting "
                  "the first %d and skipping the rest. Raise MB_FINGERPRINT_MAX_FIELDS_PER_TABLE to fingerprint more.")
             (sync-util/name-for-logging table) limit limit))

(defn- with-tried-row-count
  "`rows`, the update rows of `fields` of `table`, a Table that [[grown-table-ids]] gives, with a row for each of
  `fields` that the rows give no fingerprint, marked with the Table's row count estimate as `::tried-row-count`.
  [[with-tried-row-counts]] turns the mark into the `:tried-row-count` of the Field's origin when the rows are saved,
  so that the Table is sampled again only once its estimate doubles from there."
  [table fields rows]
  (let [row-count (:estimated_row_count table)
        id->row   (into {} (map (juxt :id identity)) rows)]
    (mapv (fn [{:keys [id]}]
            (let [row (get id->row id {:id id})]
              (cond-> row
                (not (:fingerprint row)) (assoc ::tried-row-count row-count))))
          fields)))

(defn- with-resampled-origins
  "`rows`, the update rows of `fields`, with `:resampled` in the origin of each row that saves a fingerprint of a Field
  that is [[resampled?]]."
  [fields rows]
  (let [resampled-ids (into #{} (comp (filter resampled?) (map :id)) fields)]
    (mapv (fn [row]
            (cond-> row
              (and (resampled-ids (:id row)) (:fingerprint_origin row)) (assoc-in [:fingerprint_origin :resampled] true)))
          rows)))

(defn- failed-rows
  "The update rows that advance the fingerprint version of `fields` of `table` without saving fingerprints, as
  [[failed-row]]. When `grown?`, the Table is one that [[grown-table-ids]] gives, and the rows are marked as
  [[with-tried-row-count]] says."
  [table fields grown?]
  (cond->> (mapv failed-row fields)
    grown? (with-tried-row-count table fields)))

(defn- table-fingerprints
  "The fingerprints of the first `limit` of `fields` of `table` of `database` (nil to read it when needed), unsaved, as
  `:rows` (the update rows that save them) and `:stats`. `grown?` says whether the Table is one that
  [[grown-table-ids]] gives: then a Field that gets no fingerprint is marked as [[with-tried-row-count]] says. A
  transient error, an Error or an interrupt leaves the Fields for the next sync; another error makes the rows advance
  the fingerprint version of the Fields."
  [database table fields limit grown?]
  (tracing/with-span :sync "sync.fingerprint.table" {:db/id (:db_id table) :sync/table (:name table)}
    (when (> (count fields) limit)
      (warn-too-many-fields! table limit))
    (let [fields (vec (take limit fields))]
      (if (empty? fields)
        {:table table :fields fields :grown? grown? :rows [] :stats (empty-stats-map 0)}
        (let [_         (log/infof "Fingerprinting %s fields in table %s" (count fields) (sync-util/name-for-logging table))
              sample    (sync-util/with-returning-throwable (format "Error fingerprinting %s"
                                                                    (sync-util/name-for-logging table))
                          (sample-fingerprints database table fields))
              throwable (:throwable sample)]
          {:table  table
           :fields fields
           :grown? grown?
           :rows   (cond
                     (nil? throwable)                           (cond->> (with-resampled-origins fields (:rows sample))
                                                                  grown? (with-tried-row-count table fields))
                     (sync-util/transient-exception? throwable) []
                     (sync-util/fatal-exception? throwable)     []
                     :else                                      (failed-rows table fields grown?))
           :stats  (if throwable
                     (merge (empty-stats-map 0) sample)
                     (:stats sample))})))))

(defn- resample-unless-sample-off
  "`[fields grown?]` of `table` for [[table-fingerprints]]. When the better sample is off for its Database in this run,
  the Fields that are [[resampled?]] are left out and the Table is not grown: a sample of the first rows would replace
  better fingerprints, and the Table stays grown for the next run."
  [table fields grown?]
  (if (and grown? (fingerprint-run/off? :sample (:db_id table)))
    (do (log/infof "The better sample is off for this run; %s is sampled again in a later run"
                   (sync-util/name-for-logging table))
        [(into [] (remove resampled?) fields) false])
    [fields grown?]))

(defn- save-table-fingerprints!
  "Save the rows of `result`, the fingerprints of one Table, returning it with the stats of a failure when that fails,
  after advancing the fingerprint version of its Fields unless the failure is transient."
  [{:keys [table fields grown? rows] :as result}]
  (let [saved (sync-util/with-returning-throwable (format "Error fingerprinting %s" (sync-util/name-for-logging table))
                (save-fingerprints! rows fields))]
    (if-let [throwable (:throwable saved)]
      (do (when-not (sync-util/transient-exception? throwable)
            (save-fingerprints! (failed-rows table fields grown?) fields))
          (assoc result :stats (merge (empty-stats-map 0) saved)))
      result)))

(defn- save-fingerprints-of-tables!
  "Save the rows of `results`, the fingerprints of some Tables, with one call, or Table by Table when that fails,
  returning the results."
  [results]
  (if (and (next results)
           (not (sync-util/rethrow-fatal
                 (:throwable (sync-util/with-returning-throwable "Error saving fingerprints"
                               (save-fingerprints! (into [] (mapcat :rows) results)
                                                   (into [] (mapcat :fields) results)))))))
    results
    (mapv save-table-fingerprints! results)))

(mu/defn fingerprint-table!
  "Generate and save fingerprints for the Fields of `table` that need one: Fields with no fingerprint or an outdated
  fingerprint version, and all Fields that sync fingerprints when [[grown-table-ids]] gives the Table. At most
  [[metabase.sync.settings/fingerprint-max-fields-per-table]] fields are processed; if the table has more eligible
  fields, the rest are skipped (with a warning) so we don't load a huge number of Fields into memory at once."
  [table :- ::warehouse-schema.schema/table]
  (let [limit  (sync.settings/fingerprint-max-fields-per-table)
        grown  (grown-table-ids nil (:db_id table) [table])
        fields (get (fields-to-fingerprint [table] grown (inc limit)) (:id table))]
    (:stats (first (save-fingerprints-of-tables!
                    [(table-fingerprints nil table fields limit (contains? grown (:id table)))])))))

(defn- add-table-stats
  "`acc` with the `stats` of one Table added, a failure of the Table counting as one failed fingerprint."
  [acc stats]
  (merge-with + acc (if (:throwable stats)
                      (-> stats
                          (dissoc :throwable)
                          (update :failed-fingerprints inc))
                      stats)))

(def ^:private LogProgressFn
  [:=> [:cat :string [:schema ::warehouse-schema.schema/table]] :nil])

(defn- fingerprint-group!
  "Fingerprint the Tables of `group` of `database` one by one and save their fingerprints at once, returning `acc` with
  their stats added, `reduced` once `continue?` says to stop or a Table could not reach its database. `grown` is the
  set of Table ids that [[grown-table-ids]] gives."
  [database acc [group grown] log-progress-fn continue?]
  (let [limit                    (sync.settings/fingerprint-max-fields-per-table)
        table-id->fields         (fields-to-fingerprint group grown (inc limit))
        step                     (if *refingerprint?* "refingerprint-fields" "fingerprint-fields")
        {:keys [results stop?]}  (reduce (fn [{:keys [results running]} table]
                                           (log-progress-fn step table)
                                           (let [[fields grown?] (resample-unless-sample-off
                                                                  table (table-id->fields (:id table))
                                                                  (contains? grown (:id table)))
                                                 result  (table-fingerprints database table fields limit grown?)
                                                 running (add-table-stats running (:stats result))
                                                 state   {:results (conj results result) :running running}]
                                             (if (and (continue? running) (not (sync-util/abandon-sync? (:stats result))))
                                               state
                                               (reduced (assoc state :stop? true)))))
                                         {:results [] :running acc}
                                         group)
        acc                      (transduce (map :stats) (completing add-table-stats) acc
                                            (save-fingerprints-of-tables! results))]
    (cond-> acc
      stop? reduced)))

(defn- chunk-groups-with-grown
  "The Tables of `chunk`, one of [[table-chunks/chunks]] of `database`, in groups whose Fields to fingerprint add up to
  at most `budget`, each as `[group grown]`, where `grown` is the set of the Table ids of the chunk that
  [[grown-table-ids]] gives."
  [database chunk budget]
  (let [table-ids (mapv :id chunk)
        grown     (grown-table-ids database (:id database) chunk)]
    (map #(vector % grown)
         (table-chunks/chunk-groups chunk (fingerprint-field-counts table-ids grown) budget))))

(mu/defn- fingerprint-fields-for-db!*
  "Fingerprint the Fields of every table in `database`, reading and saving the Fields of a group of Tables at once."
  ([database        :- ::lib.schema.metadata/database
    log-progress-fn :- LogProgressFn]
   (fingerprint-fields-for-db!* database log-progress-fn (constantly true)))

  ([database        :- ::lib.schema.metadata/database
    log-progress-fn :- LogProgressFn
    continue?       :- [:=> [:cat ::FingerprintStats] :boolean]]
   (let [tables (if *refingerprint?*
                  (sync-util/refingerprint-reducible-sync-tables database)
                  (sync-util/reducible-sync-tables database))
         budget (inc (sync.settings/fingerprint-max-fields-per-table))
         groups (eduction (mapcat #(chunk-groups-with-grown database % budget))
                          (table-chunks/chunks tables))]
     (reduce (fn [acc group] (fingerprint-group! database acc group log-progress-fn continue?))
             (empty-stats-map 0)
             groups))))

(mu/defn fingerprint-fields-for-db!
  "Fingerprint the Fields of every table in `database` whose driver supports fingerprinting."
  [database        :- ::lib.schema.metadata/database
   log-progress-fn :- LogProgressFn]
  (if (driver.u/supports? (:engine database) :fingerprint database)
    (fingerprint-run/do-with-run #(fingerprint-fields-for-db!* database log-progress-fn))
    (empty-stats-map 0)))

(def ^:private max-refingerprint-field-count
  "Maximum number of fields to refingerprint. Balance updating our fingerprinting values while not spending too much
  time in the db."
  1000)

(mu/defn refingerprint-fields-for-db!
  "Invokes [[fingeprint-fields!]] on every table in `database` up to some limit."
  [database        :- ::lib.schema.metadata/database
   log-progress-fn :- LogProgressFn]
  (binding [*refingerprint?* true]
    (fingerprint-run/do-with-run
     #(fingerprint-fields-for-db!* database
                                   log-progress-fn
                                   (fn [stats-acc]
                                     (< (:fingerprints-attempted stats-acc) max-refingerprint-field-count))))))

(mu/defn refingerprint-field!
  "Refingerprint a field"
  [field :- ::warehouse-schema.schema/field]
  (let [table (field/table field)]
    (fingerprint-fields! table [field])))
