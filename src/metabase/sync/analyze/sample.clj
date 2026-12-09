(ns metabase.sync.analyze.sample
  "The one place sync takes a sample of a table's rows for fingerprints: the driver's [[driver/table-random-sample]]
  where the driver gives one, and otherwise the driver's [[driver/table-rows-sample]]. The choice is made here, not by
  method dispatch, so that a driver that derives from one with the new method still gets its own `table-rows-sample`."
  (:require
   [clojure.core.async :as a]
   [malli.error :as me]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.sync.settings :as sync.settings]
   [metabase.sync.util :as sync-util]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

;; A sync run binds this, so that a better sample that failed or took too long for a Database is not tried again for
;; that Database in the same run. It must be dynamic: the run binds it once, and the fingerprint step reaches it through
;; several calls that do not pass state.
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *run*
  "An atom of the state of the current run, or nil outside a run: `:off`, the ids of the Databases whose better sample
  failed, and `:supported`, whether the driver supports the better sample, by Database id."
  nil)

(mu/defn do-with-run :- :any
  "Call `thunk` with a new run of the better sample bound, unless a caller has bound one already, and return what
  `thunk` returns. Within a run, a better sample that failed for a Database is not asked for again."
  [thunk :- ifn?]
  (if *run*
    (thunk)
    (binding [*run* (atom {:off #{} :supported {}})]
      (thunk))))

(def ^:private sample-rows
  "About how many rows a sample reads."
  10000)

(mu/defn first-rows :- ::driver/table-random-sample.result
  "The sample of `table` from the driver's [[driver/table-rows-sample]]: what the default [[driver/table-random-sample]]
  reads."
  [table  :- :metabase.warehouse-schema.schema/table
   fields :- [:maybe [:sequential :metabase.warehouse-schema.schema/field]]
   rff    :- fn?
   opts   :- :map]
  ((get-method driver/table-random-sample ::driver/driver)
   (driver.u/database->driver (:db_id table)) table fields rff opts))

(defn- supported?
  "Whether the driver of `table` supports `:table-random-sample` for its Database."
  [driver table]
  (let [db-id         (:db_id table)
        read-database #(driver.u/supports? driver :table-random-sample (driver.u/lib-database db-id))]
    (if-let [run *run*]
      ;; read the Database once per run, not once per table
      (if-some [supported (get-in @run [:supported db-id])]
        supported
        (let [supported (boolean (read-database))]
          (swap! run assoc-in [:supported db-id] supported)
          supported))
      (read-database))))

(defn- better-sample-allowed?
  "Whether sync asks the driver of `table` for a better sample: the table's row count estimate is missing or larger
  than the sample, the better sample did not fail for this Database in this run, and the driver supports
  `:table-random-sample` and has a [[driver/table-random-sample]] of its own."
  [driver table opts]
  (and (not (some-> (:row-count opts) (<= (:rows opts))))
       (not (some-> *run* deref :off (contains? (:db_id table))))
       (contains? (methods driver/table-random-sample) driver)
       ;; last, since it reads the Database
       (supported? driver table)))

(defn- turn-off-better-sample!
  "Stop asking for a better sample of the tables of the Database of `table` for the rest of this run."
  [table]
  (some-> *run* (swap! update :off conj (:db_id table))))

(defn- declined?
  "Whether the driver declined to give a better sample of a table: `{:method :first-rows}` with no `:result`."
  [result]
  (and (map? result)
       (= :first-rows (:method result))
       (not (contains? result :result))))

(defn- call-with-time-limit
  "What the driver's [[driver/table-random-sample]] returns, the Throwable it throws, or `::timed-out` when it takes
  longer than `limit-ms`."
  [limit-ms driver table fields rff opts]
  (let [cancel (a/promise-chan)
        sample (future
                 (binding [qp.pipeline/*canceled-chan* cancel]
                   (driver/table-random-sample driver table fields rff opts)))]
    (try
      (deref sample limit-ms ::timed-out)
      (catch java.util.concurrent.ExecutionException e
        (or (ex-cause e) e))
      (finally
        (when-not (realized? sample)
          ;; the query processor cancels the statement of the sample
          (a/put! cancel ::timed-out)
          (future-cancel sample))))))

(defn- better-sample
  "The driver's answer for `table`: its better sample, its decline as given, or nil when it throws, gives a wrong shape,
  or takes longer than the time limit. Each of the three nil cases is logged and turns the better sample off for the
  Database for the rest of the run. An Error, an interrupt and a transient exception are rethrown, not read as a failed
  sample."
  [driver table fields rff opts]
  (let [limit-s  (sync.settings/fingerprint-sample-timeout-seconds)
        result   (call-with-time-limit (* 1000 limit-s) driver table fields rff opts)
        give-up! (fn [message & args]
                   (log/warnf (str "The better sample of %s %s; reading the first rows of the tables of its database"
                                   " for the rest of this sync.")
                              (sync-util/name-for-logging table) (apply format message args))
                   (turn-off-better-sample! table)
                   nil)]
    (cond
      (= ::timed-out result)
      (give-up! "took longer than %d s" limit-s)

      (instance? Throwable result)
      (do (sync-util/rethrow-fatal result)
          (when (sync-util/transient-exception? result)
            (throw result))
          (log/warn result "The better sample failed")
          (give-up! "failed"))

      (declined? result)
      result

      (not (mr/validate ::driver/table-random-sample.result result))
      ;; only the explanation, which names keys and types: the answer itself can hold warehouse values
      (give-up! "is not the shape that table-random-sample promises: %s"
                (pr-str (me/humanize (mr/explain ::driver/table-random-sample.result result))))

      :else
      result)))

(mu/defn sample :- ::driver/table-random-sample.result
  "Reduce with `rff` a sample of the rows of `fields` of `table`, and return how it was read and what `rff` returned, as
  [[driver/table-random-sample]] does. The sample is the driver's better one where [[better-sample-allowed?]], and
  otherwise, or when that fails, [[first-rows]], whose method is `:unspecified`. When the driver declines for the
  table, the sample is [[first-rows]], read outside the time limit, with the method `:first-rows`.

  `opts` takes `:truncation-size`."
  [table  :- :metabase.warehouse-schema.schema/table
   fields :- [:maybe [:sequential :metabase.warehouse-schema.schema/field]]
   rff    :- fn?
   opts   :- :map]
  (let [driver (driver.u/database->driver (:db_id table))
        opts   (assoc opts
                      :rows      sample-rows
                      :row-count (:estimated_row_count table))
        better (when (better-sample-allowed? driver table opts)
                 (better-sample driver table fields rff opts))]
    (cond
      (declined? better) (assoc (first-rows table fields rff opts) :method :first-rows)
      better             better
      :else              (first-rows table fields rff opts))))
