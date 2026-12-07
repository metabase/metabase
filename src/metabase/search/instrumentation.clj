(ns metabase.search.instrumentation
  "Latency and row counts for search stages. Ranking includes engine execution. Page timing starts after ranking."
  (:require
   [clojure.string :as str]
   [metabase.analytics-interface.core :as analytics]
   [metabase.search.config :as search.config]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(defn- engine-label [engine]
  (case engine
    (:search.engine/appdb :search.engine/fulltext) "appdb"
    :search.engine/in-place "in-place"
    :search.engine/semantic "semantic"
    :mixed "mixed"
    "unknown"))

(defn- observe! [metric labels value]
  (try
    (analytics/observe! metric labels value)
    (catch Exception e
      (log/debugf e "Could not record search metric %s" metric))))

(mu/defn with-stage :- :any
  "Run `thunk` and record its stage latency, including failures.
  Count successful rows except for `:model-set`. Expect response maps for `:request` and `:page`,
  and realized collections for other stages. Ranking includes fetching and processing rows.
  The appdb `:query` stage covers SQL construction, execution and row decoding."
  [{:keys [search-engine telemetry-engine search-string models]} :- search.config/SearchContext
   stage :- [:enum :request :rank :page :enrich :query :model-set]
   thunk :- fn?]
  (let [engine  (engine-label (or telemetry-engine search-engine))
        labels  {:engine engine, :stage (name stage)}
        started (u/start-timer)
        outcome (volatile! "error")]
    (tracing/with-span :search (if (= stage :request) "search.execute" (str "search." (name stage)))
      {:search/engine       engine
       :search/has-query    (not (str/blank? search-string))
       :search/query-length (count search-string)
       :search/model-count  (count models)}
      (try
        (let [result (thunk)]
          (when-not (= stage :model-set)
            (let [row-count (count (if (#{:request :page} stage) (:data result) result))]
              (observe! :metabase-search/stage-rows labels row-count)
              (tracing/add-span-attrs! :search {:search/row-count row-count})))
          (vreset! outcome "success")
          result)
        (finally
          (observe! :metabase-search/stage-duration-ms (assoc labels :outcome @outcome) (u/since-ms started))
          (tracing/add-span-attrs! :search {:search/outcome @outcome}))))))
