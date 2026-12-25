(ns metabase-enterprise.advanced-config.api.logs
  "/api/ee/logs endpoints.

  These endpoints are meant to be used by admins to download logs before entries are auto-removed after the day limit.

  For example, the `query_execution` table will have entries removed after 720 days by default (minimum 30 days), and
  admins may wish to keep logs externally for longer than this retention period."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.advanced-config.db :as advanced-config.db]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.global-system.system :as system]
   [metabase.server.streaming-response :as streaming-response]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms])
  (:import
   (java.util.concurrent Semaphore)))

(set! *warn-on-reflection* true)

(def ^:private max-concurrent-exports 2)

(def ^:private export-semaphore
  (system/mutable-component-handle ::export-semaphore #(Semaphore. max-concurrent-exports)))

(defn- with-export-permit
  "Wrap `reducible` so at most [[max-concurrent-exports]] exports run concurrently, returning HTTP 429 otherwise."
  [reducible]
  (reify clojure.lang.IReduceInit
    (reduce [_ f init]
      (let [^Semaphore sem @export-semaphore]
        (when-not (.tryAcquire sem)
          (throw (ex-info (tru "Too many concurrent query execution log exports in progress.")
                          {:status-code 429})))
        (try
          (reduce f init reducible)
          (finally
            (.release sem)))))))

(mu/defn query-execution-logs
  "Reducible of the raw `query_execution` rows started during `month` of `year` (UTC), newest first."
  [year  :- ms/PositiveInt
   month :- [:int {:min 1 :max 12}]]
  (let [start (t/offset-date-time year month 1 0 0 0 0 (t/zone-offset 0))
        end   (t/plus start (t/months 1))]
    (advanced-config.db/query-executions-between-reducible start end)))

;; TODO (Cam 10/28/25) -- fix this endpoint route to use kebab-case for consistency with the rest of our REST API
;;
;; TODO (Cam 2025-11-25) please add a response schema to this API endpoint, it makes it easier for our customers to
;; use our API + we will need it when we make auto-TypeScript-signature generation happen
#_{:clj-kondo/ignore [:metabase/validate-defendpoint-route-uses-kebab-case
                      :metabase/validate-defendpoint-has-response-schema]}
(api.macros/defendpoint :get "/query_execution/:yyyy-mm"
  "Fetch rows for the month specified by `:yyyy-mm` from the query_execution logs table.
  Must be a superuser."
  [{:keys [yyyy-mm]} :- [:map {:closed true}
                         [:yyyy-mm (mu/with-api-error-message [:re {:api/regex #"\d{4}-\d{2}"} #"\A\d{4}-\d{2}\z"]
                                                              (deferred-tru "Must be a string like 2020-04 or 2222-11."))]]]
  (api/check-superuser)
  (let [[year month] (mapv parse-long (str/split yyyy-mm #"-"))]
    (api/check-400 (and year month (pos? year) (<= 1 month 12))
                   (tru "Must be a string like 2020-04 or 2222-11."))
    (streaming-response/json-array-response (with-export-permit (query-execution-logs year month)))))
