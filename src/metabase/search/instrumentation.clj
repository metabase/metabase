(ns metabase.search.instrumentation
  "Latency and row counts for search stages. Ranking includes engine execution. Page timing starts after ranking."
  (:require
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

(mu/defn with-stage :- :any
  "Time `thunk` in a span and a histogram. Record row counts for stages that return results."
  [{:keys [search-engine telemetry-engine search-string telemetry-query-length models]} :- :map
   stage :- [:enum :request :queue :rank :page :enrich :query :model-set]
   thunk :- fn?]
  (let [engine  (engine-label (or telemetry-engine search-engine))
        labels  {:engine engine, :stage (name stage)}
        started (u/start-timer)
        outcome (volatile! "error")]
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
              (observe! :metabase-search/stage-rows labels row-count)
              (tracing/add-span-attrs! :search {:search/row-count row-count})))
          (vreset! outcome "success")
          result)
        (catch clojure.lang.ExceptionInfo e
          (let [status (:status-code (ex-data e))]
            (when (and (integer? status) (<= 400 status 499))
              (vreset! outcome "rejected")))
          (throw e))
        (finally
          (observe! :metabase-search/stage-duration-ms (assoc labels :outcome @outcome) (u/since-ms started))
          (tracing/add-span-attrs! :search {:search/outcome @outcome}))))))
