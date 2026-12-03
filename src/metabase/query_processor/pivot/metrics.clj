(ns metabase.query-processor.pivot.metrics
  "Prometheus metrics instrumentation for pivot query execution."
  (:require
   [clojure.core.async :as a]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.query-processor.settings :as qp.settings]
   [metabase.util :as u]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(defmethod analytics.core/known-labels :metabase-query-processor-pivot/setting-enabled
  [_]
  [nil])

(defmethod analytics.core/initial-value :metabase-query-processor-pivot/setting-enabled
  [_ _]
  (if (qp.settings/use-native-pivot-tables) 1 0))

(defn- record-outcome!
  [path outcome duration-ms]
  (let [labels {:path path, :outcome outcome}]
    (analytics/inc! :metabase-query-processor-pivot/queries-finished labels)
    (analytics/observe! :metabase-query-processor-pivot/query-duration-ms labels duration-ms)))

(defn record-pre-dispatch-failure!
  "Record a pivot query that threw before its path could be determined. Labeled with path = \"unknown\"."
  []
  (record-outcome! "unknown" "error" 0))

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
  "Implementation of [[with-pivot-timing]]: run `thunk`, record an outcome + duration labelled by `path`,
  re-raising any exception. `path` can be a keyword or string.

  Binds `qp.pipeline/*canceled-chan*` to its own promise channel when nothing is bound and `poll!`s after
  the thunk returns to determine the run's outcome. Assumes [[qp.pipeline/*canceled-chan*]] is always bound
  to an idempotent channel like a promise channel."
  [path thunk]
  (let [path  (name path)
        chan  (or qp.pipeline/*canceled-chan* (a/promise-chan))
        start (u/start-timer)]
    (binding [qp.pipeline/*canceled-chan* chan]
      (try
        (let [result  (thunk)
              outcome (classify-outcome (a/poll! chan) result)]
          (record-outcome! path outcome (long (u/since-ms start)))
          result)
        (catch Throwable t
          (record-outcome! path "error" (long (u/since-ms start)))
          (throw t))))))

(defmacro with-pivot-timing
  "Execute `body` and record Prometheus counter + duration metrics for the pivot query it runs under
  `path`. See [[do-with-pivot-timing]] for the mechanics."
  [[path] & body]
  `(do-with-pivot-timing ~path (^:once fn* [] ~@body)))

(defn update-setting-gauge!
  "Set the `setting-enabled` gauge to match `enabled?`."
  [enabled?]
  (try
    (analytics/set-gauge! :metabase-query-processor-pivot/setting-enabled (if enabled? 1 0))
    (catch Throwable t
      (log/debug t "Failed to update use-native-pivot-tables gauge"))))
