(ns metabase.transforms-base.util
  "Shared utilities for transform execution.

   This namespace contains functions that are used by both query and python transforms
   and do NOT require transform_run database access."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.database-routing.core :as database-routing]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.indexes.models.table-index :as table-index]
   [metabase.indexes.reconcile :as reconcile]
   [metabase.indexes.schema :as indexes.schema]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.lib.types.isa :as lib.types.isa]
   [metabase.lib.util :as lib.util]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.middleware.add-remaps :as remap]
   [metabase.query-processor.middleware.catch-exceptions :as qp.catch-exceptions]
   [metabase.query-processor.parameters.dates :as params.dates]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.sync.core :as sync]
   [metabase.transforms-base.db :as transforms-base.db]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.workspace-hooks :as transforms-base.workspace-hooks]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.warehouses.schema :as warehouses.schema]
   [metabase.workspaces.table-remapping :as ws.table-remapping]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo Keyword)
   (java.time Instant LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime)
   (java.util Date)
   (javax.sql DataSource)))

(set! *warn-on-reflection* true)

(events/derive! ::transform-run-complete :metabase/event)
(events/derive! :event/transform-run-complete ::transform-run-complete)

;;; ------------------------------------------------- Constants -------------------------------------------------

(def ^:const transform-temp-table-prefix
  "Prefix used for temporary tables created during transform execution."
  "mb_transform_temp_table")

;;; ------------------------------------------------- Transform Type Predicates -------------------------------------------------

(mr/def ::typed
  "A transform source, target, or incremental strategy: anything whose `:type` [[type-is?]] reads."
  [:maybe [:or
           ::transforms-base.schema/transform-source
           ::transforms-base.schema/transform-target
           ::transforms-base.schema/source-incremental-strategy
           ::transforms-base.schema/target-incremental-strategy]])

(mr/def ::conn-spec
  "A driver's connection spec: an opaque JDBC spec or data source."
  [:or
   [:map {:closed true} [:datasource (ms/InstanceOfClass DataSource)]]
   ::warehouses.schema/database.connection-details])

(mr/def ::checkpoint-value
  "A parsed checkpoint value: a number or a temporal."
  [:or number? ::transforms-base.schema/temporal])

(mu/defn- type-is? :- :boolean
  "True if `m`'s keywordized `:type` equals `t`."
  [m :- ::typed
   t :- :keyword]
  (= t (keyword (:type m))))

(mu/defn create-target-schema! :- :nil
  "Creates a transform's target `schema` on database `db-id` when it doesn't exist, under a cluster lock per database so concurrent transforms targeting a new schema don't race to create it."
  [driver    :- :keyword
   db-id     :- ::lib.schema.id/database
   conn-spec :- ::conn-spec
   schema    :- [:maybe :string]]
  (when (and (not (str/blank? schema))
             (not (driver/schema-exists? driver db-id schema)))
    (cluster-lock/with-cluster-lock (keyword "metabase.transforms-base.util" (str "create-target-schema-" db-id))
      (when-not (driver/schema-exists? driver db-id schema)
        (driver/create-schema-if-needed! driver conn-spec schema))))
  nil)

(mr/def ::transform-like
  "A transform row, or the Lib metadata of a transform."
  [:or ::lib.schema.metadata/transform ::transforms-base.schema/transform])

(mu/defn query-transform? :- :boolean
  "Check if this is a query transform: native query / mbql query."
  [transform :- ::transform-like]
  (type-is? (:source transform) :query))

(mu/defn native-query-transform? :- [:maybe :boolean]
  "Check if this is a native query transform.
  For query sources, `:query` must be in MBQL 5 format."
  [transform :- ::transforms-base.schema/transform]
  (when (query-transform? transform)
    (let [query (-> transform :source :query)]
      (lib/native-only-query? query))))

(mu/defn python-transform? :- :boolean
  "Check if this is a Python transform."
  [transform :- ::transform-like]
  (type-is? (:source transform) :python))

(mu/defn table-target? :- :boolean
  "True if `transform` writes to a plain table, recreated on every run."
  [transform :- ::transforms-base.schema/transform]
  (type-is? (:target transform) :table))

(mu/defn incremental-target? :- :boolean
  "True if `transform` writes to an incremental table."
  [transform :- ::transforms-base.schema/transform]
  (type-is? (:target transform) :table-incremental))

(mu/defn merge-target? :- :boolean
  "True if `transform`'s target uses the merge strategy."
  [transform :- ::transforms-base.schema/transform]
  (type-is? (get-in transform [:target :target-incremental-strategy]) :merge))

(mu/defn checkpoint-source? :- :boolean
  "True if `transform`'s source uses the checkpoint strategy."
  [transform :- ::transforms-base.schema/transform]
  (type-is? (get-in transform [:source :source-incremental-strategy]) :checkpoint))

(mu/defn transform-source-database :- [:maybe ::lib.schema.id/database]
  "Get the source database from a transform"
  [transform :- ::transforms-base.schema/transform]
  (cond
    (query-transform? transform)  (-> transform :source :query :database)
    (python-transform? transform) (-> transform :source :source-database)))

(mu/defn full-incremental-run? :- :boolean
  "True when an incremental transform should drop-and-recreate the target rather than append.
  Fires when `last_checkpoint_value` is nil (first run, or after the before-update hook clears the watermark on
  a `checkpoint-filter-field-id` change), or when pending index changes require rebuilding the table to apply
  physical index state.

  The pending-changes check reads the app DB, so execution computes this once
  (see [[metabase.transforms.execute]]) and stashes it as `:full-incremental-run?` on the transform; when that
  key is present it is returned as-is, keeping the answer stable for the whole run."
  [{:keys [id] :as transform} :- ::transforms-base.schema/transform]
  (if (contains? transform :full-incremental-run?)
    (:full-incremental-run? transform)
    (and (incremental-target? transform)
         (or (nil? (:last_checkpoint_value transform))
             (table-index/pending-changes-for-transform? id)))))

(mu/defn full-create-run? :- :boolean
  "True when this run (re)creates the target table -- a plain `:table` run or a full-reset incremental run -- so
  index requests are applied and verified."
  [transform :- ::transforms-base.schema/transform]
  (or (table-target? transform)
      (full-incremental-run? transform)))

;;; ------------------------------------------------- Table Template Tags -------------------------------------------------

