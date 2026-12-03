(ns metabase.search.instrumentation
  "Latency and row counts for search stages. Ranking includes engine execution; page timing excludes ranking."
  (:require
   [clojure.string :as str]
   [metabase.analytics-interface.core :as analytics]
   [metabase.search.config :as search.config]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.malli :as mu]))

(defn- engine-label [engine]
  (case engine
    (:search.engine/appdb :search.engine/fulltext) "appdb"
    :search.engine/in-place "in-place"
    :search.engine/semantic "semantic"
    :mixed "mixed"
    "unknown"))

(mu/defn with-stage :- :any
  "Run `thunk` and record its stage latency, including failures.
  Record successful row counts except for `:model-set`.
  The `:request` and `:page` stages return response maps; other stages return realized collections.
  Ranking includes fetching and processing; `:query` measures appdb SQL construction, execution and row decoding."
  [{:keys [search-engine telemetry-engine search-string models]} :- search.config/SearchContext
   stage :- [:enum :request :rank :page :query :model-set]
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
              (analytics/observe! :metabase-search/stage-rows labels row-count)
              (tracing/add-span-attrs! :search {:search/row-count row-count})))
          (vreset! outcome "success")
          result)
        (finally
          (analytics/observe! :metabase-search/stage-duration-ms
                              (assoc labels :outcome @outcome)
                              (u/since-ms started))
          (tracing/add-span-attrs! :search {:search/outcome @outcome}))))))
