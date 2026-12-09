(ns metabase.search.instrumentation
  "Search metrics and diagnostic spans."
  (:require
   [clojure.string :as str]
   [metabase.analytics-interface.core :as analytics]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(defn- engine-label [engine]
  (case engine
    (:search.engine/appdb :search.engine/fulltext) "appdb"
    :search.engine/in-place "in-place"
    :search.engine/semantic "semantic"
    :shared "shared"
    :mixed "mixed"
    "unknown"))

(defn- observe! [metric labels value]
  (try
    (analytics/observe! metric labels value)
    (catch Exception e
      (log/debugf e "Could not record search metric %s" metric))))

(defn- exception-outcome [e]
  (let [status (:status-code (ex-data e))]
    (if (and (integer? status) (<= 400 status 499))
      "rejected"
      "error")))

(defn with-operation
  "Record the duration and terminal outcome of one search operation. Failed-query metadata marks a partial return."
  [caller thunk]
  (let [started (u/start-timer)
        outcome (volatile! "error")]
    (try
      (let [result (thunk)]
        (vreset! outcome (if (seq (:failed-queries (meta result))) "partial" "success"))
        result)
      (catch clojure.lang.ExceptionInfo e
        (vreset! outcome (exception-outcome e))
        (throw e))
      (finally
        (observe! :metabase-search/operation-duration-ms
                  {:caller (name caller), :outcome @outcome}
                  (u/since-ms started))))))

(defn with-permit-wait
  "Time one acquisition attempt. The thunk returns true if it acquired a permit and false on timeout."
  [thunk]
  (let [started (u/start-timer)
        outcome (volatile! "error")]
    (try
      (let [acquired? (thunk)]
        (vreset! outcome (if acquired? "acquired" "timeout"))
        acquired?)
      (catch InterruptedException e
        (vreset! outcome "interrupted")
        (throw e))
      (finally
        (observe! :metabase-metabot/search-permit-wait-ms {:outcome @outcome} (u/since-ms started))))))

(mu/defn with-stage :- :any
  "Run `thunk` in a `search.<stage>` span, named `search.execute` for `:request`, and return its result.
  The engine label comes from `:telemetry-engine` when the context sets it, and from `:search-engine` otherwise.
  Also time the `:rank` stage of a nonblank query from the API or Metabot, failures included.
  A failure to record the timing is logged, and never fails the search."
  [{:keys [search-engine telemetry-engine search-string telemetry-caller telemetry-query-length models]} :- :map
   stage :- [:enum :request :queue :rank :page :enrich :query :model-set]
   thunk :- fn?]
  (let [engine      (engine-label (or telemetry-engine search-engine))
        timed-rank? (and (= stage :rank)
                         (#{:api :metabot} telemetry-caller)
                         (#{"appdb" "in-place" "semantic"} engine)
                         (not (str/blank? search-string)))
        started     (when timed-rank? (u/start-timer))
        outcome     (volatile! "error")]
    (tracing/with-span :search (if (= stage :request) "search.execute" (str "search." (name stage)))
      (let [length (or telemetry-query-length (count search-string))]
        {:search/engine       engine
         :search/has-query    (pos? length)
         :search/query-length length
         :search/model-count  (count models)})
      (try
        (let [result (thunk)]
          (when-not (#{:model-set :queue} stage)
            (let [row-count (count (if (#{:request :page} stage) (:data result) result))]
              (tracing/add-span-attrs! :search {:search/row-count row-count})))
          (vreset! outcome "success")
          result)
        (catch clojure.lang.ExceptionInfo e
          (vreset! outcome (exception-outcome e))
          (throw e))
        (finally
          (when timed-rank?
            (observe! :metabase-search/rank-duration-ms
                      {:caller (name telemetry-caller), :engine engine, :outcome @outcome}
                      (u/since-ms started)))
          (tracing/add-span-attrs! :search {:search/outcome @outcome}))))))
