(ns metabase.sync.analyze.sample
  "The one place sync takes a sample of a table's rows for fingerprints: the driver's [[driver/table-random-sample]]
  where the driver supports `:table-random-sample`, and otherwise the driver's [[driver/table-rows-sample]]. A driver
  that does not declare the feature keeps its own `table-rows-sample`, even when it derives from one with the new
  method."
  (:require
   [malli.error :as me]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sync.analyze.fingerprint-run :as fingerprint-run]
   [metabase.sync.util :as sync-util]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(def sample-rows
  "About how many rows a sample reads."
  10000)

(mu/defn first-rows :- ::driver/table-random-sample.result
  "The sample of `table` from the driver's [[driver/table-rows-sample]]: what the default [[driver/table-random-sample]]
  reads."
  [table  :- :metabase.warehouse-schema.schema/table
   fields :- [:maybe [:sequential :metabase.warehouse-schema.schema/field]]
   rff    :- fn?
   opts   :- ::driver/table-random-sample.options]
  ((get-method driver/table-random-sample ::driver/driver)
   (driver.u/database->driver (:db_id table)) table fields rff opts))

(mu/defn better-sample-supported? :- :boolean
  "Whether the `driver` of the Database `database-id` supports a better sample than the first rows, the feature
  `:table-random-sample`, whether or not the better sample is off for the Database in this run. `database` is the Lib
  metadata of the Database, or nil to read it."
  [driver      :- :keyword
   database-id :- ::lib.schema.id/database
   database    :- [:maybe ::lib.schema.metadata/database]]
  (fingerprint-run/supports? driver :table-random-sample database-id database))

(defn- better-sample-allowed?
  "Whether sync asks the driver of `table` for a better sample: the table's row count estimate is missing or larger
  than the sample, the better sample is not turned off for this Database in this run, and the driver supports
  `:table-random-sample`. `database` is the Lib metadata of the Database of `table`, or nil to read it."
  [driver database table opts]
  (and (not (some-> (:row-count opts) (<= (:rows opts))))
       (not (fingerprint-run/off? :sample (:db_id table)))
       ;; last, since it may read the Database
       (better-sample-supported? driver (:db_id table) database)))

(defn- declined?
  "Whether the driver declined to give a better sample of a table: `{:method :first-rows}` with no `:result`."
  [result]
  (and (map? result)
       (= :first-rows (:method result))
       (not (contains? result :result))))

(defn- better-sample
  "The driver's answer for `table`: its better sample, its decline as given, or nil when it throws, gives a wrong shape,
  or takes longer than the time limit of [[fingerprint-run/call-with-time-limit]]. Each of the three nil cases is
  logged and turns the better sample off for the Database for the rest of the run. An Error, an interrupt and a
  transient exception are rethrown, not read as a failed sample. A sample that takes longer than a tenth of the limit
  is kept, since it reads the table's data."
  [driver table fields rff opts]
  (when-let [{result :result} (fingerprint-run/call-with-time-limit
                               :sample table "The better sample"
                               #(driver/table-random-sample driver table fields rff opts)
                               {:slow-fraction nil
                                :rethrow?      sync-util/transient-exception?})]
    (cond
      (declined? result)
      result

      (not (mr/validate ::driver/table-random-sample.result result))
      ;; only the explanation, which names keys and types: the answer itself can hold warehouse values
      (fingerprint-run/give-up! :sample table
                                (format "The better sample of %s is not the shape that table-random-sample promises: %s"
                                        (sync-util/name-for-logging table)
                                        (pr-str (me/humanize (mr/explain ::driver/table-random-sample.result result)))))

      :else
      result)))

(mu/defn sample :- ::driver/table-random-sample.result
  "Reduce with `rff` a sample of the rows of `fields` of `table`, and return how it was read and what `rff` returned, as
  [[driver/table-random-sample]] does. The sample is the driver's better one where [[better-sample-allowed?]], and
  otherwise, or when that fails, [[first-rows]], whose method is `:unspecified`. When the driver declines for the
  table, the sample is [[first-rows]], read outside the time limit, with the method `:first-rows`.

  `database` is the Lib metadata of the Database of `table`, or nil to read it when needed. `opts` takes
  `:truncation-size`."
  [database :- [:maybe :metabase.lib.schema.metadata/database]
   table    :- :metabase.warehouse-schema.schema/table
   fields   :- [:maybe [:sequential :metabase.warehouse-schema.schema/field]]
   rff      :- fn?
   opts     :- [:map {:closed true} [:truncation-size {:optional true} [:maybe pos-int?]]]]
  (let [driver (driver.u/database->driver (:db_id table))
        opts   (assoc opts
                      :rows      sample-rows
                      :row-count (:estimated_row_count table))
        better (when (better-sample-allowed? driver database table opts)
                 (better-sample driver table fields rff opts))]
    (cond
      (declined? better) (assoc (first-rows table fields rff opts) :method :first-rows)
      better             better
      :else              (first-rows table fields rff opts))))
