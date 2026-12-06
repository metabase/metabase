(ns metabase.transforms-base.query
  "Base query transform execution - core logic without transform_run tracking.

   This namespace handles MBQL/native query transform execution and returns
   results in memory rather than writing to transform_run rows."
  (:require
   [clojure.string :as str]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.indexes.schema :as indexes.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.common :as schema.common]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms-base.schema :as transforms-base.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms-base.workspace-hooks :as transforms-base.workspace-hooks]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------- Interface Implementations -------------------------------------------------

(defmethod transforms-base.i/source-db-id :query
  [transform]
  (-> transform :source :query :database))

(defmethod transforms-base.i/target-db-id :query
  [transform]
  ;; For query transforms, the target needs to match the source, so use the query as the source of truth.
  (or (-> transform :source :query :database)
      ;; Fallback to using a configured value.
      (get-in transform [:target :database])
      (:target_db_id transform)))

;;; ------------------------------------------------- Schemas -------------------------------------------------

(mr/def ::transform-details
  [:map
   [:transform-type [:enum {:decode/normalize schema.common/normalize-keyword} :table :table-incremental]]
   [:conn-spec :any]
   [:query ::qp.compile/compiled]
   [:output-table [:keyword {:decode/normalize schema.common/normalize-keyword}]]
   ;; Declared target indexes. `compile-transform` inlines the ones it can into the CTAS (e.g. Redshift SORTKEY,
   ;; ClickHouse ORDER BY); the rest are created standalone.
   [:indexes {:optional true} [:sequential ::indexes.schema/index-structured]]])

(mr/def ::transform-opts
  [:map
   [:overwrite? :boolean]])

;;; ------------------------------------------------- Helpers -------------------------------------------------

(mu/defn- transform-opts :- [:or
                             [:map {:closed true} [:overwrite? :boolean]]
                             [:map {:closed true}
                              [:merge [:map {:closed true}
                                       [:unique-key [:maybe [:sequential :string]]]
                                       [:columns    [:maybe [:sequential :string]]]]]]
                             [:map {:closed true}]]
  [transform-type :- [:enum :table :table-incremental]
   transform      :- ::transforms-base.schema/transform]
  (case transform-type
    :table {:overwrite? true}
    :table-incremental
    (if (transforms-base.u/merge-target? transform)
      (let [unique-key (transforms-base.u/merge-target-unique-key transform)
            columns    (transforms-base.u/target-column-names transform)]
        (transforms-base.u/validate-merge-unique-key! unique-key columns)
        {:merge {:unique-key unique-key, :columns columns}})
      {})))