(mu/defn table-template-tag-name :- [:maybe :string]
  "Return the name (key) of the table template tag in `query` that refers to `table-id`, or nil.

  This is the table variable the incremental range filter is injected into (see
  `inject-filters-into-table-tag`). When `table-id` is nil, any table template tag qualifies."
  [query    :- :metabase.lib.schema/query
   table-id :- [:maybe ::lib.schema.id/table]]
  (some (fn [{tag-name :name, :as tag}]
          (when (and (#{:table "table"} (:type tag))
                     (or (nil? table-id) (= table-id (:table-id tag))))
            tag-name))
        (lib/template-tags query)))

(mu/defn incremental-table-tag-name :- [:maybe :string]
  "Return the name of the table template tag the incremental range filter targets in `transform`, or
  nil when the source query has no suitable table variable.

  The range filter is injected into the table variable referring to the checkpoint field's table
  (see `inject-filters-into-table-tag`); when no checkpoint field has been selected yet, any table
  variable qualifies. A nil result for a table-incremental native transform is a broken state — there
  is no table variable to filter on. This can happen when the SQL is edited to drop the table tag
  after the transform was made incremental."
  [{:keys [source]} :- ::transforms-base.schema/transform]
  (let [field-id (get-in source [:source-incremental-strategy :checkpoint-filter-field-id])
        table-id (when field-id (transforms-base.db/field-table-id field-id))]
    (table-template-tag-name (:query source) table-id)))

;;; ------------------------------------------------- Transform Normalization -------------------------------------------------

(mu/defn transform-source-type :- [:enum :python :native :mbql]
  "Returns the type of a transform's source: :python, :native, or :mbql.
  Throws if the source type cannot be detected.
  For query sources, `:query` must be in MBQL 5 format."
  [source :- ::transforms-base.schema/transform-source]
  (cond
    (type-is? source :python) :python
    (type-is? source :query)  (if (lib/native-only-query? (:query source))
                                :native
                                :mbql)
    :else (throw (ex-info (str "Unknown transform source type: " (:type source))
                          {:source source}))))

;;; ------------------------------------------------- Feature Checks -------------------------------------------------

(mu/defn required-database-features :- [:sequential :keyword]
  "Returns the database features necessary to execute `transform`."
  [transform :- ::transforms-base.schema/transform]
  (if (python-transform? transform)
    [:transforms/python]
    [:transforms/table]))

;;; ------------------------------------------------- Table Names -------------------------------------------------

(mu/defn- resolve-nil-schema
  "When a table has nil schema, check if the physical table exists under the driver's
   default schema. If so, return that schema. Otherwise return nil.
   This handles the case where transforms create tables without explicit schema
   but the driver needs a schema to find the table during sync."
  [driver   :- :keyword
   database :- ::lib.schema.metadata/database
   table    :- :metabase.warehouse-schema.schema/table]
  (when-let [default-schema (:default-schema database)]
    (when (driver/table-exists? driver database {:schema default-schema :name (:name table)})
      default-schema)))

(mu/defn qualified-table-name :- :keyword
  "Return the transform target as a `:schema/name` (or bare `:name`) HoneySQL
   identifier. Consumers downstream rely on `name`/`namespace` to extract the
   parts (e.g. `metabase.driver.sql/run-transform! [:sql :table]`), so this stays
   2-segment.

   The `:db` slot — populated for engines whose `qualified-name-components`
   includes `:db` (Snowflake / SQL Server / BigQuery / MySQL) — is **not** encoded
   here. It travels separately on `transform-details` as `:output-db` and is
   prepended at the SQL emission site. See
   [[metabase.driver.sql.query-processor/compile-transform :sql]]."
  [_driver                :- :keyword
   {:keys [schema name]} :- ::transforms-base.schema/transform-target]
  (if (str/blank? schema)
    (keyword name)
    (keyword schema name)))

(mu/defn temp-table-name :- :keyword
  "Generate a temporary table name with current timestamp in milliseconds.
  If table name would exceed max table name length for the driver, fallback to using a shorter timestamp"
  [driver :- :keyword
   schema :- [:maybe :string]]
  (let [max-len   (max 1 (or (driver/table-name-length-limit driver) Integer/MAX_VALUE))
        timestamp (str (u/now-epoch-ms))
        prefix    (str transform-temp-table-prefix "_")
        available (- max-len (count prefix))
        ;; If we don't have enough space, take the later digits of the timestamp
        suffix    (if (>= available (count timestamp))
                    timestamp
                    (subs timestamp (- (count timestamp) available)))
        table-name (str prefix suffix)]
    (keyword schema table-name)))

;;; ------------------------------------------------- Query Helpers -------------------------------------------------

(mu/defn massage-sql-query :- :metabase.lib.schema/query
  "Adjusts mbql query for use in a transform."
  [query :- :metabase.lib.schema/query]
  (-> query
      remap/disable-remaps
      lib/disable-default-limit))

;;; ------------------------------------------------- Incremental/Checkpoint Helpers -------------------------------------------------

(mu/defn supported-checkpoint-column? :- :boolean
  "Returns true if `column` (or any map with `:base-type`/`:effective-type`) can be used for
  incremental checkpoint filtering.

  We support date/datetime and numeric (int/float) columns. Time-only columns are excluded:
  their watermarks wrap at midnight, so `>` comparisons against them are meaningless."
  [column :- [:or ::lib.schema.metadata/column ::transforms-base.schema/column-types]]
  (or (lib.types.isa/date-or-datetime? column)
      (lib.types.isa/numeric? column)))

(mu/defn- encode-checkpoint-value :- :string
  [v :- ::checkpoint-value]
  (if (number? v)
    (str v)
    (u.date/format v)))

(mu/defn checkpoint-span-attrs :-  [:map {:closed true}
                                    [:transform/checkpoint-field-id {:optional true} ::lib.schema.id/field]
                                    [:transform/checkpoint-lo       {:optional true} :string]
                                    [:transform/checkpoint-hi       {:optional true} :string]]
  "Build a map of OTel span attributes from `source-range-params`. Returns an empty
  map when params are nil. Values are encoded as strings (the same encoding used
  for persistence) so spans render consistently regardless of base type."
  [source-range-params :- [:maybe ::transforms-base.schema/source-range-params]]
  (let [{:keys [checkpoint-filter-field-id]
         {lo-value :value} :lo
         {hi-value :value} :hi} source-range-params]
    (cond-> {}
      checkpoint-filter-field-id (assoc :transform/checkpoint-field-id checkpoint-filter-field-id)
      (some? lo-value)           (assoc :transform/checkpoint-lo (encode-checkpoint-value lo-value))
      (some? hi-value)           (assoc :transform/checkpoint-hi (encode-checkpoint-value hi-value)))))

(defmulti record-run-changes!
  "Apply `changes` that running a Transform records to the row of `model` with `id`: the watermark or target Table of
  a Transform, the checkpoint range a TransformRun reads. The model, whose namespace requires this one, implements it
  with its own write function."
  {:arglists '([model id changes])}
  (fn [model _id _changes] model))

(defn- record-run-changes-of!
  "Call [[record-run-changes!]] for `model`, after loading it."
  [model id changes]
  (t2/resolve-model model)
  (record-run-changes! model id changes))

(defn- update-transform!
  "Apply `changes` to the Transform with `transform-id` through the write function of its model."
  [transform-id changes]
  (record-run-changes-of! :model/Transform transform-id changes))

(mu/defn save-watermark! :- :nil
  "Commits the incremental transforms :hi watermark value to the appdb."
  [transform-id        :- ::lib.schema.id/transform
   source-range-params :- [:maybe ::transforms-base.schema/source-range-params]]
  (let [hi-value (:value (:hi source-range-params))]
    (update-transform! transform-id {:last_checkpoint_value (some-> hi-value encode-checkpoint-value)})
    nil))

(mu/defn save-run-checkpoint-range! :- [:maybe :int]
  "Persist the checkpoint range (lo/hi) on a transform run record.
  This is called early in execution so the range is recorded even if the run fails."
  [run-id              :- [:maybe ms/PositiveInt]
   source-range-params :- [:maybe ::transforms-base.schema/source-range-params]]
  (when (and run-id source-range-params)
    (let [{:keys [checkpoint-filter-field-id lo hi]} source-range-params]
      (record-run-changes-of! :model/TransformRun run-id
                              (cond-> {:checkpoint_filter_field_id checkpoint-filter-field-id}
                                lo (assoc :checkpoint_lo_value (encode-checkpoint-value (:value lo)))
                                hi (assoc :checkpoint_hi_value (encode-checkpoint-value (:value hi))))))))

(mu/defn- coerce-to-local-datetime :- ::transforms-base.schema/temporal
  "Coerce a temporal value to LocalDateTime, stripping any timezone information."
  [t :- ::transforms-base.schema/temporal]
  (condp instance? t
    OffsetDateTime (t/local-date-time t)
    ZonedDateTime  (t/local-date-time t)
    Instant        (t/local-date-time t (t/zone-id "UTC"))
    t))

(mu/defn- maybe-coerce-temporal :- ::checkpoint-value
  [base-type :- :keyword
   t         :- ::checkpoint-value]
  (cond-> t
    (and (isa? base-type :type/DateTime)
         (not (isa? base-type :type/DateTimeWithTZ)))
    coerce-to-local-datetime))

(mu/defn- parse-checkpoint-value :- ::checkpoint-value
  "Parse a serialized checkpoint value string according to its base-type keyword.
  For temporal types, coerces the result to match the column's base-type."
  [base-type :- :keyword
   s         :- [:or :string ::checkpoint-value]]
  (cond
    (not (string? s))               (maybe-coerce-temporal base-type s)
    (isa? base-type :type/Float)    (bigdec s)
    (isa? base-type :type/Number)   (biginteger s)
    (isa? base-type :type/Temporal) (maybe-coerce-temporal base-type (u.date/parse s))
    :else (throw (ex-info (str "Unsupported checkpoint type: " (pr-str base-type))
                          {:base-type base-type}))))

(declare ->instant)

(mu/defn- apply-lookback :- ::checkpoint-value
  "Push a checkpoint lower bound back by the lookback window (`value` `unit`s). Only supported
  for date and datetime checkpoint columns: time-only columns wrap at midnight, so a window
  behind the watermark is meaningless (and day-based units don't apply to them)."
  [checkpoint                      :- ::checkpoint-value
   column                          :- ::lib.schema.metadata/column
   {:keys [value unit] :as lookback} :- ::transforms-base.schema/lookback]
  (let [invalid! (fn [msg] (throw (ex-info msg {:transform-message msg, :lookback lookback})))]
    (cond
      (not (lib.types.isa/date-or-datetime? column))
      (invalid! (i18n/tru "A lookback window is only supported for date or datetime checkpoint columns."))

      (nil? unit)
      (invalid! (i18n/tru "A lookback window requires a unit."))

      (not (pos-int? value))
      (invalid! (i18n/tru "A lookback window requires a positive integer value."))

      :else
      (u.date/add checkpoint (keyword unit) (- value)))))

(mu/defn- checkpoint-compare :- :int
  "Compare two parsed checkpoint values. Temporal values compare as instants, since the stored
  watermark and a fresh QP max can parse to incomparable temporal classes."
  [base-type :- :keyword
   a         :- ::checkpoint-value
   b         :- ::checkpoint-value]
  (if (isa? base-type :type/Temporal)
    (compare (->instant a) (->instant b))
    (compare a b)))

(mu/defn- validate-incremental-source! :- :nil
  "Throws a user-facing error when an incremental transform can't compute its source range: a
  native query without a table variable to inject the filter into, or no checkpoint field
  selected."
  [{:keys [source] :as transform} :- ::transforms-base.schema/transform]
  (when (incremental-target? transform)
    (when (and (native-query-transform? transform)
               (not (some (fn [tag] (#{:table "table"} (:type tag)))
                          (lib/template-tags (:query source)))))
      (let [msg (i18n/tru (str "Incremental transform with a native query requires a table variable. "
                               "Please add a table variable to the query and update the checkpoint field."))]
        (throw (ex-info msg {:transform-message msg}))))
    (when-not (get-in source [:source-incremental-strategy :checkpoint-filter-field-id])
      (let [msg (i18n/tru (str "Incremental transform is enabled but no checkpoint field is selected. "
                               "Please select a checkpoint field in the transform settings."))]
        (throw (ex-info msg {:transform-message msg}))))))

(mu/defn- checkpoint-column :- ::lib.schema.metadata/column
  "The checkpoint column fetched from `metadata-provider`, validated to exist, be active, and have
  a type supported for incremental filtering."
  [metadata-provider          :- ::lib.schema.metadata/metadata-provider
   checkpoint-filter-field-id :- ::lib.schema.id/field]
  (let [column (lib.metadata/field metadata-provider checkpoint-filter-field-id)]
    (when (or (nil? column) (not (:active column)))
      (throw (ex-info "Checkpoint field does not exist or is not active"
                      {:checkpoint-filter-field-id checkpoint-filter-field-id})))
    (when-not (supported-checkpoint-column? column)
      (throw (ex-info (str "Checkpoint column '" (:name column) "' has unsupported type "
                           (pr-str (lib.types.isa/column-type column)) ". "
                           "Only numeric and temporal columns are supported for incremental filtering.")
                      {:column column})))
    column))

(mu/defn- inject-filters-into-table-tag :- :metabase.lib.schema/query
  "Inject `:source-filters` into the table template tag matching the checkpoint field's table.

   Instead of manually expanding {{tag}} to a subquery SQL string, this adds filter metadata
   to the template tag so the QP's existing pipeline handles substitution. The filters specify
   field-id-based comparisons (e.g. :> lo, :<= hi) that get rendered as a filtered subquery
   in `->replacement-snippet-info`."
  [query               :- :metabase.lib.schema/query
   source-range-params :- ::transforms-base.schema/source-range-params]
  (let [{:keys [checkpoint-filter-field-id lo hi column]} source-range-params
        table-id  (:table-id column)
        tag-name  (table-template-tag-name query table-id)
        _         (when-not tag-name
                    (throw (ex-info "No table variable found for checkpoint field's table"
                                    {:checkpoint-table-id table-id
                                     :template-tags       (lib/template-tags query)})))
        filters   (cond-> []
                    lo (conj {:field-id checkpoint-filter-field-id :op :> :value (:value lo)})
                    hi (conj {:field-id checkpoint-filter-field-id :op :<= :value (:value hi)}))]
    (lib.util/update-query-stage
     query 0
     update :template-tags
     (fn [template-tags]
       (mapv (fn [tag]
               (cond-> tag
                 (= (:name tag) tag-name)
                 (assoc :source-filters filters)))
             template-tags)))))

(mu/defn get-source-range-params :- [:maybe ::transforms-base.schema/source-range-params]
  "Returns information on the incremental range filters that ought to be applied to a source query.

  Returns a map:
   :column                     (the lib column value of the incremental filter column)
   :checkpoint-filter-field-id (the field ID of the checkpoint column)
   Range predicate terms (maps :type, :value), can be nil (in which case the filter clause should be omitted):
   :lo                         values in the source table must be > this :value.
   :hi                         values in the source table must be <= this :value.
   :rows-available             count of source rows in (lo, hi] from the same scan; nil if unavailable."
  [{:keys [source] :as transform} :- ::transforms-base.schema/transform]
  (let [{:keys [checkpoint-filter-field-id lookback]} (:source-incremental-strategy source)]
    (validate-incremental-source! transform)
    (when checkpoint-filter-field-id
      (let [{:keys [last_checkpoint_value]} (cond-> transform
                                              (full-incremental-run? transform)
                                              (assoc :last_checkpoint_value nil))
            db-id             (transforms-base.i/target-db-id transform)
            metadata-provider (lib-be/application-database-metadata-provider db-id)
            column            (checkpoint-column metadata-provider checkpoint-filter-field-id)
            base-type         (lib.types.isa/column-type column)
            ;; `checkpoint-lo` is the stored watermark; `lo` is the scan bound, pushed back by any lookback.
            checkpoint-lo     (when last_checkpoint_value (parse-checkpoint-value base-type last_checkpoint_value))
            lo                (cond-> checkpoint-lo
                                (and checkpoint-lo lookback) (apply-lookback column lookback))

            ;; Combine max + count in one scan: avoids a second round-trip and pins both
            ;; numbers to the same point-in-time view of the source.
            [max-value rows-available]
            (let [table-id          (:table-id column)
                  table-metadata    (lib.metadata/table metadata-provider table-id)
                  base-query        (lib/query metadata-provider table-metadata)
                  filtered-query    (if lo (lib/filter base-query (lib/> column lo)) base-query)
                  query             (-> (lib/aggregate (lib/append-stage filtered-query) (lib/max column))
                                        (lib/aggregate (lib/count)))
                  query-result      (qp/process-query query)
                  [mv cv]           (first (get-in query-result [:data :rows]))
                  cv                (some-> cv long)]
              ;; Some databases (e.g. ClickHouse) return the column type's default value (0, epoch, ...)
              ;; instead of NULL for `max()` over an empty relation when the column is non-nullable. Only
              ;; trust the max when the count from the same scan says there were rows, otherwise the
              ;; watermark would silently regress and the next run would reprocess already-seen rows.
              [(when-not (and cv (zero? cv)) mv) cv])

            ;; The new watermark, clamped to the stored one: with a lookback the scan starts behind
            ;; it, so an empty scan or a max() over only late rows must not regress `hi` — it would
            ;; slide further back on every run.
            hi
            (cond
              (some? max-value) (let [parsed-max (parse-checkpoint-value base-type max-value)]
                                  (if (and checkpoint-lo
                                           (neg? (checkpoint-compare base-type parsed-max checkpoint-lo)))
                                    checkpoint-lo
                                    parsed-max))
              checkpoint-lo     checkpoint-lo)]
        (cond-> {:column                     column
                 :checkpoint-filter-field-id checkpoint-filter-field-id
                 :lo                         (when lo {:value lo})
                 :hi                         (when (some? hi) {:value hi})}
          (some? rows-available) (assoc :rows-available rows-available))))))

(mu/defn preprocess-incremental-query :- :metabase.lib.schema/query
  "Add checkpoint filtering to a query for incremental execution.

   For native queries, injects `:source-filters` into the table template tag matching the checkpoint
   field's table. The QP's substitution pipeline renders these as a filtered subquery.
   For MBQL queries, adds filter clauses `WHERE checkpoint_column > lo AND checkpoint_column <= hi`.
   Returns the query unchanged when source-range-params is nil."
  [query               :- :metabase.lib.schema/query
   source-range-params :- [:maybe ::transforms-base.schema/source-range-params]]
  (if source-range-params
    (if (lib/native? query)
      ;; Native: inject source-filters into the table template tag — QP handles the rest
      (inject-filters-into-table-tag query source-range-params)
      ;; MBQL: add filter clauses
      (cond-> query
        (:lo source-range-params) (lib/filter 0 (lib/>  (:column source-range-params) (:value (:lo source-range-params))))
        (:hi source-range-params) (lib/filter 0 (lib/<= (:column source-range-params) (:value (:hi source-range-params))))))
    ;; No range params - return unchanged
    query))

(mu/defn validate-transform-query :- [:maybe [:map [:error :string]]]
  "Verifies that a query transform's query can actually be run as is.  Returns nil on success and an error map on failure."
  [{:keys [source]} :- ::transforms-base.schema/transform]
  (case (keyword (:type source))
    :query
    (try
      (qp.preprocess/preprocess (:query source))
      nil
      (catch Exception e
        (qp.catch-exceptions/exception-response e)))))

(mu/defn preprocess-source :- :metabase.lib.schema/query
  "The source query of `transform`, filtered to `source-range-params` when they are given, with remaps and the
  default row limit turned off, preprocessed."
  [{:keys [source] :as transform} :- ::transforms-base.schema/transform
   source-range-params            :- [:maybe ::transforms-base.schema/source-range-params]]
  (let [{:keys [query]} source]
    (assert (query-transform? transform))
    (-> query
        (preprocess-incremental-query source-range-params)
        massage-sql-query
        qp.preprocess/preprocess)))

(mu/defn compile-source :- ::qp.compile/compiled
  "Compile the source query of a transform to SQL, applying incremental filtering if required."
  [transform           :- ::transforms-base.schema/transform
   source-range-params :- [:maybe ::transforms-base.schema/source-range-params]]
  (qp.compile/compile-preprocessed (preprocess-source transform source-range-params)))

;;; ------------------------------------------------- Target Table Management -------------------------------------------------

(mu/defn target-table :- [:maybe :metabase.warehouse-schema.schema/table]
  "Load the `target` table of a transform from the database specified by `database-id`."
  [database-id :- [:maybe ::lib.schema.id/database]
   target      :- ::transforms-base.schema/synced-target
   & kv-args   :- [:* [:or :keyword :string :int :boolean]]]
  (when database-id
    (some-> (apply transforms-base.db/target-table database-id (:schema target) (:name target) kv-args)
            (t2/hydrate :db))))

(mu/defn target-table-exists? :- :boolean
  "Test if the target table of a transform already exists."
  [{:keys [target] :as transform} :- ::transforms-base.schema/transform]
  (let [db-id (transforms-base.i/target-db-id transform)
        {driver :engine :as database} (driver.u/lib-database db-id)]
    (driver/table-exists? driver database target)))

(defn planned-target-table-exists?
  "Test if the table `transform` would write to already exists. For a transform that hasn't
   been resolved for execution yet: on a workspaced database it writes to the workspace's
   remapped copy of its target, so that is the table checked, not the canonical one. Throws a
   400 on a workspace instance when the target database has no workspace schema."
  [transform]
  (if-let [db-id (transforms-base.i/target-db-id transform)]
    (target-table-exists? (update transform :target #(transforms-base.workspace-hooks/workspace-transform-target db-id %)))
    (target-table-exists? transform)))

(mu/defn resolve-workspace-target :- ::transforms-base.schema/transform
  "Rewrite `transform`'s `:target` to the table it writes to. On a workspaced database that is the
  workspace's copy, and the canonical target is kept as `:workspace-canonical-target`, with `:workspace-id`, so
  [[record-workspace-target-remapping!]] can record the remapping once the run's write returns. Records
  nothing itself. Unchanged off-workspace, or when the transform has no target database. Throws a
  400 on a workspace instance when the target database has no workspace schema."
  [transform :- ::transforms-base.schema/transform]
  (if-let [db-id (transforms-base.i/target-db-id transform)]
    (let [canonical    (:target transform)
          ;; before the target, so that a workspace that changes between the two reads counts as changed
          workspace-id (transforms-base.workspace-hooks/worktree-workspace-id db-id)
          rewritten    (transforms-base.workspace-hooks/workspace-transform-target db-id canonical)]
      (cond-> (assoc transform :target rewritten)
        (not= rewritten canonical) (assoc :workspace-canonical-target canonical
                                          :workspace-id               workspace-id)))
    transform))

(defn- call-in-unchanged-workspace
  "Call `thunk`, which records in the app DB what a run of `transform` wrote, and return its value. Throws a 409, and
  records nothing, when the remote sync worktree's workspace that [[resolve-workspace-target]] gave the run has changed
  since."
  [transform thunk]
  (if (:workspace-canonical-target transform)
    (transforms-base.workspace-hooks/do-in-unchanged-workspace (transforms-base.i/target-db-id transform)
                                                               (:workspace-id transform)
                                                               thunk)
    (thunk)))

(mu/defn record-workspace-target-remapping! :- :nil
  "Record the workspace `TableRemapping` for a transform whose target [[resolve-workspace-target]]
  rewrote to a workspace copy. The post-run sync in [[complete-execution!]] syncs the canonical table, and
  reads the workspace copy's metadata through it. A no-op for a transform that wasn't rewritten. Throws a 409, and
  records nothing, when the remote sync worktree's workspace that the run wrote to has changed since."
  [transform :- ::transforms-base.schema/transform]
  (when-let [canonical (:workspace-canonical-target transform)]
    (let [db-id (transforms-base.i/target-db-id transform)]
      (call-in-unchanged-workspace
       transform #(transforms-base.workspace-hooks/record-workspace-target-remapping! db-id canonical))))
  nil)

(mu/defn save-run-watermark! :- :nil
  "[[save-watermark!]] for a run of `transform` that wrote its rows. Throws, and saves nothing, when the remote sync
  worktree's workspace that the run wrote to has changed since: the next run then has no copy to append to."
  [transform           :- ::transforms-base.schema/transform
   source-range-params :- [:maybe ::transforms-base.schema/source-range-params]]
  (call-in-unchanged-workspace transform #(save-watermark! (:id transform) source-range-params))
  nil)

(mu/defn renew-workspace-copy! :- :nil
  "Make the remote sync worktree this thread works in read nothing that was cached before now from its recorded copy of
  the target of `transform`. Does nothing for a transform that [[resolve-workspace-target]] did not rewrite. Logs a
  failure rather than throwing it, since the run has written its rows, or has an error of its own."
  [transform :- ::transforms-base.schema/transform]
  (when-let [canonical (:workspace-canonical-target transform)]
    (try
      (transforms-base.workspace-hooks/renew-worktree-copy! (transforms-base.i/target-db-id transform) canonical)
      (catch Throwable t
        (log/warnf t "Failed to renew the record of the copy that transform %s wrote: %s"
                   (:id transform) (ex-message t)))))
  nil)

(defn- canonicalize-target
  "If `target` is workspace-rewritten (i.e. its `(schema, name)` matches the
   to-side of an active TableRemapping for `db-id`), return `target` with
   `:schema` and `:name` swapped back to canonical. Else return `target`
   unchanged. The transform pipeline mutates `:target.schema` to the workspace
   output schema in `metabase.transforms.execute/resolve-target` so writes
   land in isolation; `:model/Table` rows must stay at the canonical schema,
   so we invert here.

   `canonical-schema+name` returns a `{:db :schema :name}` map with slot
   values already normalized to `:model/Table` row vocabulary (nil for
   engines that don't emit a slot, string otherwise) — directly usable as a
   Table-row predicate without further translation."
  [db-id target]
  (let [lookup-spec {:db (:db target) :schema (:schema target) :name (:name target)}]
    (if-let [{:keys [db schema name]} (ws.table-remapping/canonical-schema+name db-id lookup-spec)]
      (assoc target :db db :schema schema :name name)
      target)))

(mu/defn- sync-table!
  ([database :- ::lib.schema.metadata/database
    target   :- ::transforms-base.schema/synced-target]
   (sync-table! database target nil))
  ([database          :- ::lib.schema.metadata/database
    target            :- ::transforms-base.schema/synced-target
    {:keys [create?]} :- [:maybe [:map {:closed true} [:create? {:optional true} :boolean]]]]
   (let [target (canonicalize-target (:id database) target)]
     (when-let [table (or (target-table (:id database) target)
                          (when create?
                            (sync/create-table! database (select-keys target [:schema :name :data_source :data_authority :is_writable]))))]
       ;; If the table has nil schema, check if the physical table actually lives under
       ;; the driver's default schema. If so, fix the Table record before syncing.
       (let [table (if (nil? (:schema table))
                     (if-let [actual-schema (resolve-nil-schema (:engine database) database table)]
                       (do (table/update-tables! [{:id (:id table) :schema actual-schema}])
                           (-> (transforms-base.db/table (:id table))
                               (t2/hydrate :db)))
                       table)
                     table)]
         (sync/sync-table! table)
         table)))))

(def ^:private computed-marks
  "The columns of a Table that say that it is the output of a transform."
  {:data_authority :computed, :data_source :metabase-transform, :is_writable false})

(mu/defn activate-table-and-mark-computed!
  "Activate the Table of `target` in `database` in the app db, and mark it as the output of a transform when it is new,
  or was inactive with no data authority, as the row is that a remote sync worktree's run made for its copy."
  [database :- ::lib.schema.metadata/database
   target   :- ::transforms-base.schema/transform-target]
  (when-let [table (sync-table! database (merge target computed-marks) {:create? true})]
    (when-not (:active table)
      (table/update-tables! [(merge {:id (:id table) :active true}
                                    (when (= :unconfigured (:data_authority table))
                                      computed-marks))]))
    table))

(mu/defn sync-target!
  "Sync target of a transform"
  [target   :- ::transforms-base.schema/transform-target
   database :- ::lib.schema.metadata/database]
  ;; sync the new table (note that even a failed sync status means that the execution succeeded)
  (log/info "Syncing target" (pr-str target) "for transform")
  (activate-table-and-mark-computed! database target))

(mu/defn deactivate-table! :- :nil
  "Deactivate table for `target` in `database` in the app db."
  [database :- ::lib.schema.metadata/database
   target   :- ::transforms-base.schema/transform-target]
  (when-let [table (sync-table! database target)]
    (table/update-tables! [{:id (:id table) :active false}])
    nil))

(defn- isolated-drop-target
  "Resolve `target` to the physical warehouse table to drop.

  A `table_remapping` row for the target decides the table whenever one exists, in workspace mode
  or outside it: the drop names the copy the row records, the table reads of the target go to. The
  hook is then not called.

  With no row, [[transforms-base.workspace-hooks/workspace-transform-target]] decides. For a
  database with a workspace schema it returns the copy the transform would write to (a transform
  whose runs all failed has no row, but may have left a copy behind). The workspace user can only
  DROP inside the workspace schema, so the drop must name the copy. The hook throws a 409 when
  another target's row already holds that copy name, and nothing is dropped. For a database with
  no workspace schema (outside workspace mode, or not in the workspace config) it returns `target`
  unchanged when workspace mode is off, and the drop names the canonical table. When workspace mode
  is on, it throws a 400 and nothing is dropped.

  The workspace schema is in `:schema` for schema-based drivers and in `:db` for MySQL; collapse
  to the single `:schema` slot the driver drop path qualifies on."
  [db-id target]
  (let [lookup-spec {:db (:db target) :schema (:schema target) :name (:name target)}
        copy        (or (ws.table-remapping/workspace-remap-schema+name db-id lookup-spec)
                        (transforms-base.workspace-hooks/workspace-transform-target db-id target))]
    (if (= copy target)
      target
      (assoc target :schema (or (:schema copy) (:db copy)) :name (:name copy)))))

(mu/defn delete-target-table! :- :nil
  "Drop a transform's output table on the write connection and deactivate its app-db Table row. Refused in a remote sync
  worktree other than the default one, where only a transform run gets a write connection.

  [[isolated-drop-target]] resolves the canonical `:target` to the table to drop. A
  `table_remapping` row for the target decides it whenever one exists, in workspace mode or
  outside it. With no row, the drop names the workspace copy for a database with a workspace
  schema, and throws a 409 when another target's row already holds that copy name. For a database
  with no workspace schema (outside workspace mode, or not in the workspace config), it names the
  canonical table when workspace mode is off, and throws a 400 when workspace mode is on. A throw
  leaves the warehouse and the app-db Table row unchanged.

  The app-db Table row to deactivate is the canonical `:target`, since that is what sync
  surfaces. It is deactivated when the drop names the canonical table, and when a
  `table_remapping` row records the copy the row stands in for. With no such row (every run
  failed), for a database with a workspace schema, the Table row is the live canonical warehouse
  table, which the drop did not touch, so it stays active."
  [{:keys [id target], :as transform} :- ::transforms-base.schema/transform]
  (when target
    (let [database-id (transforms-base.i/target-db-id transform)]
      (when database-id
        (if-let [{driver :engine :as database} (when (transforms-base.db/database-exists? database-id)
                                                 (driver.u/lib-database database-id))]
          (let [target      (update target :type keyword)
                drop-target (isolated-drop-target database-id target)]
            (driver.conn/with-write-connection
              (driver/drop-transform-target! driver database drop-target))
            (if (or (= drop-target target)
                    (ws.table-remapping/workspace-remap-schema+name
                     database-id {:db (:db target) :schema (:schema target) :name (:name target)}))
              (do (log/info "Deactivating  target " (pr-str target) "for transform" id)
                  (deactivate-table! database target))
              (log/infof "Not deactivating target %s for transform %d: no remapping records a workspace copy behind it"
                         (pr-str target) id)))
          (log/warnf "Skipping drop of transform target %s for transform %d: database %d not found"
                     (pr-str target) id database-id))))))

(mu/defn delete-target-table-by-id! :- :nil
  "Delete the target table of the transform specified by `transform-id`."
  [transform-id :- ::lib.schema.id/transform]
  (delete-target-table! (transforms-base.db/transform transform-id)))

;;; ------------------------------------------------- Table DDL -------------------------------------------------

(mr/def ::column-definition
  [:map {:closed true}
   [:name :string]
   [:type ::lib.schema.common/base-type]
   [:nullable? {:optional true} :boolean]
   [:database-type {:optional true} [:maybe :string]]])

(mr/def ::table-definition
  [:map {:closed true}
   [:name :keyword]
   [:columns [:sequential ::column-definition]]
   [:primary-key {:optional true} [:sequential :string]]
   ;; Inline indexes to apply at table creation (e.g. a Redshift sortkey). Passed through to `create-table!`;
   ;; drivers that don't inline anything ignore it. Populated from a transform's declared indexes by the manager.
   [:indexes {:optional true} [:sequential ::indexes.schema/index-structured]]])

(mu/defn create-table-from-schema!
  "Create a table from a table-schema"
  [driver :- :keyword
   database-id :- pos-int?
   table-schema :- ::table-definition]
  (let [{:keys [columns] table-name :name} table-schema
        column-definitions (mapv (fn [{:keys [name type database-type]}]
                                   (let [db-type (if database-type
                                                   [[:raw database-type]]
                                                   (try
                                                     (driver/type->database-type driver type)
                                                     (catch IllegalArgumentException _
                                                       (log/warnf "Couldn't determine database type for type %s, fallback to Text" type)
                                                       (driver/type->database-type driver :type/Text))))]
                                     [name db-type]))
                                 columns)
        opts (select-keys table-schema [:primary-key :indexes])]
    (log/infof "Creating table %s with %d columns" table-name (count columns))
    (driver/create-table! driver database-id table-name column-definitions opts)))

(mu/defn drop-table! :- :nil
  "Drop a table in the database."
  [driver      :- :keyword
   database-id :- ::lib.schema.id/database
   table-name  :- :keyword]
  (log/infof "Dropping table %s" table-name)
  (driver/drop-table! driver database-id table-name)
  nil)

(mu/defn rename-tables! :- :nil
  "Rename multiple tables atomically within a transaction using the new driver/rename-tables method.
   This is a simpler, composable operation that only handles renaming."
  [driver      :- :keyword
   database-id :- ::lib.schema.id/database
   rename-map  :- [:map-of (ms/InstanceOfClass Keyword) (ms/InstanceOfClass Keyword)]]
  (log/infof "Renaming tables: %s" (pr-str rename-map))
  (driver/rename-tables! driver database-id rename-map)
  nil)

;;; ------------------------------------------------- Post-Execution Completion -------------------------------------------------

(mu/defn- mark-index-failed! :- [:maybe :int]
  "Best-effort: flag the request for `index` (located by its canonical name) failed, with the error message."
  [transform-id :- [:maybe ::lib.schema.id/transform]
   index        :- ::indexes.schema/index-structured
   t            :- (ms/InstanceOfClass Throwable)]
  (when transform-id
    (table-index/mark-table-index-failed! transform-id (reconcile/index-name index) (ex-message t))))

(mu/defn- apply-standalone-indexes!
  "Create the target's `:standalone` indexes as separate DDL, now that the table exists. `:inline` kinds render at
  table creation, so they're filtered out here. Each create uses `:if-not-exists`, so re-applying is a no-op. On a
  per-index DDL throw, marks the request failed (when `:transform-id` is set) and re-throws."
  [database                                               :- ::lib.schema.metadata/database
   {:keys [indexes schema transform-id] table-name :name} :- ::transforms-base.schema/indexed-target]
  (let [driver     (:engine database)
        methods    (driver/supported-index-methods driver database)
        standalone (filter #(= :standalone (get-in methods [(:kind %) :lifecycle])) indexes)]
    (when (seq standalone)
      (let [conn-spec (driver/connection-spec driver database)]
        (doseq [index standalone]
          (try
            ;; Force the canonical name so the DDL matches the stored `index_name` / match key.
            (driver/execute-raw-queries! driver conn-spec
                                         (driver/compile-create-index driver schema table-name
                                                                      (assoc index
                                                                             :if-not-exists true
                                                                             :name (reconcile/index-name index))))
            (catch Throwable t
              (mark-index-failed! transform-id index t)
              (throw t))))))))

(mu/defn apply-target-indexes! :- :nil
  "Apply the target's standalone indexes, on full-create runs only (a `:table` run or a full-reset incremental run
  recreates the table; appends keep the live table and its indexes). Runs before the run is marked succeeded, so a
  failure fails the run record."
  [transform :- ::transforms-base.schema/transform]
  (when (and (seq (:indexes (:target transform)))
             (full-create-run? transform))
    (let [database (driver.u/lib-database (transforms-base.i/target-db-id transform))]
      (apply-standalone-indexes! database (assoc (:target transform) :transform-id (:id transform))))))

(mu/defn- apply-index-outcomes! :- :nil
  "Write a [[reconcile/classify-index-outcomes]] result back: drop the removed rows, and move the rest to their new
  status (one update per outcome), keeping `error_message` in step with the transition."
  [by-outcome :- [:map-of [:enum :succeeded :failed :delete-pending :delete-row] [:sequential ::indexes.schema/table-index]]]
  (doseq [[status rows] by-outcome]
    (if (= :delete-row status)
      (table-index/delete-table-indexes! (map :id rows))
      (table-index/mark-table-indexes-executed! (map :id rows)
                                                (cond-> {:status status}
                                                  (= status :succeeded)
                                                  (assoc :error_message nil)
                                                  (= status :failed)
                                                  (assoc :error_message "Index was not found on the target table after the transform ran."))))))

(mu/defn- mark-indexes-unverifiable! :- :nil
  "Fail the still-running `managed` requests with the driver's reason when the warehouse read that verification needs
  has failed. Only running rows change, so the run's generic `finally` backstop finds nothing left to relabel."
  [driver     :- :keyword
   managed    :- [:sequential ::indexes.schema/table-index]
   schema     :- [:maybe :string]
   table-name :- :string
   t          :- (ms/InstanceOfClass Throwable)]
  (log/warnf "verify-managed-indexes!: could not read indexes for %s.%s: %s" schema table-name (ex-message t))
  (table-index/mark-unverified-running-indexes-failed!
   (into #{} (map :id) managed)
   (str "Couldn't read the table's indexes to verify this one: " (reconcile/driver-error-message driver t)))
  nil)

(mu/defn verify-managed-indexes! :- :nil
  "Reconcile each index request against what's physically in the warehouse and set its `:status`.
  Only runs on full-create runs (same guard as [[apply-target-indexes!]])."
  [transform :- ::transforms-base.schema/transform]
  (when (full-create-run? transform)
    (let [target  (:target transform)
          managed (if (contains? target :index-request-ids)
                    (table-index/select-for-verification (:id transform) (:index-request-ids target))
                    (table-index/select-for-transform (:id transform)))]
      (when-let [managed (seq managed)]
        (let [database (driver.u/lib-database (transforms-base.i/target-db-id transform))
              {:keys [schema] table-name :name} (:target transform)]
          (when-some [warehouse-indexes (try
                                          (reconcile/fetch-warehouse-indexes database schema table-name)
                                          (catch Exception e
                                            (mark-indexes-unverifiable! (:engine database) managed schema table-name e)
                                            nil))]
            (apply-index-outcomes!
             (reconcile/classify-index-outcomes managed (reconcile/warehouse-key-set warehouse-indexes)))))))))

(defn- canonical-sync-target
  "The target [[complete-execution!]] syncs. For a workspace-rewritten transform that is the canonical target the run
   recorded at its start. The remap row maps the written copy back to the canonical table in `:model/Table` row
   vocabulary (nil `:db` and `:schema` on MySQL, whose Table rows carry neither). When the row is gone, the recorded
   canonical target is used as it is, and the written copy is never synced."
  [db-id {:keys [target] canonical :workspace-canonical-target}]
  (if canonical
    (let [row-target (canonicalize-target db-id target)]
      (if (= row-target target)
        canonical
        (merge canonical (select-keys row-target [:db :schema :name]))))
    target))

(defn- record-worktree-copy!
  "Record the copy that a run of `transform` wrote to `database` in the remote sync worktree this thread works in, which
  has a workspace of its own for it, and return the shared Table row of its target. Records nothing, and returns nil,
  when that workspace has changed since the run began."
  [transform database]
  (sync/record-worktree-copy!
   database
   (canonical-sync-target (:id database) transform)
   (fn [save-records!]
     (try
       (call-in-unchanged-workspace transform save-records!)
       true
       (catch ExceptionInfo e
         (when-not (= 409 (:status-code (ex-data e)))
           (throw e))
         (log/warnf "The copy that transform %s wrote is not recorded: %s" (:id transform) (ex-message e))
         false)))))

(mu/defn record-copy-of-failed-run! :- :nil
  "Record, in a remote sync worktree with a workspace of its own, the copy as a failed or canceled run of `transform`
  left it, so that the worktree does not list the columns, or offer the values, of the copy before it. Does nothing in
  any other case, or when the worktree has no remapping of the target. Logs a failure rather than throwing it, since the
  run has an error of its own."
  [transform :- ::transforms-base.schema/transform]
  (when (:workspace-canonical-target transform)
    (try
      (let [database (driver.u/lib-database (transforms-base.i/target-db-id transform))]
        (when (driver.conn/connection-worktree-id database)
          (record-worktree-copy! transform database)))
      (catch Throwable t
        (log/warnf t "Failed to record the copy that the failed run of transform %s left: %s"
                   (:id transform) (ex-message t)))))
  nil)

(mu/defn complete-execution! :- :nil
  "Post-processing steps after a transform has been executed successfully.

   Performs:
   - Sync target table to AppDB
   - Set `target_table_id` on the transform
   - Publish Metabase events (unless `:publish-events?` is false)

   This is called after the core execution completes. Callers that use
   `run-cancelable-transform!` should call this AFTER `succeed-started-run!`
   to preserve the correct order of operations. (Standalone indexes are applied earlier, by
   `apply-target-indexes!`, so a failure there still fails the run.)"
  [transform :- ::transforms-base.schema/transform
   opts      :- [:maybe ::transforms-base.schema/execute-base-options]]
  (let [{:keys [target]} transform
        {:keys [publish-events?]
         :or   {publish-events? true}} opts
        db-id (transforms-base.i/target-db-id transform)
        database (driver.u/lib-database db-id)
        ;; Sync the canonical target the run recorded at its start, not the workspace copy mapped back through the
        ;; remap row: a schema change may have deleted that row since the run recorded it.
        ;; In a worktree with connection details of its own for the database, the run wrote the worktree's copy, which
        ;; sync, with the Database's own details, does not see: record the copy for that worktree instead.
        table       (if (driver.conn/connection-worktree-id database)
                      (record-worktree-copy! transform database)
                      (sync-target! (canonical-sync-target db-id transform) database))]
    ;; Sync target table and set target_table_id on transform
    (when table
      (update-transform! (:id transform) {:target_table_id (:id table)}))
    ;; ANALYZE the target before the run is observable, so dependents don't plan on stale stats.
    ;; Best-effort: a stats failure shouldn't fail an otherwise-successful run.
    (try
      (driver/refresh-table-stats! (:engine database) database (:schema target) (:name target)
                                   (keyword (:type target)))
      (catch Throwable t
        (log/warnf "refresh-table-stats! failed for %s.%s: %s" (:schema target) (:name target) (ex-message t))))
    ;; Publish event after sync so the table exists in AppDB.
    (when publish-events?
      (events/publish-event! :event/transform-run-complete
                             {:object {:db-id          db-id
                                       :table-id       (:id table)
                                       :transform-id   (:id transform)
                                       :transform-type (keyword (:type target))
                                       :output-schema  (:schema target)
                                       :output-table   (qualified-table-name (:engine database) target)}}))
    nil))

(mu/defn output-table :- [:maybe :metabase.warehouse-schema.schema/table]
  "Return the output table created by a transform, looked up via its stored `target_table_id`."
  [transform :- ::transforms-base.schema/transform]
  (transforms-base.db/table-for-transform (:id transform)))

(mu/defn merge-target-unique-key :- [:maybe [:sequential :string]]
  "Physical column names of a transform's `merge` unique key, or nil when the target isn't a merge target."
  [transform :- ::transforms-base.schema/transform]
  (when (merge-target? transform)
    (not-empty (mapv :name (get-in transform [:target :target-incremental-strategy :unique-key])))))

(mu/defn target-column-names :- [:maybe [:sequential :string]]
  "Physical column names of a transform's synced target table, ordered by position, or nil."
  [transform :- ::transforms-base.schema/transform]
  (when-let [table (output-table transform)]
    (not-empty (transforms-base.db/active-field-names-for-table (:id table)))))

(mu/defn validate-merge-unique-key! :- [:maybe [:sequential :string]]
  "Throws if any of `unique-key` is not present in `columns`. Returns `unique-key`."
  [unique-key :- [:maybe [:sequential :string]]
   columns    :- [:maybe [:sequential :string]]]
  (when-let [missing (not-empty (remove (set columns) unique-key))]
    (let [msg (i18n/tru "Merge unique key references columns not present in the target: {0}"
                        (str/join ", " missing))]
      (throw (ex-info msg {:transform-message msg}))))
  unique-key)
;;; ------------------------------------------------- Source Table Schemas -------------------------------------------------

;;; ------------------------------------------------- Source Table Resolution -------------------------------------------------

(def ^:private ^:const batch-lookup-chunk-size
  "Maximum number of table refs to query at once to avoid SQL query size limits."
  100)

(mu/defn batch-lookup-table-ids :- [:maybe [:map-of [:tuple ms/PositiveInt [:maybe :string] :string] ::lib.schema.id/table]]
  "Batch lookup table IDs from ref maps. Returns {[db_id schema name] -> table_id}.
  Queries the exact conjunction of each [database_id, schema, table] triple rather than
  a Cartesian product of all values. Uses chunking to avoid query size limits."
  [refs :- [:maybe [:sequential ::source-table-entry]]]
  (when (seq refs)
    (let [unique-refs (distinct (map (juxt :database_id :schema :table) refs))
          fetch-batch (fn [batch]
                        (into {}
                              (map (juxt (juxt :db_id :schema :name) :id))
                              (transforms-base.db/table-refs-matching batch)))]
      (into {} (mapcat fetch-batch) (partition-all batch-lookup-chunk-size unique-refs)))))

(mu/defn- source-table-ref->key :- [:tuple [:maybe :int] [:maybe :string] [:maybe :string]]
  "Convert a source table ref map to a lookup key [db_id schema name]."
  [{:keys [database_id schema table]} :- ::source-table-entry]
  [database_id schema table])

(mu/defn- missing-table-id? :- :boolean
  "Returns true if `v` is a source table ref map that needs table_id lookup."
  [v :- ::source-table-entry]
  (and (map? v) (nil? (:table_id v))))

(mr/def ::source-table-entry
  "A source table entry in the array format. Combines alias with table reference. Callers may supply just
  `:table_id` (looked up to fill in `:database_id`/`:schema`/`:table`) or just
  `:database_id`/`:schema`/`:table` (looked up to fill in `:table_id`), so only `:alias` is required."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:alias :string]
   [:database_id {:optional true} [:maybe ::lib.schema.id/database-or-older-export-id]]
   [:schema {:optional true} [:maybe :string]]
   [:table {:optional true} :string]
   [:table_id {:optional true} [:maybe ::lib.schema.id/table-or-older-export-id]]])

(mu/defn normalize-source-tables :- [:sequential ::source-table-entry]
  "Normalize source-table entries by enriching them with full metadata.
  For entries with only :table_id, looks up :database_id/:schema/:table.
  For entries with only :database_id/:schema/:table, looks up :table_id.
  Throws if an integer table ID references a non-existent table.
  Map refs with non-existent tables get nil table_id (resolved later at execute time)."
  [source-tables :- [:sequential ::source-table-entry]]
  (let [;; Entries that have table_id but lack table metadata need lookup
        needs-metadata   (filter (fn [e] (and (:table_id e) (not (:table e)))) source-tables)
        int-id->metadata (when (seq needs-metadata)
                           (let [ids (into #{} (map :table_id) needs-metadata)]
                             (into {}
                                   (map (juxt :id (fn [{:keys [db_id schema name]}]
                                                    {:database_id db_id :schema schema :table name})))
                                   (transforms-base.db/table-refs ids))))
        missing-ids      (when (seq needs-metadata)
                           (let [ids (into #{} (map :table_id) needs-metadata)]
                             (remove (or int-id->metadata {}) ids)))
        refs-needing-id  (filter missing-table-id? source-tables)
        ref-lookup       (or (batch-lookup-table-ids refs-needing-id) {})]
    (when (seq missing-ids)
      (throw (ex-info (str "Tables not found for ids: " (str/join ", " (sort missing-ids)))
                      {:table_ids (vec missing-ids)})))
    (mapv (fn [entry]
            (cond
              ;; Has table_id but no table metadata — enrich from DB
              (and (:table_id entry) (not (:table entry)))
              (merge (int-id->metadata (:table_id entry)) entry)

              ;; Has table metadata but no table_id — look it up. Leaves :table_id nil if the
              ;; referenced table doesn't exist yet; resolved later at execute time.
              (missing-table-id? entry)
              (assoc entry :table_id (ref-lookup (source-table-ref->key entry)))

              ;; Already fully populated
              :else entry))
          source-tables)))

(mu/defn resolve-source-tables :- [:sequential ::source-table-entry]
  "Resolve source-table entries to entries with :table_id filled in. Throws if any table not found.
  For execute time — all entries must resolve to valid table IDs."
  [source-tables :- [:sequential ::source-table-entry]]
  (let [needs-lookup (filter missing-table-id? source-tables)
        lookup       (or (batch-lookup-table-ids needs-lookup) {})
        resolved     (mapv (fn [entry]
                             (let [table-id (or (:table_id entry) (lookup (source-table-ref->key entry)))]
                               (assoc entry :table_id table-id)))
                           source-tables)
        unresolved   (filter #(nil? (:table_id %)) resolved)]
    (when (seq unresolved)
      (throw (ex-info (str "Tables not found: " (str/join ", " (map (fn [{:keys [schema table]}]
                                                                      (if schema
                                                                        (str schema "." table)
                                                                        table))
                                                                    unresolved)))
                      {:unresolved unresolved
                       :transform-message "Input table not found"})))
    resolved))

(mu/defn source-tables-map->vec :- [:sequential ::source-table-entry]
  "Convert map format `{alias -> value}` to vec format `[{:alias alias ...}]`.
  Handles both int values (`{alias: table_id}`) and ref map values (`{alias: {:database_id ...}}`.
  Accepts both keyword and string keys for alias.
  Enriches entries with full metadata via [[normalize-source-tables]]."
  [m :- [:map-of :string
         [:or :int
          [:map {:closed true}
           [:database_id {:optional true} [:maybe :int]]
           [:schema      {:optional true} [:maybe :string]]
           [:table       {:optional true} [:maybe :string]]
           [:table_id    {:optional true} [:maybe :int]]]]]]
  (normalize-source-tables
   (mapv (fn [[alias v]]
           (if (int? v)
             {:alias (name alias) :table_id v}
             (assoc v :alias (name alias))))
         m)))

(def keyword-type-dispatch
  "Dispatch function for malli :multi schemas that dispatch on `(keyword (:type m))`."
  (comp keyword :type))

;;; ------------------------------------------------- Timestamp Helpers -------------------------------------------------

(mu/defn ->instant :- [:maybe (ms/InstanceOfClass Instant)]
  "Convert a temporal value `t` to an Instant in the system timezone."
  [t :- [:maybe ::transforms-base.schema/instantable]]
  (when t
    (condp instance? t
      Instant        t
      Date           (.toInstant ^Date t)
      OffsetDateTime (.toInstant ^OffsetDateTime t)
      ZonedDateTime  (.toInstant ^ZonedDateTime t)
      LocalDateTime  (recur (.atZone ^LocalDateTime t (t/zone-id)))
      String         (recur (u.date/parse t))
      LocalTime      (recur (.atDate ^LocalTime t (t/local-date)))
      OffsetTime     (recur (.atDate ^OffsetTime t (t/local-date)))
      LocalDate      (recur (.atStartOfDay ^LocalDate t))
      (throw (ex-info (str "Cannot convert temporal " t " of type " (type t) " to an Instant")
                      {:temporal t})))))

(mu/defn utc-timestamp-string :- :string
  "Convert the timestamp `t` to a UTC ISO-8601 string."
  [t :- ::transforms-base.schema/instantable]
  (-> t ->instant str))

(mu/defn localize-run-timestamps :- [:maybe ::transforms-base.schema/presented-run]
  "Convert the timestamps of a `run` to ISO strings in UTC."
  [run :- [:maybe ::transforms-base.schema/run]]
  (-> run
      (u/update-some :start_time utc-timestamp-string)
      (u/update-some :end_time   utc-timestamp-string)))

(mu/defn present-run :- [:maybe ::transforms-base.schema/presented-run]
  "Prepare a transform run for an API response: localize its timestamps and drop internal-only fields."
  [run :- [:maybe ::transforms-base.schema/run]]
  (-> run
      localize-run-timestamps
      (dissoc :last_heartbeat)))

;;; ------------------------------------------------- Filter Transforms -------------------------------------------------

(mr/def ::filterable-row
  "A row the run filters read: a transform, or a transform job with its tags and runs."
  [:or
   ::transforms-base.schema/transform
   [:merge
    :metabase.transforms.schema/transform-job
    [:map {:closed true}
     [:tag_ids  {:optional true} [:maybe [:sequential ms/PositiveInt]]]
     [:last_run {:optional true} [:maybe ::transforms-base.schema/run]]
     [:next_run {:optional true} [:maybe ::transforms-base.schema/run]]]]])

(mu/defn- matching-timestamp? :- [:maybe :boolean]
  [job                :- ::filterable-row
   field-path         :- [:sequential :keyword]
   {:keys [start end]} :- [:map {:closed true}
                           [:start {:optional true} [:maybe :string]]
                           [:end   {:optional true} [:maybe :string]]]]
  (when-let [^Instant field-instant (->instant (get-in job field-path))]
    (let [parse #(-> % u.date/parse ->instant)]
      ;; logic here is to find when it's not matching and invert this
      (not (or (and start (.isBefore field-instant (parse start)))
               (and end   (.isAfter field-instant (parse end))))))))

(mu/defn ->date-field-filter-xf :- ifn?
  "Returns an xform for a date filter."
  [field-path   :- [:sequential :keyword]
   filter-value :- [:maybe :string]]
  (if-let [range (some-> filter-value (params.dates/date-string->range {:inclusive-end? false}))]
    (filter #(matching-timestamp? % field-path range))
    identity))

(mu/defn ->status-filter-xf :- ifn?
  "Returns an xform for a transform run status filter."
  [field-path :- [:sequential :keyword]
   statuses   :- [:maybe [:sequential [:or :string :keyword]]]]
  (if-let [statuses (->> statuses (map keyword) set not-empty)]
    (filter #(statuses (get-in % field-path)))
    identity))

(mu/defn ->tag-filter-xf :- ifn?
  "Returns an xform for a transform tag filter."
  [field-path :- [:sequential :keyword]
   tag-ids    :- [:maybe [:sequential :int]]]
  (if-let [tag-ids (-> tag-ids set not-empty)]
    (filter #(some tag-ids (get-in % field-path)))
    identity))

;;; ------------------------------------------------- Misc -------------------------------------------------

(mu/defn is-temp-transform-table? :- [:maybe :boolean]
  "Return true when `table` matches the transform temporary table naming pattern."
  [table :- :metabase.warehouse-schema.schema/table]
  (when-let [table-name (:name table)]
    (str/starts-with? (u/lower-case-en table-name) transform-temp-table-prefix)))

(mu/defn throw-if-db-routing-enabled! :- :nil
  "Throws if the database has routing enabled. Call before any driver operations to get a
   clear error message rather than a confusing driver-level failure."
  [transform :- ::transforms-base.schema/transform
   database  :- ::lib.schema.metadata/database]
  (when (database-routing/db-routing-enabled? database)
    (throw (ex-info (i18n/tru "Failed to run the transform ({0}) because the database ({1}) has database routing turned on. Running transforms on databases with db routing enabled is not supported."
                              (:name transform)
                              (:name database))
                    {:driver (:engine database), :database database}))))
