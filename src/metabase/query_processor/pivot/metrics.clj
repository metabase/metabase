(ns metabase.query-processor.pivot.metrics
  "Prometheus metrics instrumentation for pivot query execution."
  (:require
   [clojure.core.async :as a]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.settings :as qp.settings]
   [metabase.util :as u]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(def ^:private paths
  "The pivot `:primary-flow` values currently emitted by [[metabase.query-processor.pivot/pivot-parity-flows]]. A
  driver that declares a new shape via [[metabase.query-processor.pivot/pivot-shapes]] will record under that shape
  name without being pre-seeded here."
  ["multi-query" "native-pivot-query" "union-all"])

(def ^:private outcomes
  ["success" "error" "timeout" "canceled"])

(defn- engine-labels []
  (sort (map name (driver.u/available-drivers))))

(defn- cross [engines]
  (vec (for [path paths, engine engines, outcome outcomes]
         {:path path, :engine engine, :outcome outcome})))

(defmethod analytics.core/known-labels :metabase-query-processor-pivot/queries-finished
  [_]
  (cross (engine-labels)))

(defmethod analytics.core/known-labels :metabase-query-processor-pivot/query-duration-ms
  [_]
  (cross (engine-labels)))

(defmethod analytics.core/known-labels :metabase-query-processor-pivot/setting-enabled
  [_]
  [nil])

(defmethod analytics.core/initial-value :metabase-query-processor-pivot/setting-enabled
  [_ _]
  (if (qp.settings/use-native-pivot-tables) 1 0))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *pivot-labels*
  "A `volatile!` holding `{:path <str> :engine <str>}` for the pivot currently running under
  [[with-pivot-timing]]. Nil when we are not running a pivot query.

  Use [[set-pivot-labels!]] to fill it in once the pivot's primary flow and database engine are known.
  Failures before that point are recorded with path = engine = \"unknown\"."
  nil)

(defn set-pivot-labels!
  "Record the path and engine for the currently-timed pivot query. Both args can be keywords or strings."
  [path engine]
  (some-> *pivot-labels* (vreset! {:path (name path), :engine (name engine)})))

(defn- record-outcome!
  [{:keys [path engine]} outcome duration-ms]
  (let [labels {:path path, :engine engine, :outcome outcome}]
    (analytics/inc! :metabase-query-processor-pivot/queries-finished labels)
    (analytics/observe! :metabase-query-processor-pivot/query-duration-ms labels duration-ms)))

(defn- classify-outcome
  "Decide the `:outcome` label for a pivot run that didn't throw out of [[do-with-pivot-timing]].
  `signal` is whatever was in `*canceled-chan*` (nil if the chan was closed or never written to).
  `result` is the body's return value, which, for userland queries, is a map with `:status`
  encoding the outcome."
  [signal result]
  (case signal
    (:metabase.query-processor.setup/timeout
     :metabase.metabot.query-execution/timed-out)
    "timeout"

    nil
    (case (:status result)
      :failed      "error"
      :interrupted "canceled"
      "success")

    "canceled"))

(defn do-with-pivot-timing
  "Implementation of [[with-pivot-timing]]: run `thunk`, record an outcome + duration labelled by whatever
  [[set-pivot-labels!]] was called with (or \"unknown\" if never called), re-raising any exception.

  Binds `qp.pipeline/*canceled-chan*` to its own promise channel when nothing is bound and `poll!`s after
  the thunk returns to determine the run's outcome. Assumes [[qp.pipeline/*canceled-chan*]] is always bound
  to an idempotent channel like a promise channel."
  [thunk]
  (let [labels (volatile! {:path "unknown", :engine "unknown"})
        chan   (or qp.pipeline/*canceled-chan* (a/promise-chan))
        start  (u/start-timer)]
    (binding [qp.pipeline/*canceled-chan* chan
              *pivot-labels*              labels]
      (try
        (let [result  (thunk)
              outcome (classify-outcome (a/poll! chan) result)]
          (record-outcome! @labels outcome (long (u/since-ms start)))
          result)
        (catch Throwable t
          (record-outcome! @labels "error" (long (u/since-ms start)))
          (throw t))))))

(defmacro with-pivot-timing
  "Execute `body` and record Prometheus counter + duration metrics for the pivot query it runs. See
  [[do-with-pivot-timing]] for the mechanics."
  [& body]
  `(do-with-pivot-timing (^:once fn* [] ~@body)))

(defn update-setting-gauge!
  "Set the `setting-enabled` gauge to match `enabled?`."
  [enabled?]
  (try
    (analytics/set-gauge! :metabase-query-processor-pivot/setting-enabled (if enabled? 1 0))
    (catch Throwable t
      (log/debug t "Failed to update use-native-pivot-tables gauge"))))