(def ^:private error-position-pattern
  "A position in an error message as Postgres reports it, the 1-based index of a character of the statement."
  #"\n  Position: (\d+)")

(mu/defn- source-sql-position :- [:maybe pos-int?]
  "`position`, the position of a character in the statement `e` failed on, as a position in the native SQL of
  `transform`; nil unless `e` names that statement alone and it holds the SQL once, with the character inside it."
  [{{query :query} :source} :- ::transforms-base.schema/transform
   e                        :- (ms/InstanceOfClass Throwable)
   position                 :- pos-int?]
  (let [[[statement] :as queries] (:queries (ex-data e))
        sql                       (when (lib/native? query) (lib/raw-native-query query))
        index                     (when (and sql (= 1 (count queries))) (str/index-of statement sql))]
    (when (and index (= index (str/last-index-of statement sql)))
      (let [sql-position (- position (.codePointCount ^String statement 0 index))]
        (when (<= 1 sql-position (.codePointCount ^String sql 0 (count sql)))
          sql-position)))))

(mu/defn- source-sql-error :- (ms/InstanceOfClass Throwable)
  "`e`, with each position its message reports turned into a position in the native SQL of `transform`, or removed
  when the position is outside that SQL."
  [transform :- ::transforms-base.schema/transform
   e         :- (ms/InstanceOfClass Throwable)]
  (let [message (ex-message e)]
    (if (and message (re-find error-position-pattern message))
      (ex-info (str/replace message error-position-pattern
                            (fn [[_ position]]
                              (if-let [sql-position (source-sql-position transform e (parse-long position))]
                                (str "\n  Position: " sql-position)
                                "")))
               (or (ex-data e) {})
               e)
      e)))

;;; ------------------------------------------------- Base Execution -------------------------------------------------

(mu/defn run-query-transform! :- ::transforms-base.schema/execute-base-result
  "Execute query transform (MBQL/native). Returns result map.

   Does:
   - Compile query
   - Create schema if needed
   - Call driver/run-transform!

   Does NOT:
   - Create transform_run row
   - Update transform_run status
   - Sync target table (caller handles via complete-execution!)
   - Publish events (caller handles via complete-execution!)

   Options:
   - `:cancelled?` - (fn [] boolean), polled to check for cancellation
   - `:run-id` - optional, for instrumentation (nil skips metrics)
   - `:with-stage-timing-fn` - optional, (fn [run-id stage thunk] result)

   Returns:
   {:status :succeeded | :failed | :cancelled
    :result <driver result>
    :error <exception if failed>}"
  [{:keys [id source target] :as transform} :- ::transforms-base.schema/transform
   {:keys [cancelled? source-range-params] :as _opts} :- [:maybe ::transforms-base.schema/execute-base-options]]
  (try
    ;; Check cancellation before starting
    (when (and cancelled? (cancelled?))
      (throw (ex-info "Transform cancelled before start" {:status :cancelled})))
    (let [db (get-in source [:query :database])
          {driver :engine :as database} (driver.u/lib-database db)
          _ (transforms-base.u/throw-if-db-routing-enabled! transform database)
          ;; Full incremental runs (no watermark — either the first ever, or one that follows a
          ;; checkpoint-config reset) drop and recreate the table rather than appending.
          effective-transform-type (if (transforms-base.u/full-incremental-run? transform)
                                     :table
                                     (keyword (:type target)))
          ;; Workspace SQL rewrite. Transforms route through `driver/run-transform!`
          ;; with pre-compiled SQL -- they don't go through `qp.execute/run`, so the
          ;; Phase 2 rewriter (which lives in the execute middleware chain) NEVER
          ;; fires for transforms. Both MBQL and native sources need their compiled
          ;; SQL rewritten here so canonical refs resolve to workspace-isolation
          ;; tables. No-op when no workspace is active. See
          ;; `metabase.transforms-base.workspace-hooks`.
          compiled-query (-> (transforms-base.u/compile-source transform source-range-params)
                             (update :query
                                     #(transforms-base.workspace-hooks/rewrite-native-sql-for-workspace
                                       driver db %)))
          transform-details {:db-id db
                             :database database
                             :transform-id   id
                             :transform-type effective-transform-type
                             :conn-spec (driver/connection-spec driver database)
                             :query compiled-query
                             :output-schema (:schema target)
                             ;; Cross-DB write target qualifier. Populated when the driver's
                             ;; `qualified-name-components` includes `:db` (MySQL/Snowflake/
                             ;; SQL Server/BigQuery) AND the workspace remap put a different
                             ;; DB into the target's `:db` slot. Compilation prepends this to
                             ;; the CTAS table name. See
                             ;; `metabase.driver.sql.query-processor/compile-transform :sql`.
                             :output-db (:db target)
                             :output-table (transforms-base.u/qualified-table-name driver target)
                             :indexes (:indexes target)}
          opts (transform-opts effective-transform-type transform)
          features (transforms-base.u/required-database-features transform)]
      (when-not (every? (fn [feature] (driver.u/supports? (:engine database) feature database)) features)
        (throw (ex-info "The database does not support the requested transform target type."
                        {:driver driver, :database database, :features features})))
      (log/info "Executing transform" id "with target" (pr-str target))
      (transforms-base.u/create-target-schema! driver db (:conn-spec transform-details) (:schema target))
      ;; Check cancellation before running query
      (when (and cancelled? (cancelled?))
        (throw (ex-info "Transform cancelled before query execution" {:status :cancelled})))
      ;; Run the actual transform
      (let [result (driver/run-transform! driver transform-details opts)]
        ;; Check cancellation after query
        (when (and cancelled? (cancelled?))
          (throw (ex-info "Transform cancelled after query execution" {:status :cancelled})))
        {:status :succeeded
         :result result
         :source-range-params source-range-params}))
    (catch Exception e
      (let [data (ex-data e)]
        (if (= :cancelled (:status data))
          {:status :cancelled
           :error e}
          (do
            ;; the caller owns the failure (and logs it); this returns it in the result map
            (log/debugf "Error executing transform: %s" (ex-message e))
            {:status :failed
             :error (source-sql-error transform e)}))))))

;;; ------------------------------------------------- Interface Implementation -------------------------------------------------

(defmethod transforms-base.i/execute-base! :query
  [transform opts]
  (run-query-transform! transform opts))
