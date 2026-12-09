(ns metabase.search.appdb.metrics
  "Prometheus instrumentation for the appdb search engine."
  (:require
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics.interface]
   [metabase.analytics.core :as analytics]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.specialization.api :as specialization]
   [metabase.search.db :as search.db]
   [metabase.search.engine :as search.engine]
   [metabase.util.i18n :as i18n]))

(set! *warn-on-reflection* true)

(defn- collect-freshness! []
  ;; Resolving the engines and the version reads settings, which can fail like the completion read.
  (let [{:keys [coordinate error]} (try
                                     {:coordinate (when (some #{:search.engine/appdb} (search.engine/active-engines))
                                                    {:engine    :appdb
                                                     :lang-code (i18n/site-locale-string)
                                                     :version   (search.index/index-version)})}
                                     (catch Exception e
                                       {:error e}))
        lookup                     (when coordinate
                                     (try
                                       {:completed (search.db/active-index-completion coordinate)}
                                       (catch Exception e
                                         {:error e})))]
    ;; Keep the previous samples visible while the database read is in flight.
    (analytics.interface/clear! :metabase-search/last-successful-reindex-timestamp-seconds)
    (analytics.interface/clear! :metabase-search/appdb-freshness-lookup-success)
    ;; Without a coordinate there are no labels to report the failure under, so its samples are just gone.
    (when error
      (throw error))
    (when coordinate
      (let [labels {:engine "appdb", :locale (:lang-code coordinate), :version (:version coordinate)}
            {:keys [completed error]} lookup]
        (when completed
          (analytics.interface/set-gauge! :metabase-search/last-successful-reindex-timestamp-seconds
                                          labels
                                          (/ (.toEpochMilli ^java.time.Instant (t/instant completed)) 1000.0)))
        (analytics.interface/set-gauge! :metabase-search/appdb-freshness-lookup-success labels (if error 0 1))
        (when error
          (throw error))))))

(defmethod analytics/pull-collector ::freshness [_]
  {:f collect-freshness!, :min-interval-s 60})

(defn- active-index-size
  []
  (when-let [table (search.index/active-table)]
    (when (search.index/exists? table)
      (specialization/index-size-estimate table))))

;; Keep the :metabase-search/appdb-index-size product gauge up to date (per-instance). Skips the work entirely
;; unless appdb is a supported engine here, so this is safe to leave registered regardless of which search
;; engine is in use. Refresh roughly once a minute.
(defmethod analytics/pull-collector ::index-size [_]
  {:min-interval-s 60
   :f (fn []
        (when (search.engine/supported-engine? :search.engine/appdb)
          (when-let [n (active-index-size)]
            (analytics.interface/set-gauge! :metabase-search/appdb-index-size n))))})
